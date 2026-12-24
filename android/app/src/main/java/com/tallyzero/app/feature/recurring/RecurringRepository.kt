package com.tallyzero.app.feature.recurring

import androidx.room.withTransaction
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.RecurringBillEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.ApiErrorParser
import com.tallyzero.app.core.network.ApplyRecurringResultDto
import com.tallyzero.app.core.network.BudgetDetailDto
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.RecurringApi
import com.tallyzero.app.core.network.RecurringBillCreateRequestDto
import com.tallyzero.app.core.network.RecurringBillUpdateRequestDto
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncMappers
import com.tallyzero.app.feature.budget.BudgetRepository
import com.tallyzero.app.feature.budget.RepoResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import java.util.UUID

data class SinkingFundRow(
    val budgetId: String,
    val lineItemId: String,
    val name: String,
    val groupName: String,
    val carryoverCents: Long,
    val plannedCents: Long,
    val spentCents: Long,
    val availableCents: Long,
    val targetCents: Long?,
    val progressFraction: Float?,
)

data class SinkingFundsMonthState(
    val budget: BudgetEntity?,
    val funds: List<SinkingFundRow>,
)

data class BudgetItemOption(
    val groupName: String,
    val lineItemName: String,
) {
    val label: String get() = "$groupName / $lineItemName"
}

/** Display label of the budget item a bill feeds (its own name when nothing is designated). */
fun designatedBudgetItemLabel(bill: RecurringBillEntity): String {
    val group = bill.categoryGroupName?.trim()?.ifBlank { null } ?: "Bills"
    val item = bill.lineItemName?.trim()?.ifBlank { null } ?: bill.name
    return "$group / $item"
}

class RecurringRepository(
    private val db: TallyZeroDatabase,
    private val recurringApi: RecurringApi,
    private val budgetRepository: BudgetRepository,
    private val syncEngine: SyncEngine,
    private val json: Json = NetworkFactory.createJson(),
) {
    private val recurringDao = db.recurringBillDao()
    private val budgetDao = db.budgetDao()

    fun observeRecurringBills(): Flow<List<RecurringBillEntity>> =
        recurringDao.observeLiveBills()

    fun observeSinkingFundsForMonth(year: Int, month: Int): Flow<SinkingFundsMonthState> {
        return budgetRepository.observeBudgetForMonth(year, month).map { computed ->
            if (computed == null) {
                SinkingFundsMonthState(budget = null, funds = emptyList())
            } else {
                val funds = computed.groups.flatMap { group ->
                    group.items
                        .filter { it.entity.isSinkingFund }
                        .map { item ->
                            val carryover = item.entity.sinkingCarryoverCents
                            val planned = item.entity.plannedCents
                            val spent = item.actualCents
                            val available = item.sinkingAvailableCents ?: (carryover + planned - spent)
                            val target = item.entity.sinkingTargetCents
                            val progress = target?.takeIf { it > 0L }?.let { tgt ->
                                (available.coerceAtLeast(0L).toDouble() / tgt.toDouble())
                                    .coerceIn(0.0, 1.0)
                                    .toFloat()
                            }
                            SinkingFundRow(
                                budgetId = computed.budget.id,
                                lineItemId = item.entity.id,
                                name = item.entity.name,
                                groupName = group.entity.name,
                                carryoverCents = carryover,
                                plannedCents = planned,
                                spentCents = spent,
                                availableCents = available,
                                targetCents = target,
                                progressFraction = progress,
                            )
                        }
                }
                SinkingFundsMonthState(budget = computed.budget, funds = funds)
            }
        }
    }

    suspend fun createBill(
        name: String,
        categoryGroupName: String?,
        amountCents: Long,
        dueDay: Int,
        isActive: Boolean = true,
        cadence: String = RecurringCalculations.CADENCE_MONTHLY,
        dueMonth: Int? = null,
        lastPaidAmountCents: Long? = null,
        lineItemName: String? = null,
    ): RepoResult<RecurringBillEntity> {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return RepoResult.Error("Bill name is required")
        if (amountCents < 0L) return RepoResult.Error("Amount cannot be negative")
        if (dueDay !in 1..31) return RepoResult.Error("Due day must be between 1 and 31")
        val resolvedDueMonth = if (cadence == RecurringCalculations.CADENCE_MONTHLY) null else dueMonth
        if (cadence != RecurringCalculations.CADENCE_MONTHLY && (resolvedDueMonth == null || resolvedDueMonth !in 1..12)) {
            return RepoResult.Error("Due month (1-12) is required for 6-month or annual bills")
        }

        val id = UUID.randomUUID().toString()
        val now = Instant.now().toString()
        val cleanGroup = categoryGroupName?.trim()?.ifBlank { null }
        val cleanLineItem = lineItemName?.trim()?.ifBlank { null }

        val optimistic = RecurringBillEntity(
            id = id,
            name = cleanName,
            categoryGroupName = cleanGroup,
            amountCents = amountCents,
            dueDay = dueDay,
            cadence = cadence,
            dueMonth = resolvedDueMonth,
            lastPaidAmountCents = lastPaidAmountCents,
            lineItemName = cleanLineItem,
            isActive = isActive,
            version = 1,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        recurringDao.upsertBill(optimistic)

        val request = RecurringBillCreateRequestDto(
            name = cleanName,
            categoryGroupName = cleanGroup,
            amountCents = amountCents,
            dueDay = dueDay,
            cadence = cadence,
            dueMonth = resolvedDueMonth,
            lastPaidAmountCents = lastPaidAmountCents,
            lineItemName = cleanLineItem,
            isActive = isActive,
            id = id,
        )

        return try {
            val dto = recurringApi.createRecurringBill(request)
            val entity = SyncMappers.recurringFromDto(dto)
            db.withTransaction {
                if (entity.id != id) {
                    recurringDao.markBillDeleted(id, now)
                }
                recurringDao.upsertBill(entity)
            }
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "recurring_bills",
                entityId = id,
                operation = "CREATE",
                endpoint = "api/v1/recurring-bills",
                httpMethod = "POST",
                payloadJson = json.encodeToString(request),
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            recurringDao.markBillDeleted(id, now)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            recurringDao.markBillDeleted(id, now)
            RepoResult.Error(e.message ?: "Failed to create recurring bill")
        }
    }

    suspend fun updateBill(
        existing: RecurringBillEntity,
        name: String,
        categoryGroupName: String?,
        amountCents: Long,
        dueDay: Int,
        isActive: Boolean,
        cadence: String = existing.cadence,
        dueMonth: Int? = existing.dueMonth,
        lastPaidAmountCents: Long? = existing.lastPaidAmountCents,
        lineItemName: String? = existing.lineItemName,
    ): RepoResult<RecurringBillEntity> {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return RepoResult.Error("Bill name is required")
        if (amountCents < 0L) return RepoResult.Error("Amount cannot be negative")
        if (dueDay !in 1..31) return RepoResult.Error("Due day must be between 1 and 31")
        val resolvedDueMonth = if (cadence == RecurringCalculations.CADENCE_MONTHLY) null else dueMonth
        if (cadence != RecurringCalculations.CADENCE_MONTHLY && (resolvedDueMonth == null || resolvedDueMonth !in 1..12)) {
            return RepoResult.Error("Due month (1-12) is required for 6-month or annual bills")
        }

        val now = Instant.now().toString()
        val cleanGroup = categoryGroupName?.trim()?.ifBlank { null }
        val cleanLineItem = lineItemName?.trim()?.ifBlank { null }

        val optimistic = existing.copy(
            name = cleanName,
            categoryGroupName = cleanGroup,
            amountCents = amountCents,
            dueDay = dueDay,
            cadence = cadence,
            dueMonth = resolvedDueMonth,
            lastPaidAmountCents = lastPaidAmountCents,
            lineItemName = cleanLineItem,
            isActive = isActive,
            updatedAt = now,
        )
        recurringDao.upsertBill(optimistic)

        val request = RecurringBillUpdateRequestDto(
            version = existing.version,
            name = cleanName,
            categoryGroupName = cleanGroup,
            amountCents = amountCents,
            dueDay = dueDay,
            cadence = cadence,
            dueMonth = resolvedDueMonth,
            lastPaidAmountCents = lastPaidAmountCents,
            // "" tells the server to clear a previous designation.
            lineItemName = cleanLineItem ?: "",
            isActive = isActive,
        )

        return try {
            val dto = recurringApi.updateRecurringBill(existing.id, request)
            val entity = SyncMappers.recurringFromDto(dto)
            recurringDao.upsertBill(entity)
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "recurring_bills",
                entityId = existing.id,
                operation = "UPDATE",
                endpoint = "api/v1/recurring-bills/${existing.id}",
                httpMethod = "PATCH",
                payloadJson = json.encodeToString(request),
                baseVersion = existing.version,
                baseUpdatedAt = existing.updatedAt,
            )
            RepoResult.Success(optimistic, queuedOffline = true)
        } catch (e: HttpException) {
            recurringDao.upsertBill(existing)
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            recurringDao.upsertBill(existing)
            RepoResult.Error(e.message ?: "Failed to update recurring bill")
        }
    }

    suspend fun deleteBill(existing: RecurringBillEntity): RepoResult<Unit> {
        val now = Instant.now().toString()
        recurringDao.markBillDeleted(existing.id, now)

        return try {
            val resp = recurringApi.deleteRecurringBill(existing.id, version = existing.version)
            if (!resp.isSuccessful && resp.code() != 404) {
                recurringDao.upsertBill(existing)
                return RepoResult.Error("Could not delete recurring bill (HTTP ${resp.code()})")
            }
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "recurring_bills",
                entityId = existing.id,
                operation = "DELETE",
                endpoint = "api/v1/recurring-bills/${existing.id}?version=${existing.version}",
                httpMethod = "DELETE",
                baseVersion = existing.version,
                baseUpdatedAt = existing.updatedAt,
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: Exception) {
            recurringDao.upsertBill(existing)
            RepoResult.Error(e.message ?: "Failed to delete recurring bill")
        }
    }

    suspend fun applyRecurringToBudget(budgetId: String): RepoResult<ApplyRecurringResultDto> {
        return try {
            val result = recurringApi.applyRecurringToBudget(budgetId)
            persistBudgetDetail(result.budget)
            RepoResult.Success(result)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "budgets",
                entityId = budgetId,
                operation = "UPDATE",
                endpoint = "api/v1/budgets/$budgetId/apply-recurring",
                httpMethod = "POST",
                payloadJson = "{}",
            )
            RepoResult.Error("Offline — apply recurring queued for next sync")
        } catch (e: HttpException) {
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            RepoResult.Error(e.message ?: "Failed to apply recurring bills")
        }
    }

    /** Group / line-item choices from the latest cached budget, for the Budget Item picker. */
    fun observeBudgetItemOptions(): Flow<List<BudgetItemOption>> =
        combine(
            budgetDao.observeLiveBudgets(),
            budgetDao.observeAllLiveLineItems(),
        ) { budgets, items ->
            val latest = budgets.maxWithOrNull(compareBy<BudgetEntity> { it.year }.thenBy { it.month })
                ?: return@combine emptyList()
            val groups = budgetDao.getGroupsForBudget(latest.id)
                .filter { it.deletedAt == null && it.kind != "income" }
                .associateBy { it.id }
            val seen = HashSet<String>()
            items.filter { it.budgetId == latest.id && it.deletedAt == null && it.archivedAt == null }
                .sortedBy { it.sortOrder }
                .mapNotNull { li ->
                    val g = groups[li.groupId] ?: return@mapNotNull null
                    val key = g.name.trim().lowercase() + "|" + li.name.trim().lowercase()
                    if (!seen.add(key)) return@mapNotNull null
                    BudgetItemOption(groupName = g.name, lineItemName = li.name)
                }
                .sortedWith(compareBy({ it.groupName.lowercase() }, { it.lineItemName.lowercase() }))
        }

    private suspend fun persistBudgetDetail(detail: BudgetDetailDto) {
        val budget = SyncMappers.budgetFromDetail(detail)
        val groups = detail.groups.map { SyncMappers.groupFromDto(it) }
        val items = detail.groups.flatMap { g -> g.lineItems.map { SyncMappers.lineItemFromDto(it) } }
        db.withTransaction {
            budgetDao.upsertBudget(budget)
            budgetDao.upsertGroups(groups)
            budgetDao.upsertLineItems(items)
        }
    }

    private fun parseHttpError(e: HttpException): String {
        val raw = try {
            e.response()?.errorBody()?.string()
        } catch (_: Exception) {
            null
        }
        return ApiErrorParser.parseErrorBody(raw, "Request failed (HTTP ${e.code()})")
    }
}
