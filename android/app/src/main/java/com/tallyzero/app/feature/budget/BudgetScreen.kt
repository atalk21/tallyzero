package com.tallyzero.app.feature.budget

import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.ChevronLeft
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.automirrored.outlined.DriveFileMove
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tallyzero.app.core.config.BudgetMetricMode
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.model.MoneyFormat

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BudgetScreen(
    viewModel: BudgetViewModel,
    onOpenLineItem: (budgetId: String, lineItemId: String) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
    listMonthKey: androidx.compose.runtime.MutableState<String?>? = null,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }

    // Dialog states
    var showMenu by remember { mutableStateOf(false) }
    var showStartingBalanceDialog by remember { mutableStateOf(false) }
    var showPeriodStartDialog by remember { mutableStateOf(false) }
    var copyDialogOverwrite by remember { mutableStateOf<Boolean?>(null) }
    var showZeroConfirm by remember { mutableStateOf(false) }
    var showDeleteBudgetConfirm by remember { mutableStateOf(false) }
    var quickEditPlannedItem by remember { mutableStateOf<LineItemEntity?>(null) }
    var addGroupDialogOpen by remember { mutableStateOf(false) }
    var renameGroupTarget by remember { mutableStateOf<CategoryGroupEntity?>(null) }
    var deleteGroupTarget by remember { mutableStateOf<CategoryGroupEntity?>(null) }
    var addItemGroupTarget by remember { mutableStateOf<CategoryGroupEntity?>(null) }
    var editItemTarget by remember { mutableStateOf<Pair<String, LineItemEntity>?>(null) }
    var moveItemTarget by remember { mutableStateOf<Pair<String, LineItemEntity>?>(null) }
    var deleteItemTarget by remember { mutableStateOf<LineItemEntity?>(null) }

    LaunchedEffect(state.message, state.error) {
        val text = state.error ?: state.message
        if (text != null) {
            snackbarHostState.showSnackbar(text)
            viewModel.clearNotices()
        }
    }

    val budget = state.budget
    val localMonthKey = remember { mutableStateOf<String?>(null) }
    val monthKeyHolder = listMonthKey ?: localMonthKey
    val currentMonthKey = "${state.activeMonth.year}-${state.activeMonth.month}"
    LaunchedEffect(currentMonthKey) {
        if (BudgetScrollMemory.shouldResetScroll(monthKeyHolder.value, currentMonthKey)) {
            listState.scrollToItem(0)
        }
        monthKeyHolder.value = currentMonthKey
    }

    Box(modifier = modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Compact Top Bar: < Month Year > | Organize/Done | Budget Actions menu
            Surface(
                color = MaterialTheme.colorScheme.background,
                tonalElevation = 0.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { viewModel.stepMonth(-1) }) {
                        Icon(Icons.Outlined.ChevronLeft, contentDescription = "Previous month")
                    }
                    Text(
                        text = state.activeMonth.displayLabel(),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = { viewModel.stepMonth(1) }) {
                        Icon(Icons.Outlined.ChevronRight, contentDescription = "Next month")
                    }
                    if (budget != null) {
                        TextButton(onClick = viewModel::toggleOrganizeMode) {
                            Text(if (state.organizeMode) "Done" else "Organize")
                        }
                    }
                    Box {
                        IconButton(onClick = { showMenu = true }) {
                            Icon(Icons.Outlined.MoreVert, contentDescription = "Budget actions")
                        }
                        DropdownMenu(
                            expanded = showMenu,
                            onDismissRequest = { showMenu = false },
                        ) {
                            if (budget == null) {
                                DropdownMenuItem(
                                    text = { Text("Copy from another month") },
                                    onClick = {
                                        showMenu = false
                                        copyDialogOverwrite = false
                                    },
                                )
                            } else {
                                DropdownMenuItem(
                                    text = { Text("Budget start date…") },
                                    onClick = {
                                        showMenu = false
                                        showPeriodStartDialog = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Copy / overwrite from month…") },
                                    onClick = {
                                        showMenu = false
                                        copyDialogOverwrite = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = { Text("Zero planned amounts") },
                                    onClick = {
                                        showMenu = false
                                        showZeroConfirm = true
                                    },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "Delete month",
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    },
                                    onClick = {
                                        showMenu = false
                                        showDeleteBudgetConfirm = true
                                    },
                                )
                            }
                        }
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.6f))

            PullToRefreshBox(
                isRefreshing = state.syncStatus.isSyncing,
                onRefresh = viewModel::refresh,
                modifier = Modifier.fillMaxSize(),
            ) {
                if (budget == null) {
                    EmptyMonthState(
                        activeMonth = state.activeMonth,
                        allBudgets = state.allBudgets,
                        conflicts = state.conflicts,
                        failedMutations = state.failedMutations,
                        onKeepServer = viewModel::resolveConflictKeepServer,
                        onRetryMine = viewModel::resolveConflictRetryLocal,
                        onRetryFailed = viewModel::retryFailedMutation,
                        onDiscardFailed = viewModel::discardFailedMutation,
                        onCreateBlank = { viewModel.createBlankBudget(seedDefaultGroups = true) },
                        onCopyPrevious = { prev ->
                            viewModel.copyFromMonth(prev.year, prev.month, overwrite = false)
                        },
                        onCopyOther = { copyDialogOverwrite = false },
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            start = 16.dp,
                            end = 16.dp,
                            top = 12.dp,
                            bottom = 28.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        if (state.conflicts.isNotEmpty()) {
                            item(key = "conflicts") {
                                BudgetConflictBanner(
                                    conflicts = state.conflicts,
                                    onKeepServer = viewModel::resolveConflictKeepServer,
                                    onRetryMine = viewModel::resolveConflictRetryLocal,
                                )
                            }
                        }
                        if (state.failedMutations.isNotEmpty()) {
                            item(key = "failed-mutations") {
                                FailedMutationsBanner(
                                    failed = state.failedMutations,
                                    onRetry = viewModel::retryFailedMutation,
                                    onDiscard = viewModel::discardFailedMutation,
                                )
                            }
                        }

                        // Unpinned scrolling top summary: 2-up cards + 3-stat strip
                        item(key = "summary") {
                            val startPill = formatPeriodStartPill(
                                budget.budget.year,
                                budget.budget.month,
                                budget.budget.periodStartDate,
                            )
                            if (startPill != null) {
                                Surface(
                                    onClick = { showPeriodStartDialog = true },
                                    shape = RoundedCornerShape(999.dp),
                                    color = MaterialTheme.colorScheme.secondaryContainer,
                                    modifier = Modifier.padding(bottom = 8.dp),
                                ) {
                                    Text(
                                        text = startPill,
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                    )
                                }
                            }
                            BudgetSummaryHeader(
                                budget = budget,
                                onEditStartingBalance = {
                                    viewModel.refreshSimpleFinAvailable()
                                    showStartingBalanceDialog = true
                                },
                            )
                        }

                        // 3-way segmented toggle: Planned | Actual | Remaining
                        item(key = "metric_toggle") {
                            MetricModeToggle(
                                selected = state.metricMode,
                                onSelect = viewModel::setMetricMode,
                            )
                        }

                        // Collapsible category groups
                        items(
                            count = budget.groups.size,
                            key = { idx -> budget.groups[idx].entity.id },
                        ) { groupIdx ->
                            val group = budget.groups[groupIdx]
                            val isCollapsed = group.entity.name in state.collapsedGroups && !state.organizeMode
                            val sameKindOtherGroups = budget.groups
                                .map { it.entity }
                                .filter { it.kind == group.entity.kind && it.id != group.entity.id }

                            CategoryGroupCard(
                                group = group,
                                groupIndex = groupIdx,
                                groupCount = budget.groups.size,
                                metricMode = state.metricMode,
                                isCollapsed = isCollapsed,
                                organizeMode = state.organizeMode,
                                canMoveItems = sameKindOtherGroups.isNotEmpty(),
                                onToggleCollapse = { viewModel.toggleGroupCollapsed(group.entity.name) },
                                onMoveGroupUp = {
                                    viewModel.moveGroup(budget.budget.id, budget.groups, groupIdx, groupIdx - 1)
                                },
                                onMoveGroupDown = {
                                    viewModel.moveGroup(budget.budget.id, budget.groups, groupIdx, groupIdx + 1)
                                },
                                onRenameGroup = { renameGroupTarget = group.entity },
                                onDeleteGroup = { deleteGroupTarget = group.entity },
                                onAddItem = { addItemGroupTarget = group.entity },
                                onOpenItem = { item -> onOpenLineItem(budget.budget.id, item.entity.id) },
                                onQuickEditPlanned = { item -> quickEditPlannedItem = item.entity },
                                onMoveItemUp = { itemIdx ->
                                    viewModel.reorderLineItem(group.entity.id, group.items, itemIdx, itemIdx - 1)
                                },
                                onMoveItemDown = { itemIdx ->
                                    viewModel.reorderLineItem(group.entity.id, group.items, itemIdx, itemIdx + 1)
                                },
                                onMoveItemToGroup = { item ->
                                    moveItemTarget = group.entity.kind to item.entity
                                },
                                onEditItem = { item ->
                                    editItemTarget = group.entity.name to item.entity
                                },
                                onDeleteItem = { item ->
                                    deleteItemTarget = item.entity
                                },
                            )
                        }

                        if (state.organizeMode) {
                            item(key = "add_group_cta") {
                                OutlinedButton(
                                    onClick = { addGroupDialogOpen = true },
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Icon(
                                        Icons.Outlined.Add,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp),
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    Text("Add Category Group")
                                }
                            }
                        }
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

    // --- Dialogs ---
    if (showPeriodStartDialog && budget != null) {
        PeriodStartDateDialog(
            budget = budget.budget,
            onDismiss = { showPeriodStartDialog = false },
            onSave = { nextStart ->
                showPeriodStartDialog = false
                viewModel.updatePeriodStartDate(budget.budget, nextStart)
            },
        )
    }

    if (showStartingBalanceDialog && budget != null) {
        StartingBalanceDialog(
            budget = budget,
            simpleFinAvailableCents = state.simpleFinAvailableCents,
            onDismiss = { showStartingBalanceDialog = false },
            onSave = { cents ->
                showStartingBalanceDialog = false
                viewModel.updateStartingCheckingBalance(budget.budget, cents)
            },
        )
    }

    quickEditPlannedItem?.let { item ->
        QuickPlannedAmountDialog(
            itemName = item.name,
            currentPlannedCents = item.plannedCents,
            onDismiss = { quickEditPlannedItem = null },
            onSave = { cents ->
                quickEditPlannedItem = null
                viewModel.updateLineItemPlanned(item, cents)
            },
        )
    }

    if (addGroupDialogOpen && budget != null) {
        GroupEditorDialog(
            existing = null,
            onDismiss = { addGroupDialogOpen = false },
            onSave = { name, kind ->
                addGroupDialogOpen = false
                viewModel.createGroup(budget.budget.id, name, kind)
            },
        )
    }

    renameGroupTarget?.let { grp ->
        GroupEditorDialog(
            existing = grp,
            onDismiss = { renameGroupTarget = null },
            onSave = { name, _ ->
                renameGroupTarget = null
                viewModel.renameGroup(grp, name)
            },
        )
    }

    deleteGroupTarget?.let { grp ->
        ConfirmActionDialog(
            title = "Delete \"${grp.name}\"?",
            body = "This removes the category group and its line items from this month.",
            confirmLabel = "Delete",
            destructive = true,
            onDismiss = { deleteGroupTarget = null },
            onConfirm = {
                deleteGroupTarget = null
                viewModel.deleteGroup(grp)
            },
        )
    }

    addItemGroupTarget?.let { grp ->
        if (budget != null) {
            LineItemEditorDialog(
                groupName = grp.name,
                groupKind = grp.kind,
                existing = null,
                onDismiss = { addItemGroupTarget = null },
                onSave = { name, planned, isSinking, target, dueDay, autoRemainder ->
                    addItemGroupTarget = null
                    viewModel.createLineItem(
                        budgetId = budget.budget.id,
                        groupId = grp.id,
                        name = name,
                        plannedCents = planned,
                        isSinkingFund = isSinking,
                        sinkingTargetCents = target,
                        dueDay = dueDay,
                        autoRemainder = autoRemainder,
                    )
                },
            )
        }
    }

    editItemTarget?.let { (groupName, item) ->
        val itemGroupKind = budget?.groups?.firstOrNull { it.entity.id == item.groupId }?.entity?.kind ?: "expense"
        LineItemEditorDialog(
            groupName = groupName,
            groupKind = itemGroupKind,
            existing = item,
            onDismiss = { editItemTarget = null },
            onSave = { name, planned, isSinking, target, dueDay, autoRemainder ->
                editItemTarget = null
                viewModel.updateLineItem(
                    item = item,
                    name = name,
                    plannedCents = planned,
                    isSinkingFund = isSinking,
                    sinkingTargetCents = target,
                    dueDay = dueDay,
                    autoRemainder = autoRemainder,
                )
            },
        )
    }

    moveItemTarget?.let { (kind, item) ->
        val candidates = budget?.groups
            ?.map { it.entity }
            ?.filter { it.kind == kind && it.id != item.groupId }
            .orEmpty()
        MoveLineItemDialog(
            item = item,
            targetGroups = candidates,
            onDismiss = { moveItemTarget = null },
            onSelectGroup = { targetGroupId ->
                moveItemTarget = null
                viewModel.moveLineItemToGroup(item, targetGroupId)
            },
        )
    }

    deleteItemTarget?.let { item ->
        ConfirmActionDialog(
            title = "Delete \"${item.name}\"?",
            body = "This removes the line item from this month's budget.",
            confirmLabel = "Delete",
            destructive = true,
            onDismiss = { deleteItemTarget = null },
            onConfirm = {
                deleteItemTarget = null
                viewModel.deleteLineItem(item)
            },
        )
    }

    copyDialogOverwrite?.let { overwrite ->
        val sources = state.allBudgets.filter {
            !(it.year == state.activeMonth.year && it.month == state.activeMonth.month)
        }
        CopyBudgetDialog(
            targetMonth = state.activeMonth,
            availableSources = sources,
            overwrite = overwrite,
            onDismiss = { copyDialogOverwrite = null },
            onSelectSource = { srcYear, srcMonth, periodStartDate ->
                copyDialogOverwrite = null
                viewModel.copyFromMonth(
                    srcYear,
                    srcMonth,
                    overwrite = overwrite,
                    periodStartDate = periodStartDate,
                )
            },
        )
    }

    if (showZeroConfirm && budget != null) {
        ConfirmActionDialog(
            title = "Zero Planned Amounts?",
            body = "Sets every line item's planned amount in ${state.activeMonth.displayLabel()} to $0.00. Transactions are kept.",
            confirmLabel = "Zero All",
            destructive = false,
            onDismiss = { showZeroConfirm = false },
            onConfirm = {
                showZeroConfirm = false
                viewModel.zeroPlannedAmounts(budget.budget.id)
            },
        )
    }

    if (showDeleteBudgetConfirm && budget != null) {
        ConfirmActionDialog(
            title = "Delete ${state.activeMonth.displayLabel()}?",
            body = "Deletes this month's budget plan so you can start fresh or copy from another month.",
            confirmLabel = "Delete Month",
            destructive = true,
            onDismiss = { showDeleteBudgetConfirm = false },
            onConfirm = {
                showDeleteBudgetConfirm = false
                viewModel.deleteBudget(budget.budget)
            },
        )
    }
}

@Composable
private fun BudgetSummaryHeader(
    budget: ComputedBudget,
    onEditStartingBalance: () -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // 2-up compact cards: Checking Balance + Left to Budget
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // Checking Balance card (tappable)
            Card(
                onClick = onEditStartingBalance,
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.weight(1f),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Checking Balance",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = MoneyFormat.formatCents(budget.checkingBalanceCents),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                        color = if (budget.checkingBalanceCents < 0L) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 1,
                    )
                    Text(
                        text = "Start ${MoneyFormat.formatCents(budget.budget.startingCheckingBalanceCents)} · Tap to edit",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            // Left to Budget card (zero-based highlight)
            val left = budget.leftToBudgetCents
            val (containerColor, borderColor, accentColor, statusText) = when {
                left == 0L -> Quad(
                    MaterialTheme.colorScheme.primaryContainer,
                    MaterialTheme.colorScheme.primary.copy(alpha = 0.5f),
                    MaterialTheme.colorScheme.onPrimaryContainer,
                    "Every dollar assigned",
                )
                left > 0L -> Quad(
                    MaterialTheme.colorScheme.secondaryContainer,
                    MaterialTheme.colorScheme.secondary.copy(alpha = 0.45f),
                    MaterialTheme.colorScheme.onSecondaryContainer,
                    "Left to assign",
                )
                else -> Quad(
                    MaterialTheme.colorScheme.errorContainer,
                    MaterialTheme.colorScheme.error.copy(alpha = 0.5f),
                    MaterialTheme.colorScheme.onErrorContainer,
                    "Over-allocated",
                )
            }

            Card(
                colors = CardDefaults.cardColors(containerColor = containerColor),
                border = BorderStroke(1.dp, borderColor),
                modifier = Modifier.weight(1f),
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = "Left to Budget",
                        style = MaterialTheme.typography.labelMedium,
                        color = accentColor.copy(alpha = 0.85f),
                        maxLines = 1,
                    )
                    Text(
                        text = MoneyFormat.formatCents(left),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                        color = accentColor,
                        maxLines = 1,
                    )
                    Text(
                        text = statusText,
                        style = MaterialTheme.typography.labelSmall,
                        color = accentColor.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        // Compact 3-stat strip: Income | Expenses | Savings
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
            shape = RoundedCornerShape(10.dp),
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.7f)),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                MiniStat("Income", budget.plannedIncomeCents, Modifier.weight(1f))
                MiniStat("Expenses", budget.plannedExpenseCents, Modifier.weight(1f))
                MiniStat("Savings", budget.plannedSavingsCents, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun MiniStat(label: String, cents: Long, modifier: Modifier = Modifier) {
    Column(modifier = modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = MoneyFormat.formatCents(cents),
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MetricModeToggle(
    selected: BudgetMetricMode,
    onSelect: (BudgetMetricMode) -> Unit,
) {
    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
        BudgetMetricMode.entries.forEachIndexed { index, mode ->
            SegmentedButton(
                selected = selected == mode,
                onClick = { onSelect(mode) },
                shape = SegmentedButtonDefaults.itemShape(
                    index = index,
                    count = BudgetMetricMode.entries.size,
                ),
                icon = {},
            ) {
                Text(mode.label, maxLines = 1)
            }
        }
    }
}

@Composable
private fun CategoryGroupCard(
    group: ComputedCategoryGroup,
    groupIndex: Int,
    groupCount: Int,
    metricMode: BudgetMetricMode,
    isCollapsed: Boolean,
    organizeMode: Boolean,
    canMoveItems: Boolean,
    onToggleCollapse: () -> Unit,
    onMoveGroupUp: () -> Unit,
    onMoveGroupDown: () -> Unit,
    onRenameGroup: () -> Unit,
    onDeleteGroup: () -> Unit,
    onAddItem: () -> Unit,
    onOpenItem: (ComputedLineItem) -> Unit,
    onQuickEditPlanned: (ComputedLineItem) -> Unit,
    onMoveItemUp: (Int) -> Unit,
    onMoveItemDown: (Int) -> Unit,
    onMoveItemToGroup: (ComputedLineItem) -> Unit,
    onEditItem: (ComputedLineItem) -> Unit,
    onDeleteItem: (ComputedLineItem) -> Unit,
) {
    val groupMetricCents = when (metricMode) {
        BudgetMetricMode.PLANNED -> group.plannedCents
        BudgetMetricMode.ACTUAL -> group.actualCents
        BudgetMetricMode.REMAINING -> group.remainingCents
    }
    val kindColor = when (group.entity.kind) {
        "income" -> MaterialTheme.colorScheme.primary
        "savings" -> MaterialTheme.colorScheme.secondary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Group Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = !organizeMode, onClick = onToggleCollapse)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!organizeMode) {
                    Icon(
                        imageVector = if (isCollapsed) Icons.Outlined.ExpandMore else Icons.Outlined.ExpandLess,
                        contentDescription = if (isCollapsed) "Expand" else "Collapse",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                }
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(kindColor),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    text = group.entity.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (organizeMode) {
                    IconButton(
                        onClick = onMoveGroupUp,
                        enabled = groupIndex > 0,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move group up", modifier = Modifier.size(18.dp))
                    }
                    IconButton(
                        onClick = onMoveGroupDown,
                        enabled = groupIndex < groupCount - 1,
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move group down", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onRenameGroup, modifier = Modifier.size(32.dp)) {
                        Icon(Icons.Outlined.Edit, contentDescription = "Rename group", modifier = Modifier.size(18.dp))
                    }
                    IconButton(onClick = onDeleteGroup, modifier = Modifier.size(32.dp)) {
                        Icon(
                            Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete group",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                } else {
                    Text(
                        text = MoneyFormat.formatCents(groupMetricCents),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (metricMode == BudgetMetricMode.REMAINING && groupMetricCents < 0L) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                    )
                }
            }

            AnimatedVisibility(visible = !isCollapsed) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    if (group.items.isEmpty()) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                        Text(
                            text = "No items yet",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        )
                    } else {
                        group.items.forEachIndexed { itemIdx, item ->
                            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                            LineItemRow(
                                item = item,
                                itemIndex = itemIdx,
                                itemCount = group.items.size,
                                metricMode = metricMode,
                                organizeMode = organizeMode,
                                canMoveToOtherGroup = canMoveItems,
                                onClick = { onOpenItem(item) },
                                onQuickEditPlanned = { onQuickEditPlanned(item) },
                                onMoveUp = { onMoveItemUp(itemIdx) },
                                onMoveDown = { onMoveItemDown(itemIdx) },
                                onMoveToGroup = { onMoveItemToGroup(item) },
                                onEdit = { onEditItem(item) },
                                onDelete = { onDeleteItem(item) },
                            )
                        }
                    }

                    if (organizeMode) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.45f))
                        TextButton(
                            onClick = onAddItem,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 8.dp),
                        ) {
                            Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Add Item")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LineItemRow(
    item: ComputedLineItem,
    itemIndex: Int,
    itemCount: Int,
    metricMode: BudgetMetricMode,
    organizeMode: Boolean,
    canMoveToOtherGroup: Boolean,
    onClick: () -> Unit,
    onQuickEditPlanned: () -> Unit,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onMoveToGroup: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    val activeCents = when (metricMode) {
        BudgetMetricMode.PLANNED -> item.entity.plannedCents
        BudgetMetricMode.ACTUAL -> item.actualCents
        BudgetMetricMode.REMAINING -> item.remainingCents
    }
    val isOver = item.groupKind != "income" && item.entity.plannedCents > 0L && item.actualCents > item.entity.plannedCents
    val progressFraction = computeProgressFraction(item.entity.plannedCents, item.actualCents)
    val barColor = when {
        isOver -> MaterialTheme.colorScheme.error
        item.groupKind == "income" -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(enabled = !organizeMode, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = item.entity.name,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = if (item.isArchived) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (item.entity.autoRemainder && !item.isArchived) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(
                            text = "Margin",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
                if (item.isArchived) {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = RoundedCornerShape(4.dp),
                    ) {
                        Text(
                            text = "Retired",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                        )
                    }
                }
            }
            // Subtle 3dp progress bar
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(3.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
            ) {
                if (progressFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(progressFraction)
                            .height(3.dp)
                            .clip(RoundedCornerShape(2.dp))
                            .background(barColor),
                    )
                }
            }
        }

        if (organizeMode) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = onMoveUp,
                    enabled = itemIndex > 0,
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move item up", modifier = Modifier.size(16.dp))
                }
                IconButton(
                    onClick = onMoveDown,
                    enabled = itemIndex < itemCount - 1,
                    modifier = Modifier.size(30.dp),
                ) {
                    Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move item down", modifier = Modifier.size(16.dp))
                }
                if (canMoveToOtherGroup) {
                    IconButton(onClick = onMoveToGroup, modifier = Modifier.size(30.dp)) {
                        Icon(Icons.AutoMirrored.Outlined.DriveFileMove, contentDescription = "Move to group", modifier = Modifier.size(16.dp))
                    }
                }
                IconButton(onClick = onEdit, modifier = Modifier.size(30.dp)) {
                    Icon(Icons.Outlined.Edit, contentDescription = "Edit item", modifier = Modifier.size(16.dp))
                }
                IconButton(onClick = onDelete, modifier = Modifier.size(30.dp)) {
                    Icon(
                        Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete item",
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }
        } else {
            val figureColor = when {
                metricMode == BudgetMetricMode.REMAINING && activeCents < 0L -> MaterialTheme.colorScheme.error
                metricMode == BudgetMetricMode.PLANNED -> MaterialTheme.colorScheme.primary
                else -> MaterialTheme.colorScheme.onSurface
            }
            val canQuickEdit = metricMode == BudgetMetricMode.PLANNED && !item.isArchived && !item.entity.autoRemainder
            val figureModifier = if (canQuickEdit) {
                Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f))
                    .clickable(onClick = onQuickEditPlanned)
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            } else {
                Modifier
            }
            Text(
                text = MoneyFormat.formatCents(activeCents),
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = figureColor,
                modifier = figureModifier,
            )
        }
    }
}

@Composable
private fun EmptyMonthState(
    activeMonth: YearMonthKey,
    allBudgets: List<BudgetEntity>,
    conflicts: List<com.tallyzero.app.core.db.PendingMutationEntity>,
    failedMutations: List<com.tallyzero.app.core.db.PendingMutationEntity>,
    onKeepServer: (String) -> Unit,
    onRetryMine: (String) -> Unit,
    onRetryFailed: (String) -> Unit,
    onDiscardFailed: (String) -> Unit,
    onCreateBlank: () -> Unit,
    onCopyPrevious: (BudgetEntity) -> Unit,
    onCopyOther: () -> Unit,
) {
    val prevMonthKey = activeMonth.previous()
    val prevBudget = allBudgets.firstOrNull { it.year == prevMonthKey.year && it.month == prevMonthKey.month }
        ?: allBudgets.firstOrNull { !(it.year == activeMonth.year && it.month == activeMonth.month) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (conflicts.isNotEmpty()) {
            item {
                BudgetConflictBanner(
                    conflicts = conflicts,
                    onKeepServer = onKeepServer,
                    onRetryMine = onRetryMine,
                )
            }
        }
        if (failedMutations.isNotEmpty()) {
            item {
                FailedMutationsBanner(
                    failed = failedMutations,
                    onRetry = onRetryFailed,
                    onDiscard = onDiscardFailed,
                )
            }
        }
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(
                    modifier = Modifier.padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        text = "No budget for ${activeMonth.displayLabel()}",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Start with default zero-based categories or copy your plan from a previous month.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    if (prevBudget != null) {
                        val srcLabel = YearMonthKey(prevBudget.year, prevBudget.month).displayLabel()
                        Button(
                            onClick = { onCopyPrevious(prevBudget) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Copy from $srcLabel")
                        }
                        OutlinedButton(
                            onClick = onCreateBlank,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Create Blank Budget")
                        }
                        if (allBudgets.size > 1) {
                            TextButton(
                                onClick = onCopyOther,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Copy from another month…")
                            }
                        }
                    } else {
                        Button(
                            onClick = onCreateBlank,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Create Blank Budget")
                        }
                    }
                }
            }
        }
    }
}

private fun computeProgressFraction(plannedCents: Long, actualCents: Long): Float {
    if (actualCents <= 0L) return 0f
    if (plannedCents <= 0L) return 1f
    val clamped = actualCents.coerceAtMost(plannedCents)
    // Pure integer ratio scaled to permille for UI bar width only (never used for money math).
    val permille = (clamped * 1000L) / plannedCents
    return (permille.toFloat() / 1000f).coerceIn(0f, 1f)
}

private data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)
