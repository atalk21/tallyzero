package com.tallyzero.app.feature.budget

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.core.ui.refundTealColor
import com.tallyzero.app.feature.transactions.BudgetLineItemOption
import com.tallyzero.app.feature.transactions.TransactionEditorDialog
import com.tallyzero.app.feature.transactions.TransactionsViewModel
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch

@Composable
fun BudgetItemTransactionsScreen(
    budgetId: String,
    lineItemId: String,
    viewModel: BudgetViewModel,
    transactionsViewModel: TransactionsViewModel,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val txState by transactionsViewModel.uiState.collectAsStateWithLifecycle()
    val itemFlow = remember(budgetId, lineItemId) { viewModel.observeComputedLineItem(budgetId, lineItemId) }
    val txFlow = remember(budgetId, lineItemId) { viewModel.observeItemTransactions(budgetId, lineItemId) }

    val lineItem by itemFlow.collectAsStateWithLifecycle(initialValue = null)
    val transactions by txFlow.collectAsStateWithLifecycle(initialValue = emptyList())

    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    var showEditPlanned by remember { mutableStateOf(false) }
    var editorTarget by remember { mutableStateOf<TransactionWithSplits?>(null) }
    var showTxEditor by remember { mutableStateOf(false) }
    var editorOptions by remember { mutableStateOf<List<BudgetLineItemOption>>(emptyList()) }

    fun openTxEditor(existing: TransactionWithSplits?) {
        scope.launch {
            editorOptions = transactionsViewModel.loadLineItemOptions(budgetId)
            editorTarget = existing
            showTxEditor = true
        }
    }

    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbarHostState.showSnackbar(text)
            viewModel.clearNotices()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar with Back arrow, item title, and + Add button
            Surface(color = MaterialTheme.colorScheme.background) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = onBack) {
                        Icon(
                            Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = "Back to budget",
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = lineItem?.entity?.name ?: "Budget Item",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = state.activeMonth.displayLabel(),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = { openTxEditor(null) },
                        enabled = lineItem != null,
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("Add")
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f))

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                lineItem?.let { item ->
                    item(key = "item_metrics") {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                // Tappable Planned column
                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(8.dp))
                                        .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f))
                                        .clickable { showEditPlanned = true }
                                        .padding(vertical = 6.dp, horizontal = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(
                                        text = "Planned · Edit",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = MoneyFormat.formatCents(item.entity.plannedCents),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }

                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 6.dp, horizontal = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(
                                        text = "Actual",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = MoneyFormat.formatCents(item.actualCents),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }

                                Column(
                                    modifier = Modifier
                                        .weight(1f)
                                        .padding(vertical = 6.dp, horizontal = 4.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                ) {
                                    Text(
                                        text = "Remaining",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Text(
                                        text = MoneyFormat.formatCents(item.remainingCents),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (item.remainingCents < 0L) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                    )
                                }
                            }
                            if (!item.isArchived) {
                                val matched = MatchActual.alreadyMatches(item.entity.plannedCents, item.actualCents)
                                val target = MatchActual.plannedCentsForActual(item.actualCents)
                                OutlinedButton(
                                    onClick = {
                                        viewModel.updateLineItem(
                                            item = item.entity,
                                            name = item.entity.name,
                                            plannedCents = target,
                                            autoRemainder = if (item.entity.autoRemainder) false else item.entity.autoRemainder,
                                        )
                                    },
                                    enabled = !matched && !state.isBusy,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                                ) {
                                    Text(
                                        if (matched) {
                                            "Planned matches actual"
                                        } else {
                                            "Set planned to actual (${MoneyFormat.formatCents(target)})"
                                        }
                                    )
                                }
                            }

                            if (item.groupKind != "income" && !item.isArchived) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(start = 12.dp, end = 12.dp, bottom = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = "Auto-fill remaining margin",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Switch(
                                        checked = item.entity.autoRemainder,
                                        onCheckedChange = { checked ->
                                            viewModel.updateLineItem(
                                                item = item.entity,
                                                name = item.entity.name,
                                                plannedCents = item.entity.plannedCents,
                                                autoRemainder = checked,
                                            )
                                        },
                                    )
                                }
                            }
                        }
                    }
                }

                if (transactions.isEmpty()) {
                    item(key = "empty_tx") {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Text(
                                    text = "No transactions tracked yet",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "Add a transaction for this item to track actual spending.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Button(
                                    onClick = { openTxEditor(null) },
                                    enabled = lineItem != null,
                                ) {
                                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Add Transaction")
                                }
                            }
                        }
                    }
                } else {
                    items(
                        items = transactions,
                        key = { it.transaction.id },
                    ) { row ->
                        ItemTransactionCard(
                            row = row,
                            onClick = { openTxEditor(row.txWithSplits) },
                        )
                    }
                }
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(12.dp),
        )
    }

    if (showEditPlanned && lineItem != null) {
        val entity = lineItem!!.entity
        QuickPlannedAmountDialog(
            itemName = entity.name,
            currentPlannedCents = entity.plannedCents,
            onDismiss = { showEditPlanned = false },
            onSave = { cents ->
                showEditPlanned = false
                viewModel.updateLineItemPlanned(entity, cents)
            },
        )
    }

    if (showTxEditor && lineItem != null) {
        val existing = editorTarget
        TransactionEditorDialog(
            existing = existing,
            targetMonth = state.activeMonth,
            lineItemOptions = editorOptions,
            merchantRules = txState.merchantRules,
            availableBudgets = txState.allBudgets,
            loadLineItemsForBudget = transactionsViewModel::loadLineItemOptions,
            defaultLineItemId = if (existing == null) lineItemId else null,
            onDismiss = {
                showTxEditor = false
                editorTarget = null
            },
            onSave = { targetBudgetId, kind, occurredOn, merchant, memo, totalCents, isTransfer, isPending, splits, saveRule, ruleGroup, ruleItem ->
                showTxEditor = false
                editorTarget = null
                if (existing == null) {
                    transactionsViewModel.createTransaction(
                        budgetId = budgetId,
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
                    transactionsViewModel.updateTransaction(
                        existing = existing,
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
                        targetBudgetId = targetBudgetId.ifBlank { existing.transaction.budgetId },
                    )
                }
            },
            onDelete = if (existing != null) {
                {
                    showTxEditor = false
                    editorTarget = null
                    transactionsViewModel.deleteTransaction(existing)
                }
            } else null,
        )
    }
}

@Composable
private fun ItemTransactionCard(
    row: ItemTransactionRow,
    onClick: () -> Unit,
) {
    val tx = row.transaction
    val title = tx.merchant?.takeIf { it.isNotBlank() }
        ?: tx.memo?.takeIf { it.isNotBlank() }
        ?: when (tx.kind) {
            "income" -> "Income"
            "refund" -> "Refund"
            else -> "Expense"
        }
    val subtitle = row.splitMemo?.takeIf { it.isNotBlank() }
        ?: tx.memo?.takeIf { it.isNotBlank() && it != title }

    Card(
        onClick = onClick,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = tx.occurredOn,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (tx.kind == "refund") {
                        TxBadge(
                            text = "Refund",
                            container = refundTealColor().copy(alpha = 0.16f),
                            content = refundTealColor(),
                        )
                    }
                    if (row.isSplitTransaction) {
                        TxBadge(
                            text = "Split",
                            container = MaterialTheme.colorScheme.surfaceVariant,
                            content = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (tx.isPending) {
                        TxBadge(
                            text = "Pending",
                            container = MaterialTheme.colorScheme.secondaryContainer,
                            content = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                    }
                    if (tx.isTransfer) {
                        TxBadge(
                            text = "Transfer",
                            container = MaterialTheme.colorScheme.primaryContainer,
                            content = MaterialTheme.colorScheme.onPrimaryContainer,
                        )
                    }
                }
                if (subtitle != null) {
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            val isRefund = tx.kind == "refund"
            val amountPrefix = if (tx.kind == "income" || isRefund) "+" else "-"
            Text(
                text = "$amountPrefix${MoneyFormat.formatCents(row.splitAmountCents)}",
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = when {
                    isRefund -> refundTealColor()
                    tx.kind == "income" -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                },
            )
        }
    }
}

@Composable
private fun TxBadge(
    text: String,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
) {
    Surface(
        color = container,
        shape = RoundedCornerShape(4.dp),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = content,
            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}
