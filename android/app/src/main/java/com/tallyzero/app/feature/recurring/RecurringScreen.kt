package com.tallyzero.app.feature.recurring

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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.automirrored.outlined.PlaylistAddCheck
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tallyzero.app.core.db.RecurringBillEntity
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MenuAnchorType
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.core.ui.MoneyTextField
import com.tallyzero.app.feature.budget.BudgetConflictBanner
import com.tallyzero.app.feature.budget.FailedMutationsBanner

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RecurringScreen(
    viewModel: RecurringViewModel,
    onOpenLineItem: (budgetId: String, lineItemId: String) -> Unit,
    onGoToBudget: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    var showAddDialog by remember { mutableStateOf(false) }
    var editTarget by remember { mutableStateOf<RecurringBillEntity?>(null) }
    var deleteTarget by remember { mutableStateOf<RecurringBillEntity?>(null) }

    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbarHostState.showSnackbar(text)
            viewModel.clearNotices()
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Top bar: 2-segment Recurring Bills | Sinking Funds + synced month switcher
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
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        listOf(
                            RecurringSection.BILLS to "Recurring Bills",
                            RecurringSection.SINKING_FUNDS to "Sinking Funds",
                        ).forEachIndexed { idx, (section, label) ->
                            SegmentedButton(
                                selected = state.selectedSection == section,
                                onClick = { viewModel.setSection(section) },
                                shape = SegmentedButtonDefaults.itemShape(index = idx, count = 2),
                            ) {
                                Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = viewModel::prevMonth,
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous month")
                            }
                            Text(
                                text = state.activeMonth.displayLabel(),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                            IconButton(
                                onClick = viewModel::nextMonth,
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(Icons.Outlined.ChevronRight, contentDescription = "Next month")
                            }
                        }

                        if (state.selectedSection == RecurringSection.BILLS) {
                            OutlinedButton(
                                onClick = viewModel::applyDueBillsToActiveMonth,
                                enabled = state.activeBudget != null && state.bills.any { it.isActive } && !state.isWorking,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Outlined.PlaylistAddCheck,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp),
                                )
                                Spacer(Modifier.size(6.dp))
                                Text(
                                    text = "Apply to ${state.activeMonth.shortLabel()}",
                                    style = MaterialTheme.typography.labelMedium,
                                )
                            }
                        }
                    }
                }
            }

            PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(
                        start = 16.dp,
                        end = 16.dp,
                        top = 8.dp,
                        bottom = 92.dp,
                    ),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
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

                    when (state.selectedSection) {
                        RecurringSection.BILLS -> {
                            if (state.bills.isEmpty()) {
                                item {
                                    EmptyStateCard(
                                        title = "No recurring bills yet",
                                        body = "Add monthly bills like rent, utilities, or subscriptions, then apply them to any month's budget in one tap.",
                                        actionLabel = "Add Recurring Bill",
                                        onAction = { showAddDialog = true },
                                    )
                                }
                            } else {
                                items(items = state.bills, key = { it.id }) { bill ->
                                    RecurringBillCard(
                                        bill = bill,
                                        onEdit = { editTarget = bill },
                                        onDelete = { deleteTarget = bill },
                                    )
                                }
                            }
                        }

                        RecurringSection.SINKING_FUNDS -> {
                            if (state.activeBudget == null) {
                                item {
                                    EmptyStateCard(
                                        title = "No budget for ${state.activeMonth.displayLabel()} yet",
                                        body = "Create this month's budget to track sinking fund carryovers and balances.",
                                        actionLabel = "Go to Budget",
                                        onAction = onGoToBudget,
                                    )
                                }
                            } else if (state.sinkingFunds.isEmpty()) {
                                item {
                                    EmptyStateCard(
                                        title = "No sinking funds in ${state.activeMonth.displayLabel()}",
                                        body = "Mark any line item as a sinking fund on the Budget tab to carry unspent balances forward month to month.",
                                        actionLabel = "Go to Budget",
                                        onAction = onGoToBudget,
                                    )
                                }
                            } else {
                                items(items = state.sinkingFunds, key = { it.lineItemId }) { fund ->
                                    SinkingFundCard(
                                        fund = fund,
                                        onClick = { onOpenLineItem(fund.budgetId, fund.lineItemId) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (state.selectedSection == RecurringSection.BILLS) {
            FloatingActionButton(
                onClick = { showAddDialog = true },
                containerColor = MaterialTheme.colorScheme.primary,
                contentColor = MaterialTheme.colorScheme.onPrimary,
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(16.dp),
            ) {
                Icon(Icons.Outlined.Add, contentDescription = "Add recurring bill")
            }
        }

        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(16.dp),
        )
    }

    if (showAddDialog) {
        RecurringBillEditorDialog(
            existing = null,
            budgetItemOptions = state.budgetItemOptions,
            onDismiss = { showAddDialog = false },
            onSave = { name, groupName, amountCents, dueDay, isActive, cadence, dueMonth, lastPaidCents, lineItemName ->
                viewModel.createBill(
                    name = name,
                    categoryGroupName = groupName,
                    amountCents = amountCents,
                    dueDay = dueDay,
                    isActive = isActive,
                    cadence = cadence,
                    dueMonth = dueMonth,
                    lastPaidAmountCents = lastPaidCents,
                    lineItemName = lineItemName,
                )
                showAddDialog = false
            },
        )
    }

    val editing = editTarget
    if (editing != null) {
        RecurringBillEditorDialog(
            existing = editing,
            onDismiss = { editTarget = null },
            budgetItemOptions = state.budgetItemOptions,
            onSave = { name, groupName, amountCents, dueDay, isActive, cadence, dueMonth, lastPaidCents, lineItemName ->
                viewModel.updateBill(
                    existing = editing,
                    name = name,
                    categoryGroupName = groupName,
                    amountCents = amountCents,
                    dueDay = dueDay,
                    isActive = isActive,
                    cadence = cadence,
                    dueMonth = dueMonth,
                    lastPaidAmountCents = lastPaidCents,
                    lineItemName = lineItemName,
                )
                editTarget = null
            },
        )
    }

    val deleting = deleteTarget
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete recurring bill?") },
            text = {
                Text("Remove \"${deleting.name}\" (${MoneyFormat.formatCents(deleting.amountCents)}/mo)? Existing budget line items won't be deleted.")
            },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.deleteBill(deleting)
                        deleteTarget = null
                    },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    ),
                ) {
                    Text("Delete")
                }
            },
            dismissButton = {
                TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun RecurringBillCard(
    bill: RecurringBillEntity,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = bill.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Surface(
                        color = if (bill.isActive) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceVariant
                        },
                        contentColor = if (bill.isActive) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        shape = RoundedCornerShape(6.dp),
                    ) {
                        Text(
                            text = if (bill.isActive) "Active" else "Paused",
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }

                val nextDue = RecurringCalculations.nextDueDate(bill.cadence, bill.dueDay, bill.dueMonth)
                val setAside = RecurringCalculations.monthlySetAsideCents(bill.amountCents, bill.cadence)
                val cadenceStr = RecurringCalculations.cadenceLabel(bill.cadence)
                val subtitle = buildString {
                    append(cadenceStr)
                    append(" · Next: ")
                    append(nextDue.toString())
                    if (!bill.categoryGroupName.isNullOrBlank()) {
                        append(" · ${bill.categoryGroupName}")
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (!bill.lineItemName.isNullOrBlank()) {
                        "Budget item: ${designatedBudgetItemLabel(bill)} (added on top when due)"
                    } else {
                        "Budget item: ${designatedBudgetItemLabel(bill)}"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (bill.cadence != RecurringCalculations.CADENCE_MONTHLY) {
                    Text(
                        text = buildString {
                            append("Set aside ${MoneyFormat.formatCents(setAside)}/mo")
                            bill.lastPaidAmountCents?.let { lp ->
                                append(" · Last paid ${MoneyFormat.formatCents(lp)}")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Column(horizontalAlignment = Alignment.End) {
                Text(
                    text = MoneyFormat.formatCents(bill.amountCents),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Row {
                    IconButton(onClick = onEdit, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Outlined.Edit,
                            contentDescription = "Edit bill",
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    IconButton(onClick = onDelete, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete bill",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SinkingFundCard(
    fund: SinkingFundRow,
    onClick: () -> Unit,
) {
    val balanceColor = when {
        fund.availableCents < 0L -> MaterialTheme.colorScheme.error
        else -> MaterialTheme.colorScheme.primary
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = fund.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = fund.groupName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text(
                        text = MoneyFormat.formatCents(fund.availableCents),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = balanceColor,
                    )
                    Text(
                        text = "Available",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                FundStat("Carryover", MoneyFormat.formatCents(fund.carryoverCents))
                FundStat("Planned", MoneyFormat.formatCents(fund.plannedCents))
                FundStat("Spent", MoneyFormat.formatCents(fund.spentCents))
            }

            if (fund.targetCents != null && fund.targetCents > 0L && fund.progressFraction != null) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    LinearProgressIndicator(
                        progress = { fund.progressFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                    )
                    Text(
                        text = "Goal: ${MoneyFormat.formatCents(fund.targetCents)} (${(fund.progressFraction * 100).toInt()}%)",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun FundStat(label: String, value: String) {
    Column {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
        )
    }
}

@Composable
private fun EmptyStateCard(
    title: String,
    body: String,
    actionLabel: String,
    onAction: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Text(
                text = body,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(onClick = onAction) {
                Text(actionLabel)
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RecurringBillEditorDialog(
    existing: RecurringBillEntity?,
    budgetItemOptions: List<BudgetItemOption> = emptyList(),
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        categoryGroupName: String?,
        amountCents: Long,
        dueDay: Int,
        isActive: Boolean,
        cadence: String,
        dueMonth: Int?,
        lastPaidAmountCents: Long?,
        lineItemName: String?,
    ) -> Unit,
) {
    var name by remember { mutableStateOf(existing?.name.orEmpty()) }
    var groupText by remember { mutableStateOf(existing?.categoryGroupName.orEmpty()) }
    var amountCents by remember { mutableLongStateOf(existing?.amountCents ?: 0L) }
    var dueDayText by remember { mutableStateOf((existing?.dueDay ?: 1).toString()) }
    var cadence by remember { mutableStateOf(existing?.cadence ?: RecurringCalculations.CADENCE_MONTHLY) }
    var dueMonth by remember { mutableIntStateOf(existing?.dueMonth ?: java.time.LocalDate.now().monthValue) }
    var monthDropdownExpanded by remember { mutableStateOf(false) }
    var lastPaidCents by remember { mutableLongStateOf(existing?.lastPaidAmountCents ?: 0L) }
    var hasLastPaid by remember { mutableStateOf(existing?.lastPaidAmountCents != null) }
    var isActive by remember { mutableStateOf(existing?.isActive ?: true) }
    var lineItemText by remember { mutableStateOf(existing?.lineItemName.orEmpty()) }
    var budgetItemExpanded by remember { mutableStateOf(false) }
    val budgetItemMatches = budgetItemOptions.filter {
        lineItemText.isBlank() || it.label.contains(lineItemText.trim(), ignoreCase = true) ||
            it.lineItemName.contains(lineItemText.trim(), ignoreCase = true)
    }

    val parsedDueDay = dueDayText.trim().toIntOrNull()
    val canSave = name.trim().isNotEmpty() && parsedDueDay != null && parsedDueDay in 1..31
    val previewSetAside = RecurringCalculations.monthlySetAsideCents(amountCents, cadence)
    val previewNextDue = parsedDueDay?.takeIf { it in 1..31 }?.let { day ->
        RecurringCalculations.nextDueDate(
            cadence = cadence,
            dueDay = day,
            dueMonth = if (cadence == RecurringCalculations.CADENCE_MONTHLY) null else dueMonth,
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Add Recurring Bill" else "Edit Recurring Bill") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Bill name") },
                    placeholder = { Text("e.g. Auto Insurance, Amazon Prime") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = groupText,
                    onValueChange = { groupText = it },
                    label = { Text("Category group (optional)") },
                    placeholder = { Text("e.g. Bills") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                ExposedDropdownMenuBox(
                    expanded = budgetItemExpanded && budgetItemMatches.isNotEmpty(),
                    onExpandedChange = { budgetItemExpanded = it },
                ) {
                    OutlinedTextField(
                        value = lineItemText,
                        onValueChange = {
                            lineItemText = it
                            budgetItemExpanded = true
                        },
                        label = { Text("Budget item (optional)") },
                        placeholder = { Text("Blank = line item named after the bill") },
                        supportingText = {
                            Text(
                                "Pick a Group / Line Item or type a line-item name. In a month this bill " +
                                    "is due, its amount is added on top of that item's planned amount."
                            )
                        },
                        trailingIcon = {
                            if (budgetItemOptions.isNotEmpty()) {
                                ExposedDropdownMenuDefaults.TrailingIcon(
                                    expanded = budgetItemExpanded && budgetItemMatches.isNotEmpty()
                                )
                            }
                        },
                        singleLine = true,
                        modifier = Modifier
                            .menuAnchor(MenuAnchorType.PrimaryEditable)
                            .fillMaxWidth(),
                    )
                    ExposedDropdownMenu(
                        expanded = budgetItemExpanded && budgetItemMatches.isNotEmpty(),
                        onDismissRequest = { budgetItemExpanded = false },
                    ) {
                        budgetItemMatches.forEach { option ->
                            DropdownMenuItem(
                                text = { Text(option.label) },
                                onClick = {
                                    lineItemText = option.lineItemName
                                    groupText = option.groupName
                                    budgetItemExpanded = false
                                },
                            )
                        }
                    }
                }

                Text(
                    text = "Cadence",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    listOf(
                        RecurringCalculations.CADENCE_MONTHLY to "Monthly",
                        RecurringCalculations.CADENCE_SEMI_ANNUAL to "6 Months",
                        RecurringCalculations.CADENCE_ANNUAL to "Annual",
                    ).forEach { (value, label) ->
                        FilterChip(
                            selected = cadence == value,
                            onClick = { cadence = value },
                            label = { Text(label, maxLines = 1) },
                        )
                    }
                }

                if (cadence != RecurringCalculations.CADENCE_MONTHLY) {
                    ExposedDropdownMenuBox(
                        expanded = monthDropdownExpanded,
                        onExpandedChange = { monthDropdownExpanded = it },
                    ) {
                        OutlinedTextField(
                            value = RecurringCalculations.monthName(dueMonth),
                            onValueChange = {},
                            readOnly = true,
                            label = { Text("Due Month") },
                            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = monthDropdownExpanded) },
                            modifier = Modifier
                                .menuAnchor(MenuAnchorType.PrimaryNotEditable)
                                .fillMaxWidth(),
                        )
                        ExposedDropdownMenu(
                            expanded = monthDropdownExpanded,
                            onDismissRequest = { monthDropdownExpanded = false },
                        ) {
                            (1..12).forEach { m ->
                                DropdownMenuItem(
                                    text = { Text(RecurringCalculations.monthName(m)) },
                                    onClick = {
                                        dueMonth = m
                                        monthDropdownExpanded = false
                                    },
                                )
                            }
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    MoneyTextField(
                        cents = amountCents,
                        onCentsChange = { amountCents = it },
                        label = "Amount",
                        clearOnFocus = existing != null,
                        modifier = Modifier.weight(1.3f),
                    )
                    OutlinedTextField(
                        value = dueDayText,
                        onValueChange = { dueDayText = it.filter { ch -> ch.isDigit() }.take(2) },
                        label = { Text("Due day") },
                        isError = dueDayText.isNotBlank() && (parsedDueDay == null || parsedDueDay !in 1..31),
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(0.9f),
                    )
                }

                if (cadence != RecurringCalculations.CADENCE_MONTHLY) {
                    MoneyTextField(
                        cents = lastPaidCents,
                        onCentsChange = {
                            lastPaidCents = it
                            hasLastPaid = it > 0L
                        },
                        label = "Last Paid Amount (optional)",
                        clearOnFocus = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        text = buildString {
                            append("Monthly set-aside: ${MoneyFormat.formatCents(previewSetAside)}/mo")
                            if (previewNextDue != null) {
                                append(" · Next due: $previewNextDue")
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Active", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = isActive, onCheckedChange = { isActive = it })
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val day = parsedDueDay ?: return@Button
                    val resolvedMonth = if (cadence == RecurringCalculations.CADENCE_MONTHLY) null else dueMonth
                    val resolvedLastPaid = if (cadence != RecurringCalculations.CADENCE_MONTHLY && hasLastPaid && lastPaidCents > 0L) {
                        lastPaidCents
                    } else {
                        null
                    }
                    onSave(
                        name.trim(),
                        groupText.trim().ifBlank { null },
                        amountCents,
                        day,
                        isActive,
                        cadence,
                        resolvedMonth,
                        resolvedLastPaid,
                        lineItemText.trim().ifBlank { null },
                    )
                },
                enabled = canSave,
            ) {
                Text(if (existing == null) "Add" else "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
