package com.tallyzero.app.feature.recurring

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tallyzero.app.core.config.ActiveMonthStore
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.PendingMutationEntity
import com.tallyzero.app.core.db.RecurringBillEntity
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

enum class RecurringSection {
    BILLS,
    SINKING_FUNDS,
}

data class RecurringUiState(
    val activeMonth: YearMonthKey = YearMonthKey.current(),
    val activeBudget: BudgetEntity? = null,
    val selectedSection: RecurringSection = RecurringSection.BILLS,
    val bills: List<RecurringBillEntity> = emptyList(),
    val sinkingFunds: List<SinkingFundRow> = emptyList(),
    val conflicts: List<PendingMutationEntity> = emptyList(),
    val failedMutations: List<PendingMutationEntity> = emptyList(),
    val isRefreshing: Boolean = false,
    val isWorking: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val budgetItemOptions: List<BudgetItemOption> = emptyList(),
)

private data class LocalRecurringState(
    val selectedSection: RecurringSection = RecurringSection.BILLS,
    val isRefreshing: Boolean = false,
    val isWorking: Boolean = false,
    val message: String? = null,
    val error: String? = null,
)

@OptIn(ExperimentalCoroutinesApi::class)
class RecurringViewModel(
    private val repository: RecurringRepository,
    private val activeMonthStore: ActiveMonthStore,
    private val syncEngine: SyncEngine,
) : ViewModel() {

    private val local = MutableStateFlow(LocalRecurringState())

    private val sinkingFundsFlow = activeMonthStore.activeMonthFlow.flatMapLatest { month ->
        repository.observeSinkingFundsForMonth(month.year, month.month)
    }

    private val syncIssuesFlow = combine(
        syncEngine.conflictsFlow,
        syncEngine.failedMutationsFlow,
    ) { conflicts, failed -> conflicts to failed }

    val uiState: StateFlow<RecurringUiState> = combine(
        activeMonthStore.activeMonthFlow,
        repository.observeRecurringBills(),
        sinkingFundsFlow,
        syncIssuesFlow,
        combine(local, repository.observeBudgetItemOptions()) { l, o -> l to o },
    ) { month, bills, fundsState, (conflicts, failedMutations), (localState, options) ->
        RecurringUiState(
            activeMonth = month,
            activeBudget = fundsState.budget,
            selectedSection = localState.selectedSection,
            bills = bills,
            sinkingFunds = fundsState.funds,
            conflicts = conflicts,
            failedMutations = failedMutations,
            isRefreshing = localState.isRefreshing,
            isWorking = localState.isWorking,
            message = localState.message,
            error = localState.error,
            budgetItemOptions = options,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = RecurringUiState(),
    )

    fun setSection(section: RecurringSection) {
        local.update { it.copy(selectedSection = section) }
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
            when (val res = syncEngine.syncNow()) {
                is SyncResult.Success -> local.update { it.copy(isRefreshing = false) }
                is SyncResult.Offline -> local.update { it.copy(isRefreshing = false, message = res.message) }
                is SyncResult.Error -> local.update { it.copy(isRefreshing = false, error = res.message) }
            }
        }
    }

    fun createBill(
        name: String,
        categoryGroupName: String?,
        amountCents: Long,
        dueDay: Int,
        isActive: Boolean,
        cadence: String = RecurringCalculations.CADENCE_MONTHLY,
        dueMonth: Int? = null,
        lastPaidAmountCents: Long? = null,
        lineItemName: String? = null,
    ) {
        runAction("Recurring bill added") {
            repository.createBill(
                name = name,
                categoryGroupName = categoryGroupName,
                amountCents = amountCents,
                dueDay = dueDay,
                isActive = isActive,
                cadence = cadence,
                dueMonth = dueMonth,
                lastPaidAmountCents = lastPaidAmountCents,
                lineItemName = lineItemName,
            )
        }
    }

    fun updateBill(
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
    ) {
        runAction("Recurring bill updated") {
            repository.updateBill(
                existing = existing,
                name = name,
                categoryGroupName = categoryGroupName,
                amountCents = amountCents,
                dueDay = dueDay,
                isActive = isActive,
                cadence = cadence,
                dueMonth = dueMonth,
                lastPaidAmountCents = lastPaidAmountCents,
                lineItemName = lineItemName,
            )
        }
    }

    fun deleteBill(existing: RecurringBillEntity) {
        runAction("Recurring bill deleted") {
            repository.deleteBill(existing)
        }
    }

    fun applyDueBillsToActiveMonth() {
        val budget = uiState.value.activeBudget ?: return
        viewModelScope.launch {
            local.update { it.copy(isWorking = true, error = null, message = null) }
            when (val res = repository.applyRecurringToBudget(budget.id)) {
                is RepoResult.Success -> {
                    val data = res.data
                    val msg = "Applied to ${uiState.value.activeMonth.displayLabel()}: " +
                        "${data.addedCount} added, ${data.skippedCount} already present"
                    local.update { it.copy(isWorking = false, message = msg) }
                }
                is RepoResult.Error -> {
                    local.update { it.copy(isWorking = false, error = res.message) }
                }
            }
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
                    val msg = if (res.queuedOffline) "$successMessage (saved offline)" else successMessage
                    local.update { it.copy(isWorking = false, message = msg) }
                }
                is RepoResult.Error -> {
                    local.update { it.copy(isWorking = false, error = res.message) }
                }
            }
        }
    }

    class Factory(
        private val repository: RecurringRepository,
        private val activeMonthStore: ActiveMonthStore,
        private val syncEngine: SyncEngine,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return RecurringViewModel(repository, activeMonthStore, syncEngine) as T
        }
    }
}
