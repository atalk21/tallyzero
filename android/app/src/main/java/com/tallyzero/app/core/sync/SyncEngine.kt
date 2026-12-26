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
    ) { syncing, state, pending, conflicts ->
        SyncStatus(
            isSyncing = syncing,
            lastSeq = state?.lastSeq ?: 0L,
            lastSyncedAtEpochMs = state?.lastSyncedAtEpochMs,
            pendingCount = pending,
            conflictCount = conflicts,
            lastError = state?.lastError,
        )
    }

    val conflictsFlow: Flow<List<PendingMutationEntity>> = db.syncDao().observeConflicts()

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
            val now = clockEpochMs()
            db.syncDao().upsertSyncState(
                updatedState.copy(
                    lastSyncedAtEpochMs = now,
                    lastError = if (conflicts > 0) "$conflicts sync conflict(s) need review" else null,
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
