package com.tallyzero.app.feature.transactions

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tallyzero.app.core.config.ActiveMonthStore
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.MerchantRuleEntity
import com.tallyzero.app.core.db.PendingMutationEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncResult
import com.tallyzero.app.feature.budget.RepoResult
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class TransactionsUiState(
    val activeMonth: YearMonthKey = YearMonthKey.current(),
    val scope: TransactionScope = TransactionScope.SELECTED_MONTH,
    val searchQuery: String = "",
    val kindFilter: TransactionKindFilter = TransactionKindFilter.ALL,
    val lineItemFilterId: String? = null,
    val lineItemFilterLabel: String? = null,
    val uncategorizedOnly: Boolean = false,
    val uncategorizedCount: Int = 0,
    val merchantRules: List<MerchantRuleEntity> = emptyList(),
    val allBudgets: List<BudgetEntity> = emptyList(),
    val feedState: TransactionsFeedState = TransactionsFeedState.Loaded(
        rows = emptyList(),
        targetBudgetIdForAdd = null,
        activeMonth = YearMonthKey.current(),
    ),
    val filteredRows: List<TransactionLedgerRow> = emptyList(),
    val conflicts: List<PendingMutationEntity> = emptyList(),
    val failedMutations: List<PendingMutationEntity> = emptyList(),
    val isRefreshing: Boolean = false,
    val isWorking: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

private data class LocalTransactionsState(
    val scope: TransactionScope = TransactionScope.SELECTED_MONTH,
    val searchQuery: String = "",
    val kindFilter: TransactionKindFilter = TransactionKindFilter.ALL,
    val lineItemFilterId: String? = null,
    val lineItemFilterLabel: String? = null,
    val uncategorizedOnly: Boolean = false,
    val isRefreshing: Boolean = false,
    val isWorking: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class TransactionsViewModel(
    private val repository: TransactionsRepository,
    private val activeMonthStore: ActiveMonthStore,
    private val syncEngine: SyncEngine,
) : ViewModel() {

    private val local = MutableStateFlow(LocalTransactionsState())

    init {
        viewModelScope.launch {
            repository.refreshMerchantRules()
        }
    }

    private val feedFlow = combine(
        local,
        activeMonthStore.activeMonthFlow,
    ) { localState, month ->
        localState.scope to month
    }.flatMapLatest { (scope, month) ->
        repository.observeFeed(scope, month)
    }

    private val metaFlow = combine(
        repository.observeMerchantRules(),
        repository.observeLiveBudgets(),
        syncEngine.conflictsFlow,
        syncEngine.failedMutationsFlow,
    ) { rules, budgets, conflicts, failed ->
        Quad(rules, budgets, conflicts, failed)
    }

    val uiState: StateFlow<TransactionsUiState> = combine(
        activeMonthStore.activeMonthFlow,
        feedFlow,
        metaFlow,
        local,
    ) { month, feed, (rules, allBudgets, conflicts, failedMutations), localState ->
        val uncatCount = when (feed) {
            is TransactionsFeedState.NoBudgetForMonth -> 0
            is TransactionsFeedState.Loaded -> feed.rows.count { it.isUncategorized }
        }
        val filtered = when (feed) {
            is TransactionsFeedState.NoBudgetForMonth -> emptyList()
            is TransactionsFeedState.Loaded -> applyFilters(
                rows = feed.rows,
                query = localState.searchQuery,
                kindFilter = localState.kindFilter,
                lineItemFilterId = localState.lineItemFilterId,
                uncategorizedOnly = localState.uncategorizedOnly,
            )
        }
        TransactionsUiState(
            activeMonth = month,
            scope = localState.scope,
            searchQuery = localState.searchQuery,
            kindFilter = localState.kindFilter,
            lineItemFilterId = localState.lineItemFilterId,
            lineItemFilterLabel = localState.lineItemFilterLabel,
            uncategorizedOnly = localState.uncategorizedOnly,
            uncategorizedCount = uncatCount,
            merchantRules = rules,
            allBudgets = allBudgets,
            feedState = feed,
            filteredRows = filtered,
            conflicts = conflicts,
            failedMutations = failedMutations,
            isRefreshing = localState.isRefreshing,
            isWorking = localState.isWorking,
            message = localState.message,
            error = localState.error,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = TransactionsUiState(),
    )

    fun setScope(scope: TransactionScope) {
        local.update { it.copy(scope = scope) }
    }

    fun setSearchQuery(query: String) {
        local.update { it.copy(searchQuery = query) }
    }

    fun setKindFilter(filter: TransactionKindFilter) {
        local.update { it.copy(kindFilter = filter) }
    }

    fun setLineItemFilter(option: BudgetLineItemOption?) {
        local.update {
            it.copy(
                lineItemFilterId = option?.id,
                lineItemFilterLabel = option?.let { o -> "${o.groupName} · ${o.name}" },
            )
        }
    }

    fun toggleUncategorizedOnly() {
        local.update { it.copy(uncategorizedOnly = !it.uncategorizedOnly) }
    }

    fun prevMonth() {
        viewModelScope.launch { activeMonthStore.stepMonth(-1) }
    }

    fun nextMonth() {
        viewModelScope.launch { activeMonthStore.stepMonth(1) }
    }

    fun clearNotices() {
        local.update { it.copy(message = null, error = null) }
    }

    fun refresh() {
        viewModelScope.launch {
            local.update { it.copy(isRefreshing = true, error = null) }
            val res = syncEngine.syncNow()
            repository.refreshMerchantRules()
            when (res) {
                is SyncResult.Success -> local.update { it.copy(isRefreshing = false) }
                is SyncResult.Offline -> local.update { it.copy(isRefreshing = false, message = res.message) }
                is SyncResult.Error -> local.update { it.copy(isRefreshing = false, error = res.message) }
            }
        }
    }

    suspend fun loadLineItemOptions(budgetId: String): List<BudgetLineItemOption> {
        return repository.getLineItemOptionsForBudget(budgetId)
    }

    fun upsertMerchantRule(
        merchantPattern: String,
        matchType: String = "contains",
        categoryGroupName: String,
        lineItemName: String,
        applyToExistingUncategorized: Boolean = false,
    ) {
        viewModelScope.launch {
            local.update { it.copy(isWorking = true, error = null, message = null) }
            when (
                val res = repository.upsertMerchantRule(
                    merchantPattern = merchantPattern,
                    matchType = matchType,
                    categoryGroupName = categoryGroupName,
                    lineItemName = lineItemName,
                    applyToExistingUncategorized = applyToExistingUncategorized,
                )
            ) {
                is RepoResult.Success -> {
                    val applied = res.data.appliedCount
                    val msg = if (applied > 0) {
                        "Rule saved ($applied existing transaction(s) categorized)"
                    } else {
                        "Auto-categorize rule saved"
                    }
                    if (applied > 0) {
                        syncEngine.syncNow()
                    }
                    local.update { it.copy(isWorking = false, message = msg) }
                }
                is RepoResult.Error -> {
                    local.update { it.copy(isWorking = false, error = res.message) }
                }
            }
        }
    }

    fun deleteMerchantRule(ruleId: String) {
        runAction("Auto-categorize rule deleted") {
            repository.deleteMerchantRule(ruleId)
        }
    }

    fun createTransaction(
        budgetId: String,
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        totalCents: Long,
        isTransfer: Boolean,
        isPending: Boolean,
        splits: List<SplitDraft>,
        saveMerchantRule: Boolean = false,
        merchantRuleGroupName: String? = null,
        merchantRuleLineItemName: String? = null,
    ) {
        viewModelScope.launch {
            local.update { it.copy(isWorking = true, error = null, message = null) }
            when (
                val res = repository.createTransaction(
                    budgetId = budgetId,
                    kind = kind,
                    occurredOn = occurredOn,
                    merchant = merchant,
                    memo = memo,
                    totalCents = totalCents,
                    isTransfer = isTransfer,
                    isPending = isPending,
                    splits = splits,
                )
            ) {
                is RepoResult.Success -> {
                    var msg = if (res.queuedOffline) "Transaction added (saved offline)" else "Transaction added"
                    if (saveMerchantRule && !merchant.isNullOrBlank() &&
                        !merchantRuleGroupName.isNullOrBlank() && !merchantRuleLineItemName.isNullOrBlank()
                    ) {
                        val ruleRes = repository.upsertMerchantRule(
                            merchantPattern = merchant.trim(),
                            matchType = "contains",
                            categoryGroupName = merchantRuleGroupName,
                            lineItemName = merchantRuleLineItemName,
                        )
                        if (ruleRes is RepoResult.Success) {
                            msg += " + rule saved"
                        }
                    }
                    local.update { it.copy(isWorking = false, message = msg) }
                }
                is RepoResult.Error -> {
                    local.update { it.copy(isWorking = false, error = res.message) }
                }
            }
        }
    }

    fun updateTransaction(
        existing: TransactionWithSplits,
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        totalCents: Long,
        isTransfer: Boolean,
        isPending: Boolean,
        splits: List<SplitDraft>,
        saveMerchantRule: Boolean = false,
        merchantRuleGroupName: String? = null,
        merchantRuleLineItemName: String? = null,
        targetBudgetId: String = existing.transaction.budgetId,
    ) {
        viewModelScope.launch {
            local.update { it.copy(isWorking = true, error = null, message = null) }
            when (
                val res = repository.updateTransaction(
                    existing = existing,
                    kind = kind,
                    occurredOn = occurredOn,
                    merchant = merchant,
                    memo = memo,
                    totalCents = totalCents,
                    isTransfer = isTransfer,
                    isPending = isPending,
                    splits = splits,
                    targetBudgetId = targetBudgetId,
                )
            ) {
                is RepoResult.Success -> {
                    var msg = if (res.queuedOffline) "Transaction updated (saved offline)" else "Transaction updated"
                    if (saveMerchantRule && !merchant.isNullOrBlank() &&
                        !merchantRuleGroupName.isNullOrBlank() && !merchantRuleLineItemName.isNullOrBlank()
                    ) {
                        val ruleRes = repository.upsertMerchantRule(
                            merchantPattern = merchant.trim(),
                            matchType = "contains",
                            categoryGroupName = merchantRuleGroupName,
                            lineItemName = merchantRuleLineItemName,
                        )
                        if (ruleRes is RepoResult.Success) {
                            msg += " + rule saved"
                        }
                    }
                    local.update { it.copy(isWorking = false, message = msg) }
                }
                is RepoResult.Error -> {
                    local.update { it.copy(isWorking = false, error = res.message) }
                }
            }
        }
    }

    fun deleteTransaction(existing: TransactionWithSplits) {
        runAction("Transaction deleted") {
            repository.deleteTransaction(existing)
        }
    }

    fun retryFailedMutation(mutationId: String) {
        viewModelScope.launch {
            syncEngine.retryFailedMutation(mutationId)
        }
    }

    fun discardFailedMutation(mutationId: String) {
        viewModelScope.launch {
            syncEngine.discardFailedMutation(mutationId)
        }
    }

    fun keepServerConflict(mutationId: String) {
        viewModelScope.launch {
            local.update { it.copy(isWorking = true, error = null) }
            syncEngine.resolveConflictKeepServer(mutationId)
            local.update { it.copy(isWorking = false, message = "Kept server version") }
        }
    }

    fun retryMineConflict(mutationId: String) {
        viewModelScope.launch {
            local.update { it.copy(isWorking = true, error = null) }
            when (val res = syncEngine.resolveConflictRetryLocal(mutationId)) {
                is SyncResult.Success -> local.update {
                    it.copy(isWorking = false, message = "Retried your change")
                }
                is SyncResult.Offline -> local.update {
                    it.copy(isWorking = false, message = res.message)
                }
                is SyncResult.Error -> local.update {
                    it.copy(isWorking = false, error = res.message)
                }
            }
        }
    }

    private fun <T> runAction(
        successMessage: String,
        block: suspend () -> RepoResult<T>,
    ) {
        viewModelScope.launch {
            local.update { it.copy(isWorking = true, error = null, message = null) }
            when (val res = block()) {
                is RepoResult.Success -> {
                    val msg = if (res.queuedOffline) {
                        "$successMessage (saved offline)"
                    } else {
                        successMessage
                    }
                    local.update { it.copy(isWorking = false, message = msg) }
                }
                is RepoResult.Error -> {
                    local.update { it.copy(isWorking = false, error = res.message) }
                }
            }
        }
    }

    private fun applyFilters(
        rows: List<TransactionLedgerRow>,
        query: String,
        kindFilter: TransactionKindFilter,
        lineItemFilterId: String?,
        uncategorizedOnly: Boolean,
    ): List<TransactionLedgerRow> {
        val needle = query.trim().lowercase()
        return rows.filter { row ->
            if (uncategorizedOnly && !row.isUncategorized) return@filter false
            if (lineItemFilterId != null && lineItemFilterId !in row.splitLineItemIds) return@filter false

            val matchesKind = when (kindFilter) {
                TransactionKindFilter.ALL -> true
                TransactionKindFilter.EXPENSE -> row.transaction.kind == "expense"
                TransactionKindFilter.INCOME -> row.transaction.kind == "income"
                TransactionKindFilter.REFUND -> row.transaction.kind == "refund"
            }
            if (!matchesKind) return@filter false
            if (needle.isEmpty()) return@filter true

            val merchantMatch = row.transaction.merchant?.lowercase()?.contains(needle) == true
            val memoMatch = row.transaction.memo?.lowercase()?.contains(needle) == true
            val itemMatch = row.splitLineItemNames.any { it.lowercase().contains(needle) }
            merchantMatch || memoMatch || itemMatch
        }
    }

    class Factory(
        private val repository: TransactionsRepository,
        private val activeMonthStore: ActiveMonthStore,
        private val syncEngine: SyncEngine,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return TransactionsViewModel(repository, activeMonthStore, syncEngine) as T
        }
    }
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
