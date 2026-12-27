package com.tallyzero.app.core.sync

import androidx.room.withTransaction
import com.tallyzero.app.core.db.MutationStatus
import com.tallyzero.app.core.db.PendingMutationEntity
import com.tallyzero.app.core.db.SyncStateEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.ApiErrorParser
import com.tallyzero.app.core.network.BudgetApi
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.RecurringApi
import com.tallyzero.app.core.network.SimpleFinApi
import com.tallyzero.app.core.network.SyncApi
import com.tallyzero.app.core.network.SyncChangeDto
import com.tallyzero.app.core.network.TransactionApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.UUID

data class SyncStatus(
    val isSyncing: Boolean = false,
    val lastSeq: Long = 0L,
    val lastSyncedAtEpochMs: Long? = null,
    val pendingCount: Int = 0,
    val conflictCount: Int = 0,
    val failedCount: Int = 0,
    val lastError: String? = null,
)

sealed interface SyncResult {
    data class Success(
        val pushedCount: Int,
        val pulledChanges: Int,
        val conflictCount: Int,
        val lastSeq: Long,
    ) : SyncResult

    data class Offline(val message: String, val pendingCount: Int) : SyncResult
    data class Error(val message: String) : SyncResult
}

// Query value for POST /simplefin/sync that respects the auto-sync setting and cooldown.
const val SESSION_BANK_SYNC_MODE = "session"

class SyncEngine(
    private val db: TallyZeroDatabase,
    private val syncApi: SyncApi,
    private val budgetApi: BudgetApi,
    private val transactionApi: TransactionApi,
    private val recurringApi: RecurringApi,
    private val okHttpClient: OkHttpClient,
    private val json: Json = NetworkFactory.createJson(),
    private val clockEpochMs: () -> Long = { System.currentTimeMillis() },
    private val simpleFinApi: SimpleFinApi? = null,
) {
    private val syncMutex = Mutex()

    private val _isSyncing = MutableStateFlow(false)

    val statusFlow: Flow<SyncStatus> = combine(
        _isSyncing,
        db.syncDao().observeSyncState(),
        db.syncDao().observePendingCount(),
        db.syncDao().observeConflictCount(),
        db.syncDao().observeFailedCount(),
    ) { syncing, state, pending, conflicts, failed ->
        SyncStatus(
            isSyncing = syncing,
            lastSeq = state?.lastSeq ?: 0L,
            lastSyncedAtEpochMs = state?.lastSyncedAtEpochMs,
            pendingCount = pending,
            conflictCount = conflicts,
            failedCount = failed,
            lastError = state?.lastError,
        )
    }

    val conflictsFlow: Flow<List<PendingMutationEntity>> = db.syncDao().observeConflicts()

    /** Offline changes the server rejected outright (not conflicts). Surfaced in the UI for Retry/Discard. */
    val failedMutationsFlow: Flow<List<PendingMutationEntity>> = db.syncDao().observeFailedMutations()

    private val _syncCompletions = MutableStateFlow(0L)
    /** Increments whenever a sync attempt finishes, so screens can reload server status. */
    val syncCompletions = _syncCompletions.asStateFlow()

    suspend fun enqueueMutation(
        entityType: String,
        entityId: String,
        operation: String,
        endpoint: String,
        httpMethod: String,
        payloadJson: String? = null,
        baseVersion: Int? = null,
        baseUpdatedAt: String? = null,
    ): PendingMutationEntity {
        val mutation = PendingMutationEntity(
            id = UUID.randomUUID().toString(),
            entityType = entityType,
            entityId = entityId,
            operation = operation,
            endpoint = endpoint.trimStart('/'),
            httpMethod = httpMethod.uppercase(),
            payloadJson = payloadJson,
            baseVersion = baseVersion,
            baseUpdatedAt = baseUpdatedAt,
            createdAtEpochMs = clockEpochMs(),
            status = MutationStatus.PENDING,
        )
        db.syncDao().upsertMutation(mutation)
        return mutation
    }

    suspend fun syncNow(): SyncResult = syncMutex.withLock {
        _isSyncing.value = true
        try {
            val pushOutcome = pushPendingMutations()
            if (pushOutcome.offlineError != null) {
                recordSyncError(pushOutcome.offlineError)
                return@withLock SyncResult.Offline(
                    message = pushOutcome.offlineError,
                    pendingCount = db.syncDao().getPendingCount(),
                )
            }

            // Ask the server to refresh bank data first so the pull below includes anything
            // SimpleFIN imported. Best effort: not connected, disabled, cooling down or
            // unreachable must never stop the local sync with the TallyZero server.
            requestBankRefreshBestEffort()

            val currentState = db.syncDao().getSyncState() ?: SyncStateEntity()
            val pulledChanges = if (currentState.lastSeq == 0L) {
                hydrateInitialState()
            } else {
                pullIncrementalChanges(currentState.lastSeq)
            }

            val updatedState = db.syncDao().getSyncState() ?: SyncStateEntity()
            val conflicts = db.syncDao().getConflictCount()
            val failed = db.syncDao().getFailedCount()
            val now = clockEpochMs()
            val issues = buildList {
                if (conflicts > 0) add("$conflicts sync conflict(s) need review")
                if (failed > 0) add("$failed offline change(s) were rejected by the server")
            }
            db.syncDao().upsertSyncState(
                updatedState.copy(
                    lastSyncedAtEpochMs = now,
                    lastError = issues.takeIf { it.isNotEmpty() }?.joinToString(" · "),
                )
            )

            SyncResult.Success(
                pushedCount = pushOutcome.pushedCount,
                pulledChanges = pulledChanges,
                conflictCount = conflicts,
                lastSeq = updatedState.lastSeq,
            )
        } catch (io: IOException) {
            val msg = "Offline — changes saved locally"
            recordSyncError(msg)
            SyncResult.Offline(msg, db.syncDao().getPendingCount())
        } catch (t: Throwable) {
            val msg = ApiErrorParser.fromThrowable(t, "Sync failed")
            recordSyncError(msg)
            SyncResult.Error(msg)
        } finally {
            _isSyncing.value = false
            _syncCompletions.value = _syncCompletions.value + 1
        }
    }

    /**
     * Best-effort session-mode SimpleFIN refresh. Returns true when the server reports it
     * synced. Every failure (404 not connected, 4xx, 429, offline, bad payload) is swallowed.
     */
    internal suspend fun requestBankRefreshBestEffort(): Boolean {
        val api = simpleFinApi ?: return false
        return try {
            api.triggerSync(mode = SESSION_BANK_SYNC_MODE).synced
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * Resolves a conflict by discarding the local offline edit and keeping the authoritative
     * server version already synced into Room.
     */
    suspend fun resolveConflictKeepServer(mutationId: String) {
        db.syncDao().deleteMutation(mutationId)
        val remaining = db.syncDao().getConflictCount()
        if (remaining == 0) {
            val state = db.syncDao().getSyncState() ?: SyncStateEntity()
            db.syncDao().upsertSyncState(state.copy(lastError = null))
        }
    }

    /**
     * Resolves a conflict by rebasing the local edit onto the latest server version in Room
     * and retrying the sync immediately.
     */
    suspend fun resolveConflictRetryLocal(mutationId: String): SyncResult {
        val mutation = db.syncDao().getMutationById(mutationId)
            ?: return SyncResult.Error("Conflict record not found")

        val latestVersion = lookupLatestLocalVersion(mutation.entityType, mutation.entityId)
        val updatedPayload = if (latestVersion != null && !mutation.payloadJson.isNullOrBlank()) {
            patchVersionInJson(mutation.payloadJson, latestVersion)
        } else {
            mutation.payloadJson
        }
        val updatedEndpoint = if (latestVersion != null && mutation.httpMethod == "DELETE") {
            patchVersionQueryParam(mutation.endpoint, latestVersion)
        } else {
            mutation.endpoint
        }

        db.syncDao().upsertMutation(
            mutation.copy(
                payloadJson = updatedPayload,
                endpoint = updatedEndpoint,
                baseVersion = latestVersion ?: mutation.baseVersion,
                status = MutationStatus.PENDING,
                errorMessage = null,
                serverSnapshotJson = null,
            )
        )
        return syncNow()
    }

    /**
     * Retries a FAILED offline change: puts it back in the outbox (clearing the recorded error)
     * and syncs immediately.
     */
    suspend fun retryFailedMutation(mutationId: String): SyncResult {
        val mutation = db.syncDao().getMutationById(mutationId)
            ?: return SyncResult.Error("Failed change not found")
        if (mutation.status != MutationStatus.FAILED) {
            return SyncResult.Error("This change is not marked as failed")
        }
        db.syncDao().resetFailedMutationToPending(mutationId)
        return syncNow()
    }

    /**
     * Discards a FAILED offline change: removes it from the outbox and rebuilds the local cache
     * from the authoritative server state, so the rejected local edit disappears. Other queued
     * offline changes (pending, conflicted or failed) keep their local effects.
     */
    suspend fun discardFailedMutation(mutationId: String): SyncResult {
        val mutation = db.syncDao().getMutationById(mutationId)
            ?: return SyncResult.Error("Failed change not found")
        if (mutation.status != MutationStatus.FAILED) {
            return SyncResult.Error("This change is not marked as failed")
        }

        // Fetch the server snapshot BEFORE touching local data, so an offline device keeps its cache.
        val snapshot = try {
            fetchServerSnapshot()
        } catch (io: IOException) {
            return SyncResult.Offline("Offline — connect to discard this change", db.syncDao().getPendingCount())
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            return SyncResult.Error(ApiErrorParser.fromThrowable(t, "Could not reload server data"))
        }

        val others = db.syncDao().getAllMutations().filter { it.id != mutationId }
        val preserved = snapshotLocalRowsFor(others)

        db.withTransaction {
            db.syncDao().deleteMutation(mutationId)
            val syncDao = db.syncDao()
            syncDao.deleteAllSplits()
            syncDao.deleteAllTransactions()
            syncDao.deleteAllLineItems()
            syncDao.deleteAllGroups()
            syncDao.deleteAllBudgets()
            syncDao.deleteAllBills()
        }
        writeServerSnapshot(snapshot)
        restoreLocalRows(preserved)

        // Push anything else still queued and pull newer changes. Keep lastSeq: the snapshot above is
        // current, and re-hydrating from seq 0 could overwrite other offline edits restored above.
        return syncNow()
    }

    private class ServerSnapshot(
        val details: List<com.tallyzero.app.core.network.BudgetDetailDto>,
        val transactions: List<com.tallyzero.app.core.network.TransactionDto>,
        val bills: List<com.tallyzero.app.core.network.RecurringBillDto>,
    )

    private suspend fun fetchServerSnapshot(): ServerSnapshot {
        val summaries = budgetApi.listBudgets()
        val details = summaries.map { summary -> budgetApi.getBudgetMonth(summary.year, summary.month) }
        val allTransactions = mutableListOf<com.tallyzero.app.core.network.TransactionDto>()
        var offset = 0
        val pageSize = 200
        while (true) {
            val page = transactionApi.listTransactions(limit = pageSize, offset = offset)
            allTransactions += page.items
            offset += page.items.size
            if (page.items.isEmpty() || offset >= page.total) break
        }
        val bills = recurringApi.listRecurringBills()
        return ServerSnapshot(details, allTransactions, bills)
    }

    private suspend fun writeServerSnapshot(snapshot: ServerSnapshot) {
        db.withTransaction {
            val budgetDao = db.budgetDao()
            val txDao = db.transactionDao()
            for (detail in snapshot.details) {
                budgetDao.upsertBudget(SyncMappers.budgetFromDetail(detail))
                budgetDao.upsertGroups(detail.groups.map { SyncMappers.groupFromDto(it) })
                budgetDao.upsertLineItems(
                    detail.groups.flatMap { g -> g.lineItems.map { SyncMappers.lineItemFromDto(it) } }
                )
            }
            for (txDto in snapshot.transactions) {
                val (txEntity, splits) = SyncMappers.transactionFromDto(txDto)
                txDao.upsertTransactionWithSplits(txEntity, splits)
            }
            db.recurringBillDao().upsertBills(snapshot.bills.map { SyncMappers.recurringFromDto(it) })
        }
    }

    private class LocalRows(
        val budgets: List<com.tallyzero.app.core.db.BudgetEntity> = emptyList(),
        val parentBudgets: List<com.tallyzero.app.core.db.BudgetEntity> = emptyList(),
        val parentGroups: List<com.tallyzero.app.core.db.CategoryGroupEntity> = emptyList(),
        val groups: List<com.tallyzero.app.core.db.CategoryGroupEntity> = emptyList(),
        val lineItems: List<com.tallyzero.app.core.db.LineItemEntity> = emptyList(),
        val transactions: List<com.tallyzero.app.core.db.TransactionEntity> = emptyList(),
        val splits: List<com.tallyzero.app.core.db.TransactionSplitEntity> = emptyList(),
        val bills: List<com.tallyzero.app.core.db.RecurringBillEntity> = emptyList(),
    )

    /**
     * Captures the local rows touched by still-queued mutations so a discard rebuild does not
     * throw away other offline edits that have not reached the server yet.
     */
    private suspend fun snapshotLocalRowsFor(mutations: List<PendingMutationEntity>): LocalRows {
        if (mutations.isEmpty()) return LocalRows()
        val syncDao = db.syncDao()
        val budgets = syncDao.getAllBudgetsRaw()
        val groups = syncDao.getAllGroupsRaw()
        val items = syncDao.getAllLineItemsRaw()
        val txs = syncDao.getAllTransactionsRaw()
        val splits = syncDao.getAllSplitsRaw()
        val bills = syncDao.getAllBillsRaw()

        val budgetIds = mutableSetOf<String>()
        val groupIds = mutableSetOf<String>()
        val itemIds = mutableSetOf<String>()
        val txIds = mutableSetOf<String>()
        val billIds = mutableSetOf<String>()
        for (m in mutations) {
            when (m.entityType) {
                "budget", "budgets" -> budgetIds += m.entityId
                "category_group", "category_groups" -> groupIds += m.entityId
                "line_item", "line_items" -> itemIds += m.entityId
                "transaction", "transactions" -> txIds += m.entityId
                "recurring_bills", "recurring_bill" -> billIds += m.entityId
            }
        }
        // A queued budget-level change (create, copy month, apply recurring) can touch that budget's
        // groups and items, so keep those children. Parents are included only if the server snapshot
        // does not already contain them, and only as the server/local parent row.
        val budgetScoped = budgetIds.toSet()
        for (g in groups) if (g.budgetId in budgetScoped) groupIds += g.id
        for (i in items) if (i.budgetId in budgetScoped || i.groupId in groupIds) itemIds += i.id

        val parentBudgetIds = mutableSetOf<String>()
        val parentGroupIds = mutableSetOf<String>()
        for (g in groups) if (g.id in groupIds) parentBudgetIds += g.budgetId
        for (i in items) if (i.id in itemIds) {
            parentGroupIds += i.groupId
            parentBudgetIds += i.budgetId
        }
        for (t in txs) if (t.id in txIds) parentBudgetIds += t.budgetId
        parentBudgetIds -= budgetIds
        parentGroupIds -= groupIds

        val keepTx = txs.filter { it.id in txIds }
        val keepTxIds = keepTx.map { it.id }.toSet()
        return LocalRows(
            budgets = budgets.filter { it.id in budgetIds },
            parentBudgets = budgets.filter { it.id in parentBudgetIds },
            groups = groups.filter { it.id in groupIds },
            parentGroups = groups.filter { it.id in parentGroupIds },
            lineItems = items.filter { it.id in itemIds },
            transactions = keepTx,
            splits = splits.filter { it.transactionId in keepTxIds },
            bills = bills.filter { it.id in billIds },
        )
    }

    private suspend fun restoreLocalRows(rows: LocalRows) {
        db.withTransaction {
            val budgetDao = db.budgetDao()
            if (rows.budgets.isNotEmpty()) budgetDao.upsertBudgets(rows.budgets)
            // Parents only fill gaps left by the server snapshot; never overwrite server rows.
            for (b in rows.parentBudgets) if (budgetDao.getBudgetById(b.id) == null) budgetDao.upsertBudget(b)
            if (rows.groups.isNotEmpty()) budgetDao.upsertGroups(rows.groups)
            for (g in rows.parentGroups) if (budgetDao.getGroupById(g.id) == null) budgetDao.upsertGroup(g)
            if (rows.lineItems.isNotEmpty()) budgetDao.upsertLineItems(rows.lineItems)
            for (tx in rows.transactions) {
                db.transactionDao().upsertTransactionWithSplits(
                    tx,
                    rows.splits.filter { it.transactionId == tx.id },
                )
            }
            if (rows.bills.isNotEmpty()) db.recurringBillDao().upsertBills(rows.bills)
        }
    }

    private data class PushOutcome(
        val pushedCount: Int = 0,
        val offlineError: String? = null,
    )

    private suspend fun pushPendingMutations(): PushOutcome {
        val pending = db.syncDao().getMutationsByStatus(MutationStatus.PENDING)
        if (pending.isEmpty()) return PushOutcome()

        var pushed = 0
        val blockedEntities = mutableSetOf<Pair<String, String>>()

        for (mutation in pending) {
            val entityKey = mutation.entityType to mutation.entityId
            if (entityKey in blockedEntities) {
                continue
            }

            val response = try {
                executeRawMutation(mutation)
            } catch (io: IOException) {
                return PushOutcome(
                    pushedCount = pushed,
                    offlineError = "Offline — changes saved locally",
                )
            }

            response.use { resp ->
                val code = resp.code
                val bodyText = resp.body?.string()

                when {
                    code in 200..299 -> {
                        db.syncDao().deleteMutation(mutation.id)
                        pushed++
                    }
                    code == 404 && mutation.httpMethod == "DELETE" -> {
                        // Already deleted on server; treat as cleanly resolved.
                        db.syncDao().deleteMutation(mutation.id)
                        pushed++
                    }
                    code == 409 || code == 412 -> {
                        blockedEntities += entityKey
                        val detail = extractProblemDetail(bodyText)
                            ?: "Item was modified on another device (HTTP $code)"
                        // Refresh server state so Room reflects authoritative values before snapshotting.
                        runCatching {
                            val currentSeq = db.syncDao().getSyncState()?.lastSeq ?: 0L
                            if (currentSeq > 0L) {
                                pullIncrementalChanges(currentSeq)
                            } else {
                                hydrateInitialState()
                            }
                        }
                        val snapshot = buildLocalServerSnapshot(mutation.entityType, mutation.entityId)
                            ?: bodyText
                        db.syncDao().updateMutationStatus(
                            id = mutation.id,
                            status = MutationStatus.CONFLICT,
                            errorMessage = detail,
                            serverSnapshotJson = snapshot,
                        )
                    }
                    code == 401 || code == 429 -> {
                        // Retryable: expired/invalid session (after refresh failed) or rate limited.
                        // Keep the change queued and stop this batch so it is retried on the next sync.
                        blockedEntities += entityKey
                        val fallback = if (code == 401) {
                            "Sign-in expired (HTTP 401). This change stays queued and will retry after you sign in again."
                        } else {
                            "Too many requests (HTTP 429). This change stays queued and will retry on the next sync."
                        }
                        val detail = extractProblemDetail(bodyText) ?: fallback
                        db.syncDao().updateMutationStatus(
                            id = mutation.id,
                            status = MutationStatus.PENDING,
                            errorMessage = detail,
                            serverSnapshotJson = null,
                        )
                        return PushOutcome(pushedCount = pushed, offlineError = detail)
                    }
                    code in 400..499 -> {
                        blockedEntities += entityKey
                        val detail = extractProblemDetail(bodyText) ?: "Server rejected change (HTTP $code)"
                        db.syncDao().updateMutationStatus(
                            id = mutation.id,
                            status = MutationStatus.FAILED,
                            errorMessage = detail,
                            serverSnapshotJson = bodyText,
                        )
                    }
                    else -> {
                        // 5xx transient server error: keep PENDING and stop pushing for now.
                        val detail = extractProblemDetail(bodyText) ?: "Server error (HTTP $code)"
                        db.syncDao().updateMutationStatus(
                            id = mutation.id,
                            status = MutationStatus.PENDING,
                            errorMessage = detail,
                            serverSnapshotJson = null,
                        )
                        return PushOutcome(pushedCount = pushed, offlineError = detail)
                    }
                }
            }
        }
        return PushOutcome(pushedCount = pushed)
    }

    private suspend fun executeRawMutation(mutation: PendingMutationEntity): okhttp3.Response =
        withContext(Dispatchers.IO) {
            val url = NetworkFactory.PLACEHOLDER_BASE_URL + mutation.endpoint.trimStart('/')
            val builder = Request.Builder().url(url)
            val jsonMediaType = "application/json; charset=utf-8".toMediaType()
            when (mutation.httpMethod.uppercase()) {
                "POST" -> builder.post((mutation.payloadJson ?: "{}").toRequestBody(jsonMediaType))
                "PATCH" -> builder.patch((mutation.payloadJson ?: "{}").toRequestBody(jsonMediaType))
                "PUT" -> builder.put((mutation.payloadJson ?: "{}").toRequestBody(jsonMediaType))
                "DELETE" -> {
                    if (mutation.payloadJson != null) {
                        builder.delete(mutation.payloadJson.toRequestBody(jsonMediaType))
                    } else {
                        builder.delete()
                    }
                }
                else -> builder.method(mutation.httpMethod.uppercase(), mutation.payloadJson?.toRequestBody(jsonMediaType))
            }
            okHttpClient.newCall(builder.build()).execute()
        }

    private suspend fun hydrateInitialState(): Int {
        val summaries = budgetApi.listBudgets()
        val details = summaries.map { summary ->
            budgetApi.getBudgetMonth(summary.year, summary.month)
        }

        val allTransactions = mutableListOf<com.tallyzero.app.core.network.TransactionDto>()
        var offset = 0
        val pageSize = 200
        while (true) {
            val page = transactionApi.listTransactions(limit = pageSize, offset = offset)
            allTransactions += page.items
            offset += page.items.size
            if (page.items.isEmpty() || offset >= page.total) break
        }

        val recurringBills = recurringApi.listRecurringBills()

        db.withTransaction {
            val budgetDao = db.budgetDao()
            val txDao = db.transactionDao()
            val billDao = db.recurringBillDao()

            for (detail in details) {
                budgetDao.upsertBudget(SyncMappers.budgetFromDetail(detail))
                budgetDao.upsertGroups(detail.groups.map { SyncMappers.groupFromDto(it) })
                budgetDao.upsertLineItems(
                    detail.groups.flatMap { g -> g.lineItems.map { SyncMappers.lineItemFromDto(it) } }
                )
            }

            for (txDto in allTransactions) {
                val (txEntity, splits) = SyncMappers.transactionFromDto(txDto)
                txDao.upsertTransactionWithSplits(txEntity, splits)
            }

            billDao.upsertBills(recurringBills.map { SyncMappers.recurringFromDto(it) })
        }

        // Advance lastSeq to the latest server sync cursor (and apply any concurrent delta).
        val deltaCount = pullIncrementalChanges(0L, pageLimit = 1000)
        return details.size + allTransactions.size + recurringBills.size + deltaCount
    }

    private suspend fun pullIncrementalChanges(startSeq: Long, pageLimit: Int = 200): Int {
        var cursor = startSeq
        var totalApplied = 0

        while (true) {
            val batch = syncApi.getChanges(sinceSeq = cursor, limit = pageLimit)
            db.withTransaction {
                for (change in batch.changes) {
                    applySyncChange(change)
                }
                val existing = db.syncDao().getSyncState() ?: SyncStateEntity()
                db.syncDao().upsertSyncState(
                    existing.copy(lastSeq = maxOf(existing.lastSeq, batch.nextSeq))
                )
            }
            totalApplied += batch.changes.size
            if (!batch.hasMore || batch.nextSeq <= cursor) {
                break
            }
            cursor = batch.nextSeq
        }

        return totalApplied
    }

    private suspend fun applySyncChange(change: SyncChangeDto) {
        val record = change.record
        val isDelete = change.operation == "delete"
        when (change.entityType) {
            "budgets" -> {
                if (record != null) {
                    db.budgetDao().upsertBudget(SyncMappers.budgetFromSyncRecord(record))
                } else if (isDelete) {
                    db.budgetDao().markBudgetDeleted(change.entityId, change.changedAt)
                }
            }
            "category_groups" -> {
                if (record != null) {
                    db.budgetDao().upsertGroup(SyncMappers.groupFromSyncRecord(record))
                } else if (isDelete) {
                    db.budgetDao().markGroupDeleted(change.entityId, change.changedAt)
                }
            }
            "line_items" -> {
                if (record != null) {
                    db.budgetDao().upsertLineItem(SyncMappers.lineItemFromSyncRecord(record))
                } else if (isDelete) {
                    db.budgetDao().markLineItemDeleted(change.entityId, change.changedAt)
                }
            }
            "recurring_bills" -> {
                if (record != null) {
                    db.recurringBillDao().upsertBill(SyncMappers.recurringFromSyncRecord(record))
                } else if (isDelete) {
                    db.recurringBillDao().markBillDeleted(change.entityId, change.changedAt)
                }
            }
            "transactions" -> {
                if (record != null) {
                    val (tx, splits) = SyncMappers.transactionFromSyncRecord(record)
                    db.transactionDao().upsertTransactionWithSplits(tx, splits)
                } else if (isDelete) {
                    db.transactionDao().markTransactionDeleted(change.entityId, change.changedAt)
                }
            }
        }
    }

    private suspend fun lookupLatestLocalVersion(entityType: String, entityId: String): Int? =
        when (entityType) {
            "budgets" -> db.budgetDao().getBudgetById(entityId)?.version
            "category_groups" -> db.budgetDao().getGroupById(entityId)?.version
            "line_items" -> db.budgetDao().getLineItemById(entityId)?.version
            "transactions" -> db.transactionDao().getTransactionById(entityId)?.version
            "recurring_bills" -> db.recurringBillDao().getBillById(entityId)?.version
            else -> null
        }

    private suspend fun buildLocalServerSnapshot(entityType: String, entityId: String): String? =
        when (entityType) {
            "budgets" -> db.budgetDao().getBudgetById(entityId)?.let { b ->
                buildJsonObject {
                    put("id", b.id)
                    put("year", b.year)
                    put("month", b.month)
                    put("starting_checking_balance_cents", b.startingCheckingBalanceCents)
                    put("version", b.version)
                    put("updated_at", b.updatedAt)
                }.toString()
            }
            "category_groups" -> db.budgetDao().getGroupById(entityId)?.let { g ->
                buildJsonObject {
                    put("id", g.id)
                    put("name", g.name)
                    put("kind", g.kind)
                    put("sort_order", g.sortOrder)
                    put("version", g.version)
                    put("updated_at", g.updatedAt)
                }.toString()
            }
            "line_items" -> db.budgetDao().getLineItemById(entityId)?.let { item ->
                buildJsonObject {
                    put("id", item.id)
                    put("name", item.name)
                    put("planned_cents", item.plannedCents)
                    put("version", item.version)
                    put("updated_at", item.updatedAt)
                }.toString()
            }
            "transactions" -> db.transactionDao().getTransactionById(entityId)?.let { tx ->
                buildJsonObject {
                    put("id", tx.id)
                    put("merchant", tx.merchant)
                    put("total_cents", tx.totalCents)
                    put("occurred_on", tx.occurredOn)
                    put("version", tx.version)
                    put("updated_at", tx.updatedAt)
                }.toString()
            }
            "recurring_bills" -> db.recurringBillDao().getBillById(entityId)?.let { bill ->
                buildJsonObject {
                    put("id", bill.id)
                    put("name", bill.name)
                    put("amount_cents", bill.amountCents)
                    put("due_day", bill.dueDay)
                    put("version", bill.version)
                    put("updated_at", bill.updatedAt)
                }.toString()
            }
            else -> null
        }

    private fun patchVersionInJson(payloadJson: String, newVersion: Int): String =
        runCatching {
            val obj = json.parseToJsonElement(payloadJson).jsonObject
            val patched = buildJsonObject {
                obj.forEach { (k, v) ->
                    if (k == "version") put(k, JsonPrimitive(newVersion)) else put(k, v)
                }
                if (!obj.containsKey("version")) {
                    put("version", JsonPrimitive(newVersion))
                }
            }
            patched.toString()
        }.getOrDefault(payloadJson)

    private fun patchVersionQueryParam(endpoint: String, newVersion: Int): String {
        val regex = Regex("([?&])version=\\d+")
        return if (regex.containsMatchIn(endpoint)) {
            endpoint.replace(regex, "$1version=$newVersion")
        } else {
            val sep = if (endpoint.contains('?')) '&' else '?'
            endpoint + sep + "version=" + newVersion
        }
    }

    private fun extractProblemDetail(bodyText: String?): String? {
        if (bodyText.isNullOrBlank()) return null
        return runCatching {
            val obj: JsonObject = json.parseToJsonElement(bodyText).jsonObject
            (obj["detail"] as? JsonPrimitive)?.content
                ?: (obj["title"] as? JsonPrimitive)?.content
        }.getOrNull()
    }

    private suspend fun recordSyncError(message: String) {
        val existing = db.syncDao().getSyncState() ?: SyncStateEntity()
        db.syncDao().upsertSyncState(existing.copy(lastError = message))
    }
}
