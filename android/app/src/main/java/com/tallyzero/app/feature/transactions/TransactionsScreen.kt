package com.tallyzero.app.feature.transactions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.core.ui.refundTealColor
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.outlined.AutoFixHigh
import androidx.compose.material.icons.outlined.FilterList
import androidx.compose.material3.TextButton
import androidx.compose.ui.graphics.Color
import com.tallyzero.app.core.ui.SearchableLineItemPickerDialog
import com.tallyzero.app.feature.budget.BudgetConflictBanner
import com.tallyzero.app.feature.budget.FailedMutationsBanner
import kotlinx.coroutines.launch

private data class EditorSession(
    val budgetId: String,
    val targetMonth: YearMonthKey,
    val existing: TransactionWithSplits?,
    val lineItems: List<BudgetLineItemOption>,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionsScreen(
    viewModel: TransactionsViewModel,
    onGoToBudget: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var editorSession by remember { mutableStateOf<EditorSession?>(null) }
    var showLineItemFilterPicker by remember { mutableStateOf(false) }
    var filterLineItemOptions by remember { mutableStateOf<List<BudgetLineItemOption>>(emptyList()) }
    var showRulesDialog by remember { mutableStateOf(false) }
    var rulesLineItemOptions by remember { mutableStateOf<List<BudgetLineItemOption>>(emptyList()) }

    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbarHostState.showSnackbar(text)
            viewModel.clearNotices()
        }
    }

    val loadedFeed = state.feedState as? TransactionsFeedState.Loaded

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header: Selected Month | All Months toggle + < Month Year > arrows when Selected Month
            Surface(
                color = MaterialTheme.colorScheme.background,
                tonalElevation = 0.dp,
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        SingleChoiceSegmentedButtonRow(
                            modifier = Modifier.weight(1f),
                        ) {
                            listOf(
                                TransactionScope.SELECTED_MONTH to "This Month",
                                TransactionScope.ALL_MONTHS to "All Months",
                            ).forEachIndexed { idx, (tabScope, label) ->
                                SegmentedButton(
                                    selected = state.scope == tabScope,
                                    onClick = { viewModel.setScope(tabScope) },
                                    shape = SegmentedButtonDefaults.itemShape(index = idx, count = 2),
                                    // Hide the selected checkmark so the labels keep their full
                                    // width on narrower screens / larger font scales; the filled
                                    // highlight already shows which segment is selected.
                                    icon = {},
                                ) {
                                    Text(
                                        text = label,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        style = MaterialTheme.typography.labelMedium,
                                    )
                                }
                            }
                        }

                        if (state.scope == TransactionScope.SELECTED_MONTH) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                IconButton(
                                    onClick = viewModel::prevMonth,
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.ChevronLeft,
                                        contentDescription = "Previous month",
                                    )
                                }
                                Text(
                                    text = state.activeMonth.shortLabel(),
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                                IconButton(
                                    onClick = viewModel::nextMonth,
                                    modifier = Modifier.size(32.dp),
                                ) {
                                    Icon(
                                        Icons.Outlined.ChevronRight,
                                        contentDescription = "Next month",
                                    )
                                }
                            }
                        }
                    }

                    // Search bar
                    OutlinedTextField(
                        value = state.searchQuery,
                        onValueChange = viewModel::setSearchQuery,
                        placeholder = {
                            Text(
                                "Search transactions...",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                        trailingIcon = {
                            if (state.searchQuery.isNotEmpty()) {
                                IconButton(onClick = { viewModel.setSearchQuery("") }) {
                                    Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                                }
                            }
                        },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )

                    // Filter chips (Kind + Uncategorized + Searchable Line Item + Merchant Rules)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(
                            TransactionKindFilter.ALL to "All",
                            TransactionKindFilter.EXPENSE to "Expenses",
                            TransactionKindFilter.INCOME to "Income",
                            TransactionKindFilter.REFUND to "Refunds",
                        ).forEach { (filter, label) ->
                            FilterChip(
                                selected = state.kindFilter == filter,
                                onClick = { viewModel.setKindFilter(filter) },
                                label = { Text(label) },
                            )
                        }
                        FilterChip(
                            selected = state.uncategorizedOnly,
                            onClick = viewModel::toggleUncategorizedOnly,
                            label = {
                                Text(
                                    if (state.uncategorizedCount > 0) {
                                        "Uncategorized (${state.uncategorizedCount})"
                                    } else {
                                        "Uncategorized"
                                    }
                                )
                            },
                        )
                        val targetBudgetId = (state.feedState as? TransactionsFeedState.Loaded)?.targetBudgetIdForAdd
                        FilterChip(
                            selected = state.lineItemFilterId != null,
                            onClick = {
                                if (targetBudgetId != null) {
                                    scope.launch {
                                        filterLineItemOptions = viewModel.loadLineItemOptions(targetBudgetId)
                                        showLineItemFilterPicker = true
                                    }
                                }
                            },
                            leadingIcon = {
                                Icon(Icons.Outlined.FilterList, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = {
                                Text(state.lineItemFilterLabel ?: "Line Item", maxLines = 1)
                            },
                        )
                        FilterChip(
                            selected = false,
                            onClick = {
                                scope.launch {
                                    rulesLineItemOptions = targetBudgetId?.let { viewModel.loadLineItemOptions(it) }.orEmpty()
                                    showRulesDialog = true
                                }
                            },
                            leadingIcon = {
                                Icon(Icons.Outlined.AutoFixHigh, contentDescription = null, modifier = Modifier.size(16.dp))
                            },
                            label = {
                                Text(
                                    if (state.merchantRules.isNotEmpty()) "Rules (${state.merchantRules.size})" else "Rules",
                                    maxLines = 1,
                                )
                            },
                        )
                    }
                }
            }

            PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                when (val feed = state.feedState) {
                    is TransactionsFeedState.NoBudgetForMonth -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            if (state.conflicts.isNotEmpty()) {
                                item {
                                    BudgetConflictBanner(
                                        conflicts = state.conflicts,
                                        onKeepServer = viewModel::keepServerConflict,
                                        onRetryMine = viewModel::retryMineConflict,
                                    )
                                }
                            }
                            if (state.failedMutations.isNotEmpty()) {
                                item {
                                    FailedMutationsBanner(
                                        failed = state.failedMutations,
                                        onRetry = viewModel::retryFailedMutation,
                                        onDiscard = viewModel::discardFailedMutation,
                                    )
                                }
                            }
                            item {
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surface,
                                    ),
                                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Column(
                                        modifier = Modifier.padding(20.dp),
                                        verticalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Text(
                                            text = "No budget for ${feed.month.displayLabel()} yet",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                        Text(
                                            text = "Create this month's budget on the Budget tab, or switch to All Months to browse earlier transactions.",
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Button(onClick = onGoToBudget) {
                                                Text("Go to Budget")
                                            }
                                            OutlinedButton(
                                                onClick = { viewModel.setScope(TransactionScope.ALL_MONTHS) },
                                            ) {
                                                Text("Show All Months")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    is TransactionsFeedState.Loaded -> {
                        LazyColumn(
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 16.dp,
                                end = 16.dp,
                                top = 8.dp,
                                bottom = 92.dp,
                            ),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (state.conflicts.isNotEmpty()) {
                                item {
                                    BudgetConflictBanner(
                                        conflicts = state.conflicts,
                                        onKeepServer = viewModel::keepServerConflict,
                                        onRetryMine = viewModel::retryMineConflict,
                                    )
                                }
                            }
                            if (state.failedMutations.isNotEmpty()) {
                                item {
                                    FailedMutationsBanner(
                                        failed = state.failedMutations,
                                        onRetry = viewModel::retryFailedMutation,
                                        onDiscard = viewModel::discardFailedMutation,
                                    )
                                }
                            }

                            if (state.filteredRows.isEmpty()) {
                                item {
                                    Card(
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.surface,
                                        ),
                                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Column(
                                            modifier = Modifier.padding(20.dp),
                                            verticalArrangement = Arrangement.spacedBy(6.dp),
                                        ) {
                                            Text(
                                                text = if (state.searchQuery.isNotBlank() || state.kindFilter != TransactionKindFilter.ALL) {
                                                    "No matching transactions"
                                                } else if (state.scope == TransactionScope.SELECTED_MONTH) {
                                                    "No transactions in ${state.activeMonth.displayLabel()}"
                                                } else {
                                                    "No transactions yet"
                                                },
                                                style = MaterialTheme.typography.titleMedium,
                                                fontWeight = FontWeight.SemiBold,
                                            )
                                            Text(
                                                text = "Tap + to record an expense, income, or split transaction.",
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                }
                            } else {
                                items(
                                    items = state.filteredRows,
                                    key = { it.transaction.id },
                                ) { row ->
                                    TransactionRowCard(
                                        row = row,
                                        showMonthBadge = state.scope == TransactionScope.ALL_MONTHS,
                                        onClick = {
                                            scope.launch {
                                                // Always load this transaction's OWN budget's line items
                                                val options = viewModel.loadLineItemOptions(row.transaction.budgetId)
                                                editorSession = EditorSession(
                                                    budgetId = row.transaction.budgetId,
                                                    targetMonth = row.budgetMonth ?: state.activeMonth,
                                                    existing = row.transactionWithSplits,
                                                    lineItems = options,
                                                )
                                            }
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // + Add FAB
        val addTargetBudgetId = loadedFeed?.targetBudgetIdForAdd
        if (addTargetBudgetId != null) {
            FloatingActionButton(
                onClick = {
                    scope.launch {
                        val options = viewModel.loadLineItemOptions(addTargetBudgetId)
                        editorSession = EditorSession(
                            budgetId = addTargetBudgetId,
                            targetMonth = state.activeMonth,
                            existing = null,
                            lineItems = options,
                        )
                    }
                },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = "Add transaction")
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(16.dp),
        )
    }

    if (showLineItemFilterPicker) {
        SearchableLineItemPickerDialog(
            title = "Filter by Line Item",
            options = filterLineItemOptions,
            selectedId = state.lineItemFilterId,
            allowClearOption = true,
            clearOptionLabel = "All line items",
            onSelect = { opt -> viewModel.setLineItemFilter(opt) },
            onDismiss = { showLineItemFilterPicker = false },
        )
    }

    if (showRulesDialog) {
        MerchantRulesDialog(
            rules = state.merchantRules,
            lineItemOptions = rulesLineItemOptions,
            onAddRule = { pattern, groupName, lineItemName, applyExisting ->
                viewModel.upsertMerchantRule(
                    merchantPattern = pattern,
                    categoryGroupName = groupName,
                    lineItemName = lineItemName,
                    applyToExistingUncategorized = applyExisting,
                )
            },
            onDeleteRule = viewModel::deleteMerchantRule,
            onDismiss = { showRulesDialog = false },
        )
    }

    val activeEditor = editorSession
    if (activeEditor != null) {
        TransactionEditorDialog(
            existing = activeEditor.existing,
            targetMonth = activeEditor.targetMonth,
            lineItemOptions = activeEditor.lineItems,
            merchantRules = state.merchantRules,
            availableBudgets = state.allBudgets,
            loadLineItemsForBudget = viewModel::loadLineItemOptions,
            onDismiss = { editorSession = null },
            onSave = { targetBudgetId, kind, occurredOn, merchant, memo, totalCents, isTransfer, isPending, splits, saveRule, ruleGroup, ruleItem ->
                if (activeEditor.existing == null) {
                    viewModel.createTransaction(
                        budgetId = activeEditor.budgetId,
                        kind = kind,
                        occurredOn = occurredOn,
                        merchant = merchant,
                        memo = memo,
                        totalCents = totalCents,
                        isTransfer = isTransfer,
                        isPending = isPending,
                        splits = splits,
                        saveMerchantRule = saveRule,
                        merchantRuleGroupName = ruleGroup,
                        merchantRuleLineItemName = ruleItem,
                    )
                } else {
                    viewModel.updateTransaction(
                        existing = activeEditor.existing,
                        kind = kind,
                        occurredOn = occurredOn,
                        merchant = merchant,
                        memo = memo,
                        totalCents = totalCents,
                        isTransfer = isTransfer,
                        isPending = isPending,
                        splits = splits,
                        saveMerchantRule = saveRule,
                        merchantRuleGroupName = ruleGroup,
                        merchantRuleLineItemName = ruleItem,
                        targetBudgetId = targetBudgetId.ifBlank { activeEditor.existing.transaction.budgetId },
                    )
                }
                editorSession = null
            },
            onDelete = activeEditor.existing?.let { existingTx ->
                {
                    viewModel.deleteTransaction(existingTx)
                    editorSession = null
                }
            },
        )
    }
}

@Composable
private fun TransactionRowCard(
    row: TransactionLedgerRow,
    showMonthBadge: Boolean,
    onClick: () -> Unit,
) {
    val tx = row.transaction
    val isIncome = tx.kind == "income"
    val isRefund = tx.kind == "refund"
    val isInflow = isIncome || isRefund
    val signedAmount = if (isInflow) {
        "+${MoneyFormat.formatCents(tx.totalCents)}"
    } else {
        "-${MoneyFormat.formatCents(tx.totalCents)}"
    }
    val amountColor = when {
        isRefund -> refundTealColor()
        isIncome -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurface
    }

    val amberBorder = Color(0xFFD97706)
    val amberBadgeBg = Color(0x33F59E0B)
    val amberBadgeFg = Color(0xFFB45309)

    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (row.isUncategorized) {
                Color(0x14F59E0B)
            } else {
                MaterialTheme.colorScheme.surface
            }
        ),
        border = if (row.isUncategorized) {
            BorderStroke(1.5.dp, amberBorder)
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
        },
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = tx.merchant?.takeIf { it.isNotBlank() } ?: "Untitled",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "${tx.occurredOn} · ${row.categorySummary}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!tx.memo.isNullOrBlank()) {
                    Text(
                        text = tx.memo,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isRefund || tx.isPending || tx.isTransfer || (showMonthBadge && row.budgetMonth != null)) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        modifier = Modifier.padding(top = 2.dp),
                    ) {
                        if (isRefund) {
                            BadgePill(
                                label = "Refund",
                                containerColor = refundTealColor().copy(alpha = 0.16f),
                                contentColor = refundTealColor(),
                            )
                        }
                        if (tx.isPending) {
                            BadgePill(
                                label = "Pending",
                                containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                        }
                        if (tx.isTransfer) {
                            BadgePill(
                                label = "Transfer",
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (showMonthBadge && row.budgetMonth != null) {
                            BadgePill(
                                label = row.budgetMonth.shortLabel(),
                                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }

            Text(
                text = signedAmount,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = amountColor,
            )
        }
    }
}

@Composable
private fun BadgePill(
    label: String,
    containerColor: androidx.compose.ui.graphics.Color,
    contentColor: androidx.compose.ui.graphics.Color,
) {
    Surface(
        color = containerColor,
        contentColor = contentColor,
        shape = RoundedCornerShape(6.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
