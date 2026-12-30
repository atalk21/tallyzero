package com.tallyzero.app.feature.reports

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.tallyzero.app.core.config.ActiveMonthStore
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.sync.SyncEngine
import com.tallyzero.app.core.sync.SyncStatus
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class ExportAction {
    COPY_AI,
    SHARE_AI,
    SHARE_BUDGET_CSV,
    SHARE_TRANSACTIONS_CSV,
}

enum class TransactionsExportScope(val apiScope: String, val label: String) {
    SELECTED_MONTH("month", "Selected Month"),
    ALL_MONTHS("all", "All Months"),
}

sealed interface ReportsEffect {
    data class CopyToClipboard(val label: String, val text: String, val toastMessage: String) : ReportsEffect
    data class ShareFile(val exported: ExportedFile, val chooserTitle: String) : ReportsEffect
    data class ShowMessage(val message: String, val isError: Boolean = false) : ReportsEffect
}

data class ReportsUiState(
    val activeMonth: YearMonthKey = YearMonthKey.current(),
    val hasBudgetForMonth: Boolean = false,
    val spendingSummary: SpendingByCategorySummary = SpendingByCategorySummary(0L, 0L, 0L, emptyList()),
    val spendingMode: SpendingReportMode = SpendingReportMode.ACTUAL,
    val monthlyTrend: List<MonthlyTrendPoint> = emptyList(),
    val txExportScope: TransactionsExportScope = TransactionsExportScope.SELECTED_MONTH,
    val busyExport: ExportAction? = null,
    val isRefreshing: Boolean = false,
    val syncStatus: SyncStatus = SyncStatus(),
)

private data class LocalReportsUiExtras(
    val txExportScope: TransactionsExportScope = TransactionsExportScope.SELECTED_MONTH,
    val busyExport: ExportAction? = null,
    val isRefreshing: Boolean = false,
    val spendingMode: SpendingReportMode = SpendingReportMode.ACTUAL,
)

@OptIn(ExperimentalCoroutinesApi::class)
class ReportsViewModel(
    private val db: TallyZeroDatabase,
    private val activeMonthStore: ActiveMonthStore,
    private val exportsRepository: ExportsRepository,
    private val syncEngine: SyncEngine,
) : ViewModel() {

    private val localExtras = MutableStateFlow(LocalReportsUiExtras())
    private val _effects = MutableSharedFlow<ReportsEffect>(extraBufferCapacity = 8)
    val effects: SharedFlow<ReportsEffect> = _effects.asSharedFlow()

    private val activeBudgetSummaryFlow = activeMonthStore.activeMonthFlow.flatMapLatest { monthKey ->
        db.budgetDao().observeLiveBudgetForMonth(monthKey.year, monthKey.month).flatMapLatest { budget ->
            if (budget == null) {
                flowOf(Triple(monthKey, false, SpendingByCategorySummary(0L, 0L, 0L, emptyList())))
            } else {
                combine(
                    db.budgetDao().observeGroupsForBudget(budget.id),
                    db.budgetDao().observeLineItemsForBudget(budget.id),
                    db.transactionDao().observeTransactionsForBudget(budget.id),
                ) { groups, items, txs ->
                    val summary = ReportsCalculations.computeSpendingByCategory(groups, items, txs)
                    Triple(monthKey, true, summary)
                }
            }
        }
    }

    private val trendFlow = combine(
        db.budgetDao().observeLiveBudgets(),
        db.transactionDao().observeAllLiveTransactions(),
        activeMonthStore.activeMonthFlow,
    ) { budgets, allTxs, anchor ->
        ReportsCalculations.computeMonthlyTrend(
            budgets = budgets,
            allTransactions = allTxs,
            anchorMonth = anchor,
            maxMonths = 6,
        )
    }

    val uiState: StateFlow<ReportsUiState> = combine(
        activeBudgetSummaryFlow,
        trendFlow,
        localExtras,
        syncEngine.statusFlow,
    ) { (monthKey, hasBudget, spendingSummary), trend, extras, syncStatus ->
        ReportsUiState(
            activeMonth = monthKey,
            hasBudgetForMonth = hasBudget,
            spendingSummary = spendingSummary,
            monthlyTrend = trend,
            txExportScope = extras.txExportScope,
            spendingMode = extras.spendingMode,
            busyExport = extras.busyExport,
            isRefreshing = extras.isRefreshing,
            syncStatus = syncStatus,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = ReportsUiState(),
    )

    fun stepMonth(delta: Int) {
        viewModelScope.launch {
            activeMonthStore.stepMonth(delta)
        }
    }

    fun setSpendingMode(mode: SpendingReportMode) {
        localExtras.update { it.copy(spendingMode = mode) }
    }

    fun setTransactionsExportScope(scope: TransactionsExportScope) {
        localExtras.update { it.copy(txExportScope = scope) }
    }

    fun refresh() {
        if (localExtras.value.isRefreshing) return
        viewModelScope.launch {
            localExtras.update { it.copy(isRefreshing = true) }
            try {
                syncEngine.syncNow()
            } finally {
                localExtras.update { it.copy(isRefreshing = false) }
            }
        }
    }

    fun copyAiContext() {
        val month = uiState.value.activeMonth
        runExport(ExportAction.COPY_AI) {
            when (val res = exportsRepository.downloadAiContextMarkdown("month", month.year, month.month)) {
                is ExportResult.Success -> {
                    _effects.emit(
                        ReportsEffect.CopyToClipboard(
                            label = "TallyZero AI Context (${month.displayLabel()})",
                            text = res.exported.content,
                            toastMessage = "Copied ${month.shortLabel()} AI budget context to clipboard",
                        )
                    )
                }
                is ExportResult.Error -> {
                    _effects.emit(ReportsEffect.ShowMessage(res.message, isError = true))
                }
            }
        }
    }

    fun shareAiContext() {
        val month = uiState.value.activeMonth
        runExport(ExportAction.SHARE_AI) {
            when (val res = exportsRepository.downloadAiContextMarkdown("month", month.year, month.month)) {
                is ExportResult.Success -> {
                    _effects.emit(
                        ReportsEffect.ShareFile(
                            exported = res.exported,
                            chooserTitle = "Share AI Budget Context (.md)",
                        )
                    )
                }
                is ExportResult.Error -> {
                    _effects.emit(ReportsEffect.ShowMessage(res.message, isError = true))
                }
            }
        }
    }

    fun shareBudgetCsv() {
        val month = uiState.value.activeMonth
        runExport(ExportAction.SHARE_BUDGET_CSV) {
            when (val res = exportsRepository.downloadBudgetCsv(month.year, month.month)) {
                is ExportResult.Success -> {
                    _effects.emit(
                        ReportsEffect.ShareFile(
                            exported = res.exported,
                            chooserTitle = "Share Budget CSV",
                        )
                    )
                }
                is ExportResult.Error -> {
                    _effects.emit(ReportsEffect.ShowMessage(res.message, isError = true))
                }
            }
        }
    }

    fun shareTransactionsCsv() {
        val state = uiState.value
        val month = state.activeMonth
        val scope = state.txExportScope
        runExport(ExportAction.SHARE_TRANSACTIONS_CSV) {
            val res = if (scope == TransactionsExportScope.SELECTED_MONTH) {
                exportsRepository.downloadTransactionsCsv("month", month.year, month.month)
            } else {
                exportsRepository.downloadTransactionsCsv("all", null, null)
            }
            when (res) {
                is ExportResult.Success -> {
                    _effects.emit(
                        ReportsEffect.ShareFile(
                            exported = res.exported,
                            chooserTitle = "Share Transactions CSV",
                        )
                    )
                }
                is ExportResult.Error -> {
                    _effects.emit(ReportsEffect.ShowMessage(res.message, isError = true))
                }
            }
        }
    }

    private fun runExport(action: ExportAction, block: suspend () -> Unit) {
        if (localExtras.value.busyExport != null) return
        viewModelScope.launch {
            localExtras.update { it.copy(busyExport = action) }
            try {
                block()
            } finally {
                localExtras.update { it.copy(busyExport = null) }
            }
        }
    }

    class Factory(
        private val db: TallyZeroDatabase,
        private val activeMonthStore: ActiveMonthStore,
        private val exportsRepository: ExportsRepository,
        private val syncEngine: SyncEngine,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return ReportsViewModel(db, activeMonthStore, exportsRepository, syncEngine) as T
        }
    }
}
