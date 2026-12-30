package com.tallyzero.app.feature.budget

import androidx.room.withTransaction
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.network.ApiErrorParser
import com.tallyzero.app.core.network.BudgetApi
import com.tallyzero.app.core.network.BudgetCopyRequestDto
import com.tallyzero.app.core.network.BudgetCreateRequestDto
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import com.tallyzero.app.core.network.BudgetDetailDto
import com.tallyzero.app.core.network.BudgetUpdateRequestDto
import com.tallyzero.app.core.network.GroupCreateRequestDto
import com.tallyzero.app.core.network.GroupReorderRequestDto
import com.tallyzero.app.core.network.GroupUpdateRequestDto
import com.tallyzero.app.core.network.LineItemCreateRequestDto
import com.tallyzero.app.core.network.LineItemReorderRequestDto
import com.tallyzero.app.core.network.LineItemUpdateRequestDto
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.SimpleFinApi
import com.tallyzero.app.core.network.SplitInputDto
import com.tallyzero.app.core.network.TransactionApi
import com.tallyzero.app.core.network.TransactionCreateRequestDto
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncMappers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import java.util.UUID

sealed interface RepoResult<out T> {
    data class Success<T>(val data: T, val queuedOffline: Boolean = false) : RepoResult<T>
    data class Error(val message: String) : RepoResult<Nothing>
}

class BudgetRepository(
    private val db: TallyZeroDatabase,
    private val budgetApi: BudgetApi,
    private val transactionApi: TransactionApi,
    private val simpleFinApi: SimpleFinApi,
    private val syncEngine: SyncEngine,
    private val json: Json = NetworkFactory.createJson(),
) {
    private val budgetDao = db.budgetDao()
    private val transactionDao = db.transactionDao()

    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeBudgetForMonth(year: Int, month: Int): Flow<ComputedBudget?> {
        return budgetDao.observeLiveBudgetForMonth(year, month).flatMapLatest { budget ->
            if (budget == null) {
                flowOf(null)
            } else {
                combine(
                    budgetDao.observeGroupsForBudget(budget.id),
                    budgetDao.observeLineItemsForBudget(budget.id),
                    transactionDao.observeTransactionsForBudget(budget.id),
                ) { groups, items, transactions ->
                    BudgetCalculations.computeBudget(budget, groups, items, transactions)
                }
            }
        }
    }

    fun observeAllBudgets(): Flow<List<BudgetEntity>> = budgetDao.observeLiveBudgets()

    fun observeItemTransactions(budgetId: String, lineItemId: String): Flow<List<ItemTransactionRow>> {
        return transactionDao.observeTransactionsForBudget(budgetId).map { txs ->
            BudgetCalculations.transactionsForLineItem(lineItemId, txs)
        }
    }

    fun observeComputedLineItem(budgetId: String, lineItemId: String): Flow<ComputedLineItem?> {
        return combine(
            budgetDao.observeGroupsForBudget(budgetId),
            budgetDao.observeLineItemsForBudget(budgetId),
            transactionDao.observeTransactionsForBudget(budgetId),
        ) { groups, items, transactions ->
            val item = items.firstOrNull { it.id == lineItemId && it.deletedAt == null } ?: return@combine null
            val group = groups.firstOrNull { it.id == item.groupId }
            // Shared with computeBudget so refunds subtract here exactly as on the Budget screen.
            BudgetCalculations.computeLineItem(item, group?.kind ?: "expense", transactions)
        }
    }

    suspend fun fetchSimpleFinAvailableBalance(): Long? {
        return try {
            val status = simpleFinApi.getStatus()
            if (status.connected) status.lastAvailableBalanceCents else null
        } catch (_: Exception) {
            null
        }
    }

    suspend fun createBudget(
        year: Int,
        month: Int,
        seedDefaultGroups: Boolean = true,
        startingCheckingBalanceCents: Long = 0L,
    ): RepoResult<BudgetEntity> {
        val now = Instant.now().toString()
        val id = UUID.randomUUID().toString()
        val optimistic = BudgetEntity(
            id = id,
            year = year,
            month = month,
            currencyCode = "USD",
            startingCheckingBalanceCents = startingCheckingBalanceCents,
            version = 1,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        budgetDao.upsertBudget(optimistic)

        val request = BudgetCreateRequestDto(
            year = year,
            month = month,
            currencyCode = "USD",
            id = id,
            seedDefaultGroups = seedDefaultGroups,
            startingCheckingBalanceCents = startingCheckingBalanceCents,
        )
        return try {
            val detail = budgetApi.createBudget(request)
            persistBudgetDetail(detail)
            RepoResult.Success(SyncMappers.budgetFromDetail(detail))
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "budget",
                entityId = id,
                operation = "CREATE",
                endpoint = "api/v1/budgets",
                httpMethod = "POST",
                payloadJson = json.encodeToString(request),
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.markBudgetDeleted(id, now)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.markBudgetDeleted(id, now)
            RepoResult.Error(e.message ?: "Failed to create budget")
        }
    }

    suspend fun copyBudget(
        targetYear: Int,
        targetMonth: Int,
        sourceYear: Int,
        sourceMonth: Int,
        overwrite: Boolean,
        periodStartDate: String? = null,
    ): RepoResult<BudgetEntity> {
        return try {
            val existing = budgetDao.getLiveBudgetForMonth(targetYear, targetMonth)
            val cleanStart = periodStartDate?.trim()?.ifBlank { null }
            val detail = budgetApi.copyBudget(
                year = targetYear,
                month = targetMonth,
                srcYear = sourceYear,
                srcMonth = sourceMonth,
                overwrite = overwrite,
                body = cleanStart?.let { BudgetCopyRequestDto(periodStartDate = it) },
            )
            if (existing != null && existing.id != detail.id) {
                budgetDao.markBudgetDeleted(existing.id, Instant.now().toString())
            }
            persistBudgetDetail(detail)
            RepoResult.Success(SyncMappers.budgetFromDetail(detail))
        } catch (_: IOException) {
            RepoResult.Error("Copying a budget requires a network connection.")
        } catch (e: HttpException) {
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            RepoResult.Error(e.message ?: "Failed to copy budget")
        }
    }

    suspend fun updateStartingCheckingBalance(
        budget: BudgetEntity,
        startingBalanceCents: Long,
    ): RepoResult<BudgetEntity> {
        val now = Instant.now().toString()
        val optimistic = budget.copy(
            startingCheckingBalanceCents = startingBalanceCents,
            updatedAt = now,
        )
        budgetDao.upsertBudget(optimistic)

        val request = BudgetUpdateRequestDto(
            version = budget.version,
            startingCheckingBalanceCents = startingBalanceCents,
        )
        return try {
            val detail = budgetApi.updateBudget(budget.id, request)
            persistBudgetDetail(detail)
            RepoResult.Success(SyncMappers.budgetFromDetail(detail))
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "budget",
                entityId = budget.id,
                operation = "UPDATE",
                endpoint = "api/v1/budgets/${budget.id}",
                httpMethod = "PATCH",
                payloadJson = json.encodeToString(request),
                baseVersion = budget.version,
                baseUpdatedAt = budget.updatedAt,
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.upsertBudget(budget)
            if (isVersionConflict(e.code())) refreshVersionsFromServer()
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.upsertBudget(budget)
            RepoResult.Error(e.message ?: "Failed to update starting balance")
        }
    }

    suspend fun updatePeriodStartDate(
        budget: BudgetEntity,
        periodStartDate: String?,
    ): RepoResult<BudgetEntity> {
        val latest = budgetDao.getBudgetById(budget.id) ?: budget
        val cleanDate = periodStartDate?.trim()?.ifBlank { null }
        val now = Instant.now().toString()
        val optimistic = latest.copy(
            periodStartDate = cleanDate,
            updatedAt = now,
        )
        budgetDao.upsertBudget(optimistic)

        val requestBody = buildJsonObject {
            put("version", JsonPrimitive(latest.version))
            put("period_start_date", cleanDate?.let { JsonPrimitive(it) } ?: JsonNull)
        }
        return try {
            val detail = budgetApi.updateBudgetPeriodStart(latest.id, requestBody)
            persistBudgetDetail(detail)
            RepoResult.Success(SyncMappers.budgetFromDetail(detail))
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "budget",
                entityId = latest.id,
                operation = "UPDATE",
                endpoint = "api/v1/budgets/${latest.id}",
                httpMethod = "PATCH",
                payloadJson = requestBody.toString(),
                baseVersion = latest.version,
                baseUpdatedAt = latest.updatedAt,
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.upsertBudget(latest)
            if (isVersionConflict(e.code())) refreshVersionsFromServer()
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.upsertBudget(latest)
            RepoResult.Error(e.message ?: "Failed to update budget start date")
        }
    }

    suspend fun zeroBudgetPlanned(budgetId: String): RepoResult<Unit> {
        val now = Instant.now().toString()
        val previousItems = budgetDao.getLineItemsForBudget(budgetId)
        val zeroed = previousItems.map { it.copy(plannedCents = 0L, updatedAt = now) }
        budgetDao.upsertLineItems(zeroed)

        return try {
            val detail = budgetApi.zeroBudgetPlanned(budgetId)
            persistBudgetDetail(detail)
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "budget",
                entityId = budgetId,
                operation = "UPDATE",
                endpoint = "api/v1/budgets/$budgetId/zero-planned",
                httpMethod = "POST",
                payloadJson = "{}",
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.upsertLineItems(previousItems)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.upsertLineItems(previousItems)
            RepoResult.Error(e.message ?: "Failed to zero planned amounts")
        }
    }

    suspend fun deleteBudget(budget: BudgetEntity): RepoResult<Unit> {
        val now = Instant.now().toString()
        budgetDao.markBudgetDeleted(budget.id, now)
        return try {
            val resp = budgetApi.deleteBudget(budget.id, version = budget.version)
            if (!resp.isSuccessful && resp.code() != 404) {
                budgetDao.upsertBudget(budget)
                if (isVersionConflict(resp.code())) refreshVersionsFromServer()
                return RepoResult.Error("Could not delete budget (HTTP ${resp.code()})")
            }
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "budget",
                entityId = budget.id,
                operation = "DELETE",
                endpoint = "api/v1/budgets/${budget.id}?version=${budget.version}",
                httpMethod = "DELETE",
                baseVersion = budget.version,
                baseUpdatedAt = budget.updatedAt,
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: Exception) {
            budgetDao.upsertBudget(budget)
            if (e is HttpException && isVersionConflict(e.code())) refreshVersionsFromServer()
            RepoResult.Error(e.message ?: "Failed to delete budget")
        }
    }

    suspend fun createGroup(
        budgetId: String,
        name: String,
        kind: String,
    ): RepoResult<CategoryGroupEntity> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return RepoResult.Error("Group name cannot be empty")

        val now = Instant.now().toString()
        val id = UUID.randomUUID().toString()
        val existingGroups = budgetDao.getGroupsForBudget(budgetId)
        val nextSortOrder = (existingGroups.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val optimistic = CategoryGroupEntity(
            id = id,
            budgetId = budgetId,
            name = trimmed,
            kind = kind,
            sortOrder = nextSortOrder,
            version = 1,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        budgetDao.upsertGroup(optimistic)

        val request = GroupCreateRequestDto(
            name = trimmed,
            kind = kind,
            sortOrder = nextSortOrder,
            id = id,
        )
        return try {
            val dto = budgetApi.createGroup(budgetId, request)
            val entity = SyncMappers.groupFromDto(dto)
            budgetDao.upsertGroup(entity)
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "category_group",
                entityId = id,
                operation = "CREATE",
                endpoint = "api/v1/budgets/$budgetId/groups",
                httpMethod = "POST",
                payloadJson = json.encodeToString(request),
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.markGroupDeleted(id, now)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.markGroupDeleted(id, now)
            RepoResult.Error(e.message ?: "Failed to create group")
        }
    }

    suspend fun updateGroup(
        group: CategoryGroupEntity,
        name: String,
    ): RepoResult<CategoryGroupEntity> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return RepoResult.Error("Group name cannot be empty")

        val now = Instant.now().toString()
        val optimistic = group.copy(name = trimmed, updatedAt = now)
        budgetDao.upsertGroup(optimistic)

        val request = GroupUpdateRequestDto(
            version = group.version,
            name = trimmed,
        )
        return try {
            val dto = budgetApi.updateGroup(group.id, request)
            val entity = SyncMappers.groupFromDto(dto)
            budgetDao.upsertGroup(entity)
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "category_group",
                entityId = group.id,
                operation = "UPDATE",
                endpoint = "api/v1/groups/${group.id}",
                httpMethod = "PATCH",
                payloadJson = json.encodeToString(request),
                baseVersion = group.version,
                baseUpdatedAt = group.updatedAt,
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.upsertGroup(group)
            if (isVersionConflict(e.code())) refreshVersionsFromServer()
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.upsertGroup(group)
            RepoResult.Error(e.message ?: "Failed to update group")
        }
    }

    suspend fun deleteGroup(group: CategoryGroupEntity): RepoResult<Unit> {
        val now = Instant.now().toString()
        val items = budgetDao.getLineItemsForGroup(group.id)
        db.withTransaction {
            budgetDao.markGroupDeleted(group.id, now)
            items.forEach { budgetDao.markLineItemDeleted(it.id, now) }
        }
        return try {
            val resp = budgetApi.deleteGroup(group.id, version = group.version)
            if (!resp.isSuccessful && resp.code() != 404) {
                db.withTransaction {
                    budgetDao.upsertGroup(group)
                    budgetDao.upsertLineItems(items)
                }
                if (isVersionConflict(resp.code())) refreshVersionsFromServer()
                return RepoResult.Error("Could not delete group (HTTP ${resp.code()})")
            }
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "category_group",
                entityId = group.id,
                operation = "DELETE",
                endpoint = "api/v1/groups/${group.id}?version=${group.version}",
                httpMethod = "DELETE",
                baseVersion = group.version,
                baseUpdatedAt = group.updatedAt,
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: Exception) {
            db.withTransaction {
                budgetDao.upsertGroup(group)
                budgetDao.upsertLineItems(items)
            }
            if (e is HttpException && isVersionConflict(e.code())) refreshVersionsFromServer()
            RepoResult.Error(e.message ?: "Failed to delete group")
        }
    }

    suspend fun reorderGroups(budgetId: String, orderedGroupIds: List<String>): RepoResult<Unit> {
        val now = Instant.now().toString()
        val previous = budgetDao.getGroupsForBudget(budgetId)
        val byId = previous.associateBy { it.id }
        val updated = orderedGroupIds.mapIndexedNotNull { index, id ->
            byId[id]?.copy(sortOrder = index, updatedAt = now)
        }
        budgetDao.upsertGroups(updated)

        val request = GroupReorderRequestDto(groupIds = orderedGroupIds)
        return try {
            val detail = budgetApi.reorderGroups(budgetId, request)
            persistBudgetDetail(detail)
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "budget",
                entityId = budgetId,
                operation = "UPDATE",
                endpoint = "api/v1/budgets/$budgetId/groups/reorder",
                httpMethod = "POST",
                payloadJson = json.encodeToString(request),
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.upsertGroups(previous)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.upsertGroups(previous)
            RepoResult.Error(e.message ?: "Failed to reorder groups")
        }
    }

    /**
     * Pulls the server's latest records (including `version`) into Room. Best effort: the edit that
     * triggered this already succeeded or was already rolled back, so a sync failure is ignored.
     */
    private suspend fun refreshVersionsFromServer() {
        runCatching { syncEngine.syncNow() }
    }

    private suspend fun budgetHasAutoRemainder(budgetId: String): Boolean =
        budgetDao.getLineItemsForBudget(budgetId).any {
            it.autoRemainder && it.deletedAt == null && it.archivedAt == null
        }

    /**
     * The server bumps the `version` of auto-remainder line items when other line items in the
     * budget change, but only returns the edited item. Pull so Room does not keep a stale version.
     */
    private suspend fun refreshIfAutoRemainderAffected(budgetId: String, localRemainderChanged: Boolean) {
        if (localRemainderChanged || budgetHasAutoRemainder(budgetId)) {
            refreshVersionsFromServer()
        }
    }

    private fun isVersionConflict(code: Int): Boolean = code == 409 || code == 412

    /** Latest known version for [item]: UI state can lag behind Room after a background sync. */
    private suspend fun latestLineItemVersion(item: LineItemEntity): Int =
        maxOf(item.version, budgetDao.getLineItemById(item.id)?.version ?: item.version)

    /** @return true if any line item in the budget was changed locally. */
    private suspend fun recomputeAutoRemainderLocally(budgetId: String, preferredAutoId: String? = null): Boolean {
        val groups = budgetDao.getGroupsForBudget(budgetId)
        val items = budgetDao.getLineItemsForBudget(budgetId)
        val normalized = if (preferredAutoId != null) {
            items.map { item ->
                if (item.id == preferredAutoId) item else if (item.autoRemainder) item.copy(autoRemainder = false) else item
            }
        } else {
            items
        }
        val recomputed = BudgetCalculations.recomputeAutoRemainder(groups, normalized)
        val changed = recomputed.filterIndexed { idx, next -> next != items[idx] }
        if (changed.isNotEmpty()) {
            budgetDao.upsertLineItems(changed)
        }
        return changed.isNotEmpty()
    }

    suspend fun createLineItem(
        budgetId: String,
        groupId: String,
        name: String,
        plannedCents: Long,
        isSinkingFund: Boolean = false,
        sinkingTargetCents: Long? = null,
        dueDay: Int? = null,
        autoRemainder: Boolean = false,
    ): RepoResult<LineItemEntity> {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return RepoResult.Error("Item name cannot be empty")
        if (plannedCents < 0L) return RepoResult.Error("Planned amount cannot be negative")

        val now = Instant.now().toString()
        val id = UUID.randomUUID().toString()
        val existing = budgetDao.getLineItemsForGroup(groupId)
        val nextSortOrder = (existing.maxOfOrNull { it.sortOrder } ?: -1) + 1
        val optimistic = LineItemEntity(
            id = id,
            budgetId = budgetId,
            groupId = groupId,
            name = trimmed,
            plannedCents = plannedCents,
            isSinkingFund = isSinkingFund,
            sinkingTargetCents = sinkingTargetCents,
            sinkingCarryoverCents = 0L,
            dueDay = dueDay,
            autoRemainder = autoRemainder,
            sortOrder = nextSortOrder,
            version = 1,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        budgetDao.upsertLineItem(optimistic)
        recomputeAutoRemainderLocally(budgetId, preferredAutoId = if (autoRemainder) id else null)

        val request = LineItemCreateRequestDto(
            name = trimmed,
            plannedCents = plannedCents,
            isSinkingFund = isSinkingFund,
            sinkingTargetCents = sinkingTargetCents,
            dueDay = dueDay,
            autoRemainder = autoRemainder,
            sortOrder = nextSortOrder,
            id = id,
        )
        return try {
            val dto = budgetApi.createLineItem(groupId, request)
            val entity = SyncMappers.lineItemFromDto(dto)
            budgetDao.upsertLineItem(entity)
            val remainderChanged =
                recomputeAutoRemainderLocally(budgetId, preferredAutoId = if (entity.autoRemainder) entity.id else null)
            refreshIfAutoRemainderAffected(budgetId, remainderChanged)
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "line_item",
                entityId = id,
                operation = "CREATE",
                endpoint = "api/v1/groups/$groupId/line-items",
                httpMethod = "POST",
                payloadJson = json.encodeToString(request),
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.markLineItemDeleted(id, now)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.markLineItemDeleted(id, now)
            RepoResult.Error(e.message ?: "Failed to create item")
        }
    }

    suspend fun updateLineItem(
        item: LineItemEntity,
        name: String? = null,
        plannedCents: Long? = null,
        groupId: String? = null,
        isSinkingFund: Boolean? = null,
        sinkingTargetCents: Long? = null,
        dueDay: Int? = null,
        autoRemainder: Boolean? = null,
    ): RepoResult<LineItemEntity> {
        val baseVersion = latestLineItemVersion(item)
        val nextName = name?.trim() ?: item.name
        if (nextName.isEmpty()) return RepoResult.Error("Item name cannot be empty")
        val nextPlanned = plannedCents ?: item.plannedCents
        if (nextPlanned < 0L) return RepoResult.Error("Planned amount cannot be negative")

        val now = Instant.now().toString()
        val nextGroupId = groupId ?: item.groupId
        val nextSortOrder = if (nextGroupId != item.groupId) {
            val targetItems = budgetDao.getLineItemsForGroup(nextGroupId)
            (targetItems.maxOfOrNull { it.sortOrder } ?: -1) + 1
        } else {
            item.sortOrder
        }
        val nextAutoRemainder = autoRemainder ?: item.autoRemainder

        val optimistic = item.copy(
            name = nextName,
            plannedCents = nextPlanned,
            groupId = nextGroupId,
            sortOrder = nextSortOrder,
            isSinkingFund = isSinkingFund ?: item.isSinkingFund,
            sinkingTargetCents = if (isSinkingFund == false) null else (sinkingTargetCents ?: item.sinkingTargetCents),
            dueDay = dueDay ?: item.dueDay,
            autoRemainder = nextAutoRemainder,
            version = baseVersion,
            updatedAt = now,
        )
        budgetDao.upsertLineItem(optimistic)
        recomputeAutoRemainderLocally(
            budgetId = item.budgetId,
            preferredAutoId = if (autoRemainder == true) item.id else null,
        )

        val request = LineItemUpdateRequestDto(
            version = baseVersion,
            name = if (name != null) nextName else null,
            plannedCents = plannedCents,
            groupId = if (groupId != null && groupId != item.groupId) groupId else null,
            isSinkingFund = isSinkingFund,
            sinkingTargetCents = sinkingTargetCents,
            dueDay = dueDay,
            autoRemainder = autoRemainder,
        )
        return try {
            val dto = budgetApi.updateLineItem(item.id, request)
            val entity = SyncMappers.lineItemFromDto(dto)
            budgetDao.upsertLineItem(entity)
            val remainderChanged = recomputeAutoRemainderLocally(
                budgetId = item.budgetId,
                preferredAutoId = if (entity.autoRemainder) entity.id else null,
            )
            refreshIfAutoRemainderAffected(item.budgetId, remainderChanged)
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "line_item",
                entityId = item.id,
                operation = "UPDATE",
                endpoint = "api/v1/line-items/${item.id}",
                httpMethod = "PATCH",
                payloadJson = json.encodeToString(request),
                baseVersion = baseVersion,
                baseUpdatedAt = item.updatedAt,
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.upsertLineItem(item)
            recomputeAutoRemainderLocally(item.budgetId)
            if (isVersionConflict(e.code())) refreshVersionsFromServer()
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.upsertLineItem(item)
            RepoResult.Error(e.message ?: "Failed to update item")
        }
    }

    suspend fun deleteLineItem(item: LineItemEntity): RepoResult<Unit> {
        val now = Instant.now().toString()
        val baseVersion = latestLineItemVersion(item)
        val hasHistoricalSplits = transactionDao.sumLiveSplitsForLineItem(item.id) > 0L
        if (hasHistoricalSplits) {
            budgetDao.upsertLineItem(
                item.copy(
                    archivedAt = now,
                    plannedCents = 0L,
                    autoRemainder = false,
                    updatedAt = now,
                )
            )
        } else {
            budgetDao.markLineItemDeleted(item.id, now)
        }
        val remainderChanged = recomputeAutoRemainderLocally(item.budgetId)
        return try {
            val resp = budgetApi.deleteLineItem(item.id, version = baseVersion)
            if (!resp.isSuccessful && resp.code() != 404) {
                budgetDao.upsertLineItem(item)
                recomputeAutoRemainderLocally(item.budgetId)
                if (isVersionConflict(resp.code())) refreshVersionsFromServer()
                return RepoResult.Error("Could not delete item (HTTP ${resp.code()})")
            }
            refreshIfAutoRemainderAffected(item.budgetId, remainderChanged)
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "line_item",
                entityId = item.id,
                operation = "DELETE",
                endpoint = "api/v1/line-items/${item.id}?version=${baseVersion}",
                httpMethod = "DELETE",
                baseVersion = baseVersion,
                baseUpdatedAt = item.updatedAt,
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: Exception) {
            budgetDao.upsertLineItem(item)
            recomputeAutoRemainderLocally(item.budgetId)
            if (e is HttpException && isVersionConflict(e.code())) refreshVersionsFromServer()
            RepoResult.Error(e.message ?: "Failed to delete item")
        }
    }

    suspend fun reorderLineItems(groupId: String, orderedItemIds: List<String>): RepoResult<Unit> {
        val now = Instant.now().toString()
        val previous = budgetDao.getLineItemsForGroup(groupId)
        val byId = previous.associateBy { it.id }
        val updated = orderedItemIds.mapIndexedNotNull { index, id ->
            byId[id]?.copy(sortOrder = index, updatedAt = now)
        }
        budgetDao.upsertLineItems(updated)

        val request = LineItemReorderRequestDto(lineItemIds = orderedItemIds)
        return try {
            val detail = budgetApi.reorderLineItems(groupId, request)
            persistBudgetDetail(detail)
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "category_group",
                entityId = groupId,
                operation = "UPDATE",
                endpoint = "api/v1/groups/$groupId/line-items/reorder",
                httpMethod = "POST",
                payloadJson = json.encodeToString(request),
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: HttpException) {
            budgetDao.upsertLineItems(previous)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            budgetDao.upsertLineItems(previous)
            RepoResult.Error(e.message ?: "Failed to reorder items")
        }
    }

    suspend fun createItemTransaction(
        budgetId: String,
        lineItemId: String,
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        amountCents: Long,
        isTransfer: Boolean = false,
        isPending: Boolean = false,
    ): RepoResult<TransactionEntity> {
        if (amountCents <= 0L) return RepoResult.Error("Amount must be greater than $0.00")

        val now = Instant.now().toString()
        val txId = UUID.randomUUID().toString()
        val splitId = UUID.randomUUID().toString()
        val cleanMerchant = merchant?.trim()?.takeIf { it.isNotEmpty() }
        val cleanMemo = memo?.trim()?.takeIf { it.isNotEmpty() }

        val optimisticTx = TransactionEntity(
            id = txId,
            budgetId = budgetId,
            kind = kind,
            occurredOn = occurredOn,
            merchant = cleanMerchant,
            memo = cleanMemo,
            totalCents = amountCents,
            isTransfer = isTransfer,
            isPending = isPending,
            version = 1,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        val optimisticSplit = TransactionSplitEntity(
            id = splitId,
            transactionId = txId,
            lineItemId = lineItemId,
            amountCents = amountCents,
            memo = null,
        )
        transactionDao.upsertTransactionWithSplits(optimisticTx, listOf(optimisticSplit))

        val request = TransactionCreateRequestDto(
            budgetId = budgetId,
            kind = kind,
            occurredOn = occurredOn,
            merchant = cleanMerchant,
            memo = cleanMemo,
            totalCents = amountCents,
            isTransfer = isTransfer,
            isPending = isPending,
            splits = listOf(SplitInputDto(lineItemId = lineItemId, amountCents = amountCents)),
            id = txId,
        )
        return try {
            val dto = transactionApi.createTransaction(request)
            val (tx, splits) = SyncMappers.transactionFromDto(dto)
            transactionDao.upsertTransactionWithSplits(tx, splits)
            RepoResult.Success(tx)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "transaction",
                entityId = txId,
                operation = "CREATE",
                endpoint = "api/v1/transactions",
                httpMethod = "POST",
                payloadJson = json.encodeToString(request),
            )
            RepoResult.Success(optimisticTx, queuedOffline = true)
        } catch (e: HttpException) {
            transactionDao.markTransactionDeleted(txId, now)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            transactionDao.markTransactionDeleted(txId, now)
            RepoResult.Error(e.message ?: "Failed to create transaction")
        }
    }

    private suspend fun persistBudgetDetail(detail: BudgetDetailDto) {
        val now = Instant.now().toString()
        val budgetEntity = SyncMappers.budgetFromDetail(detail)
        val groupEntities = detail.groups.map(SyncMappers::groupFromDto)
        val itemEntities = detail.groups.flatMap { g -> g.lineItems.map(SyncMappers::lineItemFromDto) }
        val serverGroupIds = groupEntities.map { it.id }.toSet()
        val serverItemIds = itemEntities.map { it.id }.toSet()

        db.withTransaction {
            budgetDao.upsertBudget(budgetEntity)
            val existingGroups = budgetDao.getGroupsForBudget(detail.id)
            existingGroups.filter { it.id !in serverGroupIds }.forEach {
                budgetDao.markGroupDeleted(it.id, now)
            }
            val existingItems = budgetDao.getLineItemsForBudget(detail.id)
            existingItems.filter { it.id !in serverItemIds }.forEach {
                budgetDao.markLineItemDeleted(it.id, now)
            }
            budgetDao.upsertGroups(groupEntities)
            budgetDao.upsertLineItems(itemEntities)
        }
    }

    private fun parseHttpError(e: HttpException): String = ApiErrorParser.fromThrowable(e)
}
