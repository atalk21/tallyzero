package com.tallyzero.app.feature.transactions

import androidx.room.withTransaction
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.MerchantRuleEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.network.ApiErrorParser
import com.tallyzero.app.core.network.MerchantRuleApi
import com.tallyzero.app.core.network.MerchantRuleCreateRequestDto
import com.tallyzero.app.core.network.MerchantRuleDto
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.SplitInputDto
import com.tallyzero.app.core.network.TransactionApi
import com.tallyzero.app.core.network.TransactionCreateRequestDto
import com.tallyzero.app.core.network.TransactionUpdateRequestDto
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncMappers
import com.tallyzero.app.feature.budget.RepoResult
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import java.util.UUID

enum class TransactionScope {
    SELECTED_MONTH,
    ALL_MONTHS,
}

enum class TransactionKindFilter {
    ALL,
    EXPENSE,
    INCOME,
    REFUND,
}

data class BudgetLineItemOption(
    val id: String,
    val name: String,
    val groupName: String,
    val groupKind: String,
    val isArchived: Boolean = false,
)

data class TransactionLedgerRow(
    val transactionWithSplits: TransactionWithSplits,
    val splitLineItemNames: List<String>,
    val splitLineItemIds: Set<String>,
    val categorySummary: String,
    val budgetMonth: YearMonthKey?,
    val isUncategorized: Boolean,
) {
    val transaction: TransactionEntity get() = transactionWithSplits.transaction
    val splits: List<TransactionSplitEntity> get() = transactionWithSplits.splits
}

sealed interface TransactionsFeedState {
    data class NoBudgetForMonth(
        val month: YearMonthKey,
    ) : TransactionsFeedState

    data class Loaded(
        val rows: List<TransactionLedgerRow>,
        val targetBudgetIdForAdd: String?,
        val activeMonth: YearMonthKey,
    ) : TransactionsFeedState
}

class TransactionsRepository(
    private val db: TallyZeroDatabase,
    private val transactionApi: TransactionApi,
    private val syncEngine: SyncEngine,
    private val json: Json = NetworkFactory.createJson(),
    private val merchantRuleApi: MerchantRuleApi? = null,
) {
    private val budgetDao = db.budgetDao()
    private val transactionDao = db.transactionDao()
    private val merchantRuleDao = db.merchantRuleDao()

    fun observeLiveBudgets(): Flow<List<BudgetEntity>> = budgetDao.observeLiveBudgets()

    fun observeMerchantRules(): Flow<List<MerchantRuleEntity>> =
        merchantRuleDao.observeAll()

    suspend fun refreshMerchantRules(): RepoResult<List<MerchantRuleEntity>> {
        val api = merchantRuleApi ?: return RepoResult.Success(merchantRuleDao.getAll())
        return try {
            val dtos = api.listMerchantRules()
            val entities = dtos.map { SyncMappers.merchantRuleFromDto(it) }
            merchantRuleDao.replaceAll(entities)
            RepoResult.Success(entities)
        } catch (_: IOException) {
            RepoResult.Success(merchantRuleDao.getAll(), queuedOffline = true)
        } catch (e: HttpException) {
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            RepoResult.Error(e.message ?: "Failed to load merchant rules")
        }
    }

    suspend fun upsertMerchantRule(
        merchantPattern: String,
        matchType: String = "contains",
        categoryGroupName: String,
        lineItemName: String,
        applyToExistingUncategorized: Boolean = false,
    ): RepoResult<MerchantRuleDto> {
        val cleanPattern = merchantPattern.trim()
        if (cleanPattern.isEmpty()) return RepoResult.Error("Merchant pattern is required")
        val api = merchantRuleApi
            ?: return RepoResult.Error("Merchant rules API unavailable")

        val request = MerchantRuleCreateRequestDto(
            merchantPattern = cleanPattern,
            matchType = matchType,
            categoryGroupName = categoryGroupName.trim(),
            lineItemName = lineItemName.trim(),
            applyToExistingUncategorized = applyToExistingUncategorized,
        )
        return try {
            val dto = api.upsertMerchantRule(request)
            merchantRuleDao.upsert(SyncMappers.merchantRuleFromDto(dto))
            RepoResult.Success(dto)
        } catch (_: IOException) {
            RepoResult.Error("Offline — connect to server to save merchant rules")
        } catch (e: HttpException) {
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            RepoResult.Error(e.message ?: "Failed to save merchant rule")
        }
    }

    suspend fun deleteMerchantRule(ruleId: String): RepoResult<Unit> {
        val api = merchantRuleApi
            ?: return RepoResult.Error("Merchant rules API unavailable")
        return try {
            val resp = api.deleteMerchantRule(ruleId)
            if (!resp.isSuccessful && resp.code() != 404) {
                return RepoResult.Error("Could not delete merchant rule (HTTP ${resp.code()})")
            }
            merchantRuleDao.deleteById(ruleId)
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            RepoResult.Error("Offline — connect to server to delete merchant rules")
        } catch (e: Exception) {
            RepoResult.Error(e.message ?: "Failed to delete merchant rule")
        }
    }

    fun observeFeed(
        scope: TransactionScope,
        activeMonth: YearMonthKey,
    ): Flow<TransactionsFeedState> {
        return combine(
            budgetDao.observeLiveBudgets(),
            budgetDao.observeAllLiveLineItems(),
            transactionDao.observeAllLiveTransactions(),
        ) { budgets, lineItems, allTransactions ->
            val budgetsById = budgets.associateBy { it.id }
            val lineItemNamesById = lineItems.associate { it.id to it.name }
            val selectedBudget = budgets.firstOrNull {
                it.year == activeMonth.year && it.month == activeMonth.month
            }

            if (scope == TransactionScope.SELECTED_MONTH && selectedBudget == null) {
                return@combine TransactionsFeedState.NoBudgetForMonth(activeMonth)
            }

            val filtered = when (scope) {
                TransactionScope.SELECTED_MONTH -> {
                    val targetId = selectedBudget!!.id
                    allTransactions.filter { it.transaction.budgetId == targetId }
                }
                TransactionScope.ALL_MONTHS -> allTransactions
            }

            val rows = filtered.map { txWithSplits ->
                val names = txWithSplits.splits.mapNotNull { split ->
                    lineItemNamesById[split.lineItemId] ?: split.lineItemNameSnapshot
                }
                val isUncat = SplitValidator.isUncategorizedTransaction(
                    tx = txWithSplits.transaction,
                    splits = txWithSplits.splits,
                    lineItemNamesById = lineItemNamesById,
                )
                val summary = when {
                    txWithSplits.splits.size > 1 -> "Split (${txWithSplits.splits.size} items)"
                    names.size == 1 -> names.first()
                    txWithSplits.splits.isEmpty() -> "Uncategorized"
                    else -> "Line item"
                }
                val budget = budgetsById[txWithSplits.transaction.budgetId]
                TransactionLedgerRow(
                    transactionWithSplits = txWithSplits,
                    splitLineItemNames = names,
                    splitLineItemIds = txWithSplits.splits.map { it.lineItemId }.toSet(),
                    categorySummary = summary,
                    budgetMonth = budget?.let { YearMonthKey(it.year, it.month) },
                    isUncategorized = isUncat,
                )
            }

            val targetBudgetIdForAdd = selectedBudget?.id ?: budgets.firstOrNull()?.id
            TransactionsFeedState.Loaded(
                rows = rows,
                targetBudgetIdForAdd = targetBudgetIdForAdd,
                activeMonth = activeMonth,
            )
        }
    }

    suspend fun getLineItemOptionsForBudget(budgetId: String): List<BudgetLineItemOption> {
        val groups = budgetDao.getGroupsForBudget(budgetId)
        val items = budgetDao.getLineItemsForBudget(budgetId)
        val groupsById = groups.associateBy { it.id }
        val groupOrder = groups.mapIndexed { index, g -> g.id to index }.toMap()

        return items
            .filter { it.archivedAt == null }
            .sortedWith(
                compareBy<com.tallyzero.app.core.db.LineItemEntity>(
                    { groupOrder[it.groupId] ?: Int.MAX_VALUE },
                    { it.sortOrder },
                    { it.name.lowercase() },
                )
            )
            .map { item ->
                val group = groupsById[item.groupId]
                BudgetLineItemOption(
                    id = item.id,
                    name = item.name,
                    groupName = group?.name ?: "Other",
                    groupKind = group?.kind ?: "expense",
                    isArchived = false,
                )
            }
    }

    private suspend fun groupKindByLineItemId(budgetId: String): Map<String, String> {
        val groups = budgetDao.getGroupsForBudget(budgetId).associateBy { it.id }
        return budgetDao.getLineItemsForBudget(budgetId).associate { it.id to (groups[it.groupId]?.kind ?: "expense") }
    }

    suspend fun createTransaction(
        budgetId: String,
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        totalCents: Long,
        isTransfer: Boolean,
        isPending: Boolean,
        splits: List<SplitDraft>,
    ): RepoResult<TransactionEntity> {
        when (val validation = SplitValidator.validate(totalCents, splits)) {
            is SplitValidationResult.Invalid -> return RepoResult.Error(validation.reason)
            SplitValidationResult.Valid -> Unit
        }
        SplitValidator.validateKind(kind, isTransfer, splits, groupKindByLineItemId(budgetId))?.let {
            return RepoResult.Error(it)
        }

        val txId = UUID.randomUUID().toString()
        val now = Instant.now().toString()
        val cleanMerchant = merchant?.trim()?.ifBlank { null }
        val cleanMemo = memo?.trim()?.ifBlank { null }

        val groupsById = budgetDao.getGroupsForBudget(budgetId).associateBy { it.id }
        val itemsById = budgetDao.getLineItemsForBudget(budgetId).associateBy { it.id }

        val optimisticTx = TransactionEntity(
            id = txId,
            budgetId = budgetId,
            kind = kind,
            occurredOn = occurredOn.trim(),
            merchant = cleanMerchant,
            memo = cleanMemo,
            totalCents = totalCents,
            isTransfer = isTransfer,
            isPending = isPending,
            importHash = null,
            version = 1,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        val optimisticSplits = splits.map { split ->
            val item = itemsById[split.lineItemId]
            val grp = item?.let { groupsById[it.groupId] }
            TransactionSplitEntity(
                id = UUID.randomUUID().toString(),
                transactionId = txId,
                lineItemId = split.lineItemId,
                amountCents = split.amountCents,
                memo = split.memo?.trim()?.ifBlank { null },
                lineItemNameSnapshot = item?.name,
                categoryGroupNameSnapshot = grp?.name,
            )
        }
        transactionDao.upsertTransactionWithSplits(optimisticTx, optimisticSplits)

        val request = TransactionCreateRequestDto(
            budgetId = budgetId,
            kind = kind,
            occurredOn = occurredOn.trim(),
            merchant = cleanMerchant,
            memo = cleanMemo,
            totalCents = totalCents,
            isTransfer = isTransfer,
            isPending = isPending,
            splits = splits.map {
                SplitInputDto(
                    lineItemId = it.lineItemId,
                    amountCents = it.amountCents,
                    memo = it.memo?.trim()?.ifBlank { null },
                )
            },
            id = txId,
        )

        return try {
            val dto = transactionApi.createTransaction(request)
            val (entity, persistedSplits) = SyncMappers.transactionFromDto(dto)
            db.withTransaction {
                if (entity.id != txId) {
                    transactionDao.markTransactionDeleted(txId, now)
                }
                transactionDao.upsertTransactionWithSplits(entity, persistedSplits)
            }
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "transactions",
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

    suspend fun updateTransaction(
        existing: TransactionWithSplits,
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        totalCents: Long,
        isTransfer: Boolean,
        isPending: Boolean,
        splits: List<SplitDraft>,
        targetBudgetId: String = existing.transaction.budgetId,
    ): RepoResult<TransactionEntity> {
        when (val validation = SplitValidator.validate(totalCents, splits)) {
            is SplitValidationResult.Invalid -> return RepoResult.Error(validation.reason)
            SplitValidationResult.Valid -> Unit
        }
        SplitValidator.validateKind(kind, isTransfer, splits, groupKindByLineItemId(targetBudgetId))?.let {
            return RepoResult.Error(it)
        }

        val now = Instant.now().toString()
        val prevTx = existing.transaction
        val prevSplits = existing.splits
        val movingBudget = targetBudgetId != prevTx.budgetId
        val cleanMerchant = merchant?.trim()?.ifBlank { null }
        val cleanMemo = memo?.trim()?.ifBlank { null }

        val groupsById = budgetDao.getGroupsForBudget(targetBudgetId).associateBy { it.id }
        val itemsById = budgetDao.getLineItemsForBudget(targetBudgetId).associateBy { it.id }

        val optimisticTx = prevTx.copy(
            budgetId = targetBudgetId,
            kind = kind,
            occurredOn = occurredOn.trim(),
            merchant = cleanMerchant,
            memo = cleanMemo,
            totalCents = totalCents,
            isTransfer = isTransfer,
            isPending = isPending,
            updatedAt = now,
        )
        val optimisticSplits = splits.map { split ->
            val item = itemsById[split.lineItemId]
            val grp = item?.let { groupsById[it.groupId] }
            TransactionSplitEntity(
                id = UUID.randomUUID().toString(),
                transactionId = prevTx.id,
                lineItemId = split.lineItemId,
                amountCents = split.amountCents,
                memo = split.memo?.trim()?.ifBlank { null },
                lineItemNameSnapshot = item?.name,
                categoryGroupNameSnapshot = grp?.name,
            )
        }
        transactionDao.upsertTransactionWithSplits(optimisticTx, optimisticSplits)

        val request = TransactionUpdateRequestDto(
            version = prevTx.version,
            budgetId = if (movingBudget) targetBudgetId else null,
            kind = kind,
            occurredOn = occurredOn.trim(),
            merchant = cleanMerchant,
            memo = cleanMemo,
            totalCents = totalCents,
            isTransfer = isTransfer,
            isPending = isPending,
            splits = splits.map {
                SplitInputDto(
                    lineItemId = it.lineItemId,
                    amountCents = it.amountCents,
                    memo = it.memo?.trim()?.ifBlank { null },
                )
            },
        )

        return try {
            val dto = transactionApi.updateTransaction(prevTx.id, request)
            val (entity, persistedSplits) = SyncMappers.transactionFromDto(dto)
            transactionDao.upsertTransactionWithSplits(entity, persistedSplits)
            RepoResult.Success(entity)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "transactions",
                entityId = prevTx.id,
                operation = "UPDATE",
                endpoint = "api/v1/transactions/${prevTx.id}",
                httpMethod = "PATCH",
                payloadJson = json.encodeToString(request),
                baseVersion = prevTx.version,
                baseUpdatedAt = prevTx.updatedAt,
            )
            RepoResult.Success(optimisticTx, queuedOffline = true)
        } catch (e: HttpException) {
            transactionDao.upsertTransactionWithSplits(prevTx, prevSplits)
            if (e.code() == 409 || e.code() == 412) {
                runCatching { syncEngine.syncNow() }
            }
            RepoResult.Error(parseHttpError(e))
        } catch (e: Exception) {
            transactionDao.upsertTransactionWithSplits(prevTx, prevSplits)
            RepoResult.Error(e.message ?: "Failed to update transaction")
        }
    }

    suspend fun deleteTransaction(existing: TransactionWithSplits): RepoResult<Unit> {
        val now = Instant.now().toString()
        val prevTx = existing.transaction
        val prevSplits = existing.splits
        transactionDao.markTransactionDeleted(prevTx.id, now)

        return try {
            val resp = transactionApi.deleteTransaction(prevTx.id, version = prevTx.version)
            if (!resp.isSuccessful && resp.code() != 404) {
                db.withTransaction {
                    transactionDao.upsertTransactionWithSplits(prevTx, prevSplits)
                }
                return RepoResult.Error("Could not delete transaction (HTTP ${resp.code()})")
            }
            RepoResult.Success(Unit)
        } catch (_: IOException) {
            syncEngine.enqueueMutation(
                entityType = "transactions",
                entityId = prevTx.id,
                operation = "DELETE",
                endpoint = "api/v1/transactions/${prevTx.id}?version=${prevTx.version}",
                httpMethod = "DELETE",
                baseVersion = prevTx.version,
                baseUpdatedAt = prevTx.updatedAt,
            )
            RepoResult.Success(Unit, queuedOffline = true)
        } catch (e: Exception) {
            db.withTransaction {
                transactionDao.upsertTransactionWithSplits(prevTx, prevSplits)
            }
            RepoResult.Error(e.message ?: "Failed to delete transaction")
        }
    }

    private fun parseHttpError(e: HttpException): String {
        val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
        return ApiErrorParser.parseErrorBody(body, "Server returned HTTP ${e.code()}")
    }

    companion object {
        /**
         * Matches a merchant name against cached rules (exact matches first, then longest contains pattern).
         */
        fun matchMerchantRule(
            merchant: String?,
            rules: List<MerchantRuleEntity>,
            options: List<BudgetLineItemOption>,
        ): BudgetLineItemOption? {
            val normalized = merchant?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            val sortedRules = rules.sortedWith(
                compareBy<MerchantRuleEntity> { if (it.matchType == "exact") 0 else 1 }
                    .thenByDescending { it.merchantPattern.length }
            )
            for (rule in sortedRules) {
                val pattern = rule.merchantPattern.trim().lowercase()
                if (pattern.isEmpty()) continue
                val matched = if (rule.matchType == "exact") {
                    normalized == pattern
                } else {
                    normalized.contains(pattern)
                }
                if (matched) {
                    val exactGroupMatch = options.firstOrNull { opt ->
                        !opt.isArchived &&
                            opt.name.equals(rule.lineItemName, ignoreCase = true) &&
                            opt.groupName.equals(rule.categoryGroupName, ignoreCase = true)
                    }
                    if (exactGroupMatch != null) return exactGroupMatch
                    val nameMatch = options.firstOrNull { opt ->
                        !opt.isArchived && opt.name.equals(rule.lineItemName, ignoreCase = true)
                    }
                    if (nameMatch != null) return nameMatch
                }
            }
            return null
        }
    }
}
