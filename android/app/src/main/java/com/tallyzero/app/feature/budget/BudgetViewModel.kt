package com.tallyzero.app.feature.budget

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tallyzero.app.core.config.ActiveMonthStore
import com.tallyzero.app.core.config.BudgetMetricMode
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.PendingMutationEntity
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

data class BudgetUiState(
    val activeMonth: YearMonthKey = YearMonthKey.current(),
    val metricMode: BudgetMetricMode = BudgetMetricMode.REMAINING,
    val collapsedGroups: Set<String> = emptySet(),
    val budget: ComputedBudget? = null,
    val allBudgets: List<BudgetEntity> = emptyList(),
    val syncStatus: SyncStatus = SyncStatus(),
    val conflicts: List<PendingMutationEntity> = emptyList(),
    val failedMutations: List<PendingMutationEntity> = emptyList(),
    val simpleFinAvailableCents: Long? = null,
    val organizeMode: Boolean = false,
    val isBusy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

class BudgetViewModel(
    private val repository: BudgetRepository,
    private val activeMonthStore: ActiveMonthStore,
    private val syncEngine: SyncEngine,
) : ViewModel() {

    private val _organizeMode = MutableStateFlow(false)
    private val _isBusy = MutableStateFlow(false)
    private val _message = MutableStateFlow<String?>(null)
    private val _error = MutableStateFlow<String?>(null)
    private val _simpleFinAvailableCents = MutableStateFlow<Long?>(null)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val currentBudgetFlow: Flow<ComputedBudget?> = activeMonthStore.activeMonthFlow
        .flatMapLatest { ym -> repository.observeBudgetForMonth(ym.year, ym.month) }

    private val prefsBundleFlow = combine(
        activeMonthStore.activeMonthFlow,
        activeMonthStore.metricModeFlow,
        activeMonthStore.collapsedGroupsFlow,
    ) { month, mode, collapsed -> Triple(month, mode, collapsed) }

    private val localUiBundleFlow = combine(
        _organizeMode,
        _isBusy,
        _message,
        _error,
        _simpleFinAvailableCents,
    ) { organize, busy, msg, err, sfAvail ->
        LocalUiFlags(organize, busy, msg, err, sfAvail)
    }

    private val syncIssuesFlow = combine(
        syncEngine.conflictsFlow,
        syncEngine.failedMutationsFlow,
    ) { conflicts, failed -> conflicts to failed }

    val uiState: StateFlow<BudgetUiState> = combine(
        prefsBundleFlow,
        currentBudgetFlow,
        repository.observeAllBudgets(),
        syncEngine.statusFlow,
        syncIssuesFlow,
    ) { prefs, budget, allBudgets, syncStatus, (conflicts, failedMutations) ->
        BudgetUiState(
            activeMonth = prefs.first,
            metricMode = prefs.second,
            collapsedGroups = prefs.third,
            budget = budget,
            allBudgets = allBudgets,
            syncStatus = syncStatus,
            conflicts = conflicts,
            failedMutations = failedMutations,
        )
    }.combine(localUiBundleFlow) { base, flags ->
        base.copy(
            organizeMode = flags.organizeMode,
            isBusy = flags.isBusy,
            message = flags.message,
            error = flags.error,
            simpleFinAvailableCents = flags.simpleFinAvailableCents,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = BudgetUiState(),
    )

    init {
        refreshSimpleFinAvailable()
    }

    fun observeItemTransactions(budgetId: String, lineItemId: String): Flow<List<ItemTransactionRow>> =
        repository.observeItemTransactions(budgetId, lineItemId)

    fun observeComputedLineItem(budgetId: String, lineItemId: String): Flow<ComputedLineItem?> =
        repository.observeComputedLineItem(budgetId, lineItemId)

    fun clearNotices() {
        _message.value = null
        _error.value = null
    }

    fun stepMonth(delta: Int) {
        viewModelScope.launch {
            _organizeMode.value = false
            activeMonthStore.stepMonth(delta)
        }
    }

    fun setMetricMode(mode: BudgetMetricMode) {
        viewModelScope.launch { activeMonthStore.setMetricMode(mode) }
    }

    fun toggleGroupCollapsed(groupName: String) {
        viewModelScope.launch { activeMonthStore.toggleGroupCollapsed(groupName) }
    }

    fun toggleOrganizeMode() {
        _organizeMode.value = !_organizeMode.value
    }

    fun exitOrganizeMode() {
        _organizeMode.value = false
    }

    fun refresh() {
        viewModelScope.launch {
            syncEngine.syncNow()
            refreshSimpleFinAvailable()
        }
    }

    fun refreshSimpleFinAvailable() {
        viewModelScope.launch {
            _simpleFinAvailableCents.value = repository.fetchSimpleFinAvailableBalance()
        }
    }

    fun createBlankBudget(seedDefaultGroups: Boolean = true) {
        val month = uiState.value.activeMonth
        runRepoAction("Budget created") {
            repository.createBudget(
                year = month.year,
                month = month.month,
                seedDefaultGroups = seedDefaultGroups,
            )
        }
    }

    fun copyFromMonth(
        sourceYear: Int,
        sourceMonth: Int,
        overwrite: Boolean,
        periodStartDate: String? = null,
    ) {
        val month = uiState.value.activeMonth
        runRepoAction(if (overwrite) "Budget overwritten" else "Budget copied") {
            repository.copyBudget(
                targetYear = month.year,
                targetMonth = month.month,
                sourceYear = sourceYear,
                sourceMonth = sourceMonth,
                overwrite = overwrite,
                periodStartDate = periodStartDate,
            )
        }
    }

    fun updateStartingCheckingBalance(budget: BudgetEntity, startingCents: Long) {
        runRepoAction("Starting balance updated") {
            repository.updateStartingCheckingBalance(budget, startingCents)
        }
    }

    fun updatePeriodStartDate(budget: BudgetEntity, periodStartDate: String?) {
        val clean = periodStartDate?.trim()?.ifBlank { null }
        val msg = if (clean != null) "Start date set to $clean" else "Start date reset to the 1st"
        runRepoAction(msg) {
            repository.updatePeriodStartDate(budget, clean)
        }
    }

    fun zeroPlannedAmounts(budgetId: String) {
        runRepoAction("All planned amounts zeroed") {
            repository.zeroBudgetPlanned(budgetId)
        }
    }

    fun deleteBudget(budget: BudgetEntity) {
        _organizeMode.value = false
        runRepoAction("Month deleted") {
            repository.deleteBudget(budget)
        }
    }

    fun createGroup(budgetId: String, name: String, kind: String) {
        runRepoAction("Group added") {
            repository.createGroup(budgetId, name, kind)
        }
    }

    fun renameGroup(group: CategoryGroupEntity, newName: String) {
        runRepoAction("Group updated") {
            repository.updateGroup(group, newName)
        }
    }

    fun deleteGroup(group: CategoryGroupEntity) {
        runRepoAction("Group deleted") {
            repository.deleteGroup(group)
        }
    }

    fun moveGroup(budgetId: String, groups: List<ComputedCategoryGroup>, fromIndex: Int, toIndex: Int) {
        if (fromIndex !in groups.indices || toIndex !in groups.indices || fromIndex == toIndex) return
        val mutable = groups.map { it.entity.id }.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        runRepoAction(null) {
            repository.reorderGroups(budgetId, mutable)
        }
    }

    fun createLineItem(
        budgetId: String,
        groupId: String,
        name: String,
        plannedCents: Long,
        isSinkingFund: Boolean = false,
        sinkingTargetCents: Long? = null,
        dueDay: Int? = null,
        autoRemainder: Boolean = false,
    ) {
        runRepoAction("Item added") {
            repository.createLineItem(
                budgetId = budgetId,
                groupId = groupId,
                name = name,
                plannedCents = plannedCents,
                isSinkingFund = isSinkingFund,
                sinkingTargetCents = sinkingTargetCents,
                dueDay = dueDay,
                autoRemainder = autoRemainder,
            )
        }
    }

    fun updateLineItemPlanned(item: LineItemEntity, plannedCents: Long) {
        runRepoAction(null) {
            repository.updateLineItem(item = item, plannedCents = plannedCents)
        }
    }

    fun updateLineItem(
        item: LineItemEntity,
        name: String,
        plannedCents: Long,
        groupId: String = item.groupId,
        isSinkingFund: Boolean = item.isSinkingFund,
        sinkingTargetCents: Long? = item.sinkingTargetCents,
        dueDay: Int? = item.dueDay,
        autoRemainder: Boolean = item.autoRemainder,
    ) {
        runRepoAction("Item updated") {
            repository.updateLineItem(
                item = item,
                name = name,
                plannedCents = plannedCents,
                groupId = groupId,
                isSinkingFund = isSinkingFund,
                sinkingTargetCents = sinkingTargetCents,
                dueDay = dueDay,
                autoRemainder = autoRemainder,
            )
        }
    }

    fun moveLineItemToGroup(item: LineItemEntity, targetGroupId: String) {
        if (targetGroupId == item.groupId) return
        runRepoAction("Item moved") {
            repository.updateLineItem(item = item, groupId = targetGroupId)
        }
    }

    fun deleteLineItem(item: LineItemEntity) {
        runRepoAction("Item deleted") {
            repository.deleteLineItem(item)
        }
    }

    fun reorderLineItem(groupId: String, items: List<ComputedLineItem>, fromIndex: Int, toIndex: Int) {
        if (fromIndex !in items.indices || toIndex !in items.indices || fromIndex == toIndex) return
        val mutable = items.map { it.entity.id }.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        runRepoAction(null) {
            repository.reorderLineItems(groupId, mutable)
        }
    }

    fun createItemTransaction(
        budgetId: String,
        lineItemId: String,
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        amountCents: Long,
        isTransfer: Boolean = false,
        isPending: Boolean = false,
    ) {
        runRepoAction("Transaction added") {
            repository.createItemTransaction(
                budgetId = budgetId,
                lineItemId = lineItemId,
                kind = kind,
                occurredOn = occurredOn,
                merchant = merchant,
                memo = memo,
                amountCents = amountCents,
                isTransfer = isTransfer,
                isPending = isPending,
            )
        }
    }

    fun resolveConflictKeepServer(mutationId: String) {
        viewModelScope.launch {
            syncEngine.resolveConflictKeepServer(mutationId)
            _message.value = "Kept server version"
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

    fun resolveConflictRetryLocal(mutationId: String) {
        viewModelScope.launch {
            _isBusy.value = true
            syncEngine.resolveConflictRetryLocal(mutationId)
            _isBusy.value = false
            _message.value = "Retried your change"
        }
    }

    private fun <T> runRepoAction(successLabel: String?, block: suspend () -> RepoResult<T>) {
        viewModelScope.launch {
            _isBusy.value = true
            _error.value = null
            when (val res = block()) {
                is RepoResult.Success -> {
                    if (res.queuedOffline) {
                        _message.value = "Saved offline — will sync when connected"
                    } else if (successLabel != null) {
                        _message.value = successLabel
                    }
                }
                is RepoResult.Error -> {
                    _error.value = res.message
                }
            }
            _isBusy.value = false
        }
    }

    private data class LocalUiFlags(
        val organizeMode: Boolean,
        val isBusy: Boolean,
        val message: String?,
        val error: String?,
        val simpleFinAvailableCents: Long?,
    )

    class Factory(
        private val repository: BudgetRepository,
        private val activeMonthStore: ActiveMonthStore,
        private val syncEngine: SyncEngine,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return BudgetViewModel(repository, activeMonthStore, syncEngine) as T
        }
    }
}
