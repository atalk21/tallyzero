package com.tallyzero.app.feature.transactions

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.MerchantRuleEntity
import kotlinx.coroutines.launch
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.core.ui.MoneyTextField
import com.tallyzero.app.core.ui.refundTealColor
import com.tallyzero.app.core.ui.SearchableLineItemPickerDialog
import java.time.LocalDate

private data class EditableSplitRow(
    val id: Int,
    val lineItemId: String,
    val amountCents: Long,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransactionEditorDialog(
    existing: TransactionWithSplits?,
    targetMonth: YearMonthKey,
    lineItemOptions: List<BudgetLineItemOption>,
    merchantRules: List<MerchantRuleEntity> = emptyList(),
    availableBudgets: List<BudgetEntity> = emptyList(),
    loadLineItemsForBudget: (suspend (String) -> List<BudgetLineItemOption>)? = null,
    defaultLineItemId: String? = null,
    onDismiss: () -> Unit,
    onSave: (
        targetBudgetId: String,
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        totalCents: Long,
        isTransfer: Boolean,
        isPending: Boolean,
        splits: List<SplitDraft>,
        saveMerchantRule: Boolean,
        ruleGroupName: String?,
        ruleLineItemName: String?,
    ) -> Unit,
    onDelete: (() -> Unit)? = null,
) {
    val scope = rememberCoroutineScope()
    val originalBudgetId = existing?.transaction?.budgetId.orEmpty()
    var selectedBudgetId by remember { mutableStateOf(originalBudgetId) }
    var activeOptions by remember(lineItemOptions) { mutableStateOf(lineItemOptions) }
    var budgetMenuExpanded by remember { mutableStateOf(false) }
    val isEdit = existing != null
    val initialKind = existing?.transaction?.kind ?: "expense"
    var kind by remember { mutableStateOf(initialKind) }
    var totalCents by remember {
        mutableLongStateOf(existing?.transaction?.totalCents ?: 0L)
    }
    var dateText by remember {
        mutableStateOf(
            existing?.transaction?.occurredOn ?: targetMonth.defaultTransactionDateIso()
        )
    }
    var merchantText by remember { mutableStateOf(existing?.transaction?.merchant.orEmpty()) }
    var memoText by remember { mutableStateOf(existing?.transaction?.memo.orEmpty()) }
    var isTransfer by remember { mutableStateOf(existing?.transaction?.isTransfer ?: false) }
    var isPending by remember { mutableStateOf(existing?.transaction?.isPending ?: false) }
    var saveMerchantRule by remember { mutableStateOf(false) }
    var userPickedLineItemManually by remember { mutableStateOf(isEdit || defaultLineItemId != null) }
    var lastSplitManuallyEdited by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var pickerTargetRowIndex by remember { mutableStateOf<Int?>(null) }

    val groupKindById = remember(activeOptions) {
        activeOptions.associate { it.id to it.groupKind }
    }
    // Refunds and expenses can only be assigned to expense/savings items; income only to income items.
    val eligibleOptions = remember(activeOptions, kind) {
        activeOptions.filter { SplitValidator.isLineItemCompatible(kind, it.groupKind) }
    }

    val defaultOptionId = remember(activeOptions, kind, defaultLineItemId) {
        defaultLineItemId?.takeIf { id ->
            activeOptions.any { it.id == id && SplitValidator.isLineItemCompatible(kind, it.groupKind) }
        } ?: pickDefaultLineItemId(activeOptions, kind)
    }

    var nextRowId by remember { mutableIntStateOf(100) }
    var multiSplitMode by remember {
        mutableStateOf((existing?.splits?.size ?: 0) > 1)
    }

    val splitRows = remember {
        mutableStateListOf<EditableSplitRow>().apply {
            val initialSplits = existing?.splits.orEmpty()
            if (initialSplits.isNotEmpty()) {
                initialSplits.forEachIndexed { idx, s ->
                    add(
                        EditableSplitRow(
                            id = idx + 1,
                            lineItemId = s.lineItemId,
                            amountCents = s.amountCents,
                        )
                    )
                }
            } else {
                add(
                    EditableSplitRow(
                        id = 1,
                        lineItemId = defaultOptionId,
                        amountCents = 0L,
                    )
                )
            }
        }
    }

    fun applyAutoRebalance(newTotal: Long = totalCents) {
        if (!multiSplitMode || splitRows.isEmpty()) return
        val rebalanced = SplitValidator.rebalanceLastSplit(
            totalCents = newTotal,
            splits = splitRows.map { SplitDraft(it.lineItemId, it.amountCents) },
        )
        rebalanced.forEachIndexed { idx, draft ->
            if (idx < splitRows.size && splitRows[idx].amountCents != draft.amountCents) {
                splitRows[idx] = splitRows[idx].copy(amountCents = draft.amountCents)
            }
        }
    }

    // Live merchant rule auto-suggestion for new transactions
    val matchedRuleOption = remember(merchantText, merchantRules, eligibleOptions) {
        TransactionsRepository.matchMerchantRule(merchantText, merchantRules, eligibleOptions)
    }
    LaunchedEffect(matchedRuleOption) {
        if (!isEdit && !multiSplitMode && !userPickedLineItemManually && matchedRuleOption != null && splitRows.isNotEmpty()) {
            splitRows[0] = splitRows[0].copy(lineItemId = matchedRuleOption.id)
        }
    }

    val currentSplitDrafts = if (!multiSplitMode && splitRows.size == 1) {
        listOf(
            SplitDraft(
                lineItemId = splitRows[0].lineItemId,
                amountCents = totalCents,
            )
        )
    } else {
        splitRows.map { row ->
            SplitDraft(
                lineItemId = row.lineItemId,
                amountCents = row.amountCents,
            )
        }
    }

    val selectedSingleOption = remember(splitRows.firstOrNull()?.lineItemId, activeOptions) {
        val id = splitRows.firstOrNull()?.lineItemId
        activeOptions.firstOrNull { it.id == id }
    }

    val remainingCents = SplitValidator.remainingCents(totalCents, currentSplitDrafts)
    val validation = SplitValidator.validate(totalCents, currentSplitDrafts)
    val dateValid = remember(dateText) {
        Regex("""^\d{4}-\d{2}-\d{2}$""").matches(dateText.trim())
    }
    val kindError = SplitValidator.validateKind(
        txKind = kind,
        isTransfer = SplitValidator.effectiveIsTransfer(kind, isTransfer),
        splits = currentSplitDrafts,
        groupKindByLineItemId = groupKindById,
    )
    val canSave = validation is SplitValidationResult.Valid && dateValid &&
        activeOptions.isNotEmpty() && kindError == null

    // Searchable line item picker dialog
    pickerTargetRowIndex?.let { rowIdx ->
        val currentId = splitRows.getOrNull(rowIdx)?.lineItemId
        SearchableLineItemPickerDialog(
            title = if (multiSplitMode) "Select Split Line Item" else "Select Line Item",
            options = eligibleOptions,
            selectedId = currentId,
            onSelect = { opt ->
                if (opt != null && rowIdx in splitRows.indices) {
                    splitRows[rowIdx] = splitRows[rowIdx].copy(lineItemId = opt.id)
                    userPickedLineItemManually = true
                }
            },
            onDismiss = { pickerTargetRowIndex = null },
        )
    }

    if (confirmDelete && onDelete != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = false },
            title = { Text("Delete transaction?") },
            text = {
                Text(
                    "Remove ${existing?.transaction?.merchant?.takeIf { it.isNotBlank() } ?: "this transaction"} (" +
                        "${MoneyFormat.formatCents(existing?.transaction?.totalCents ?: 0L)})?"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        confirmDelete = false
                        onDelete()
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
                TextButton(onClick = { confirmDelete = false }) { Text("Cancel") }
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(if (isEdit) "Edit Transaction" else "Add Transaction")
                if (isEdit && onDelete != null) {
                    IconButton(onClick = { confirmDelete = true }) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete transaction",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 490.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (isEdit && availableBudgets.size > 1 && loadLineItemsForBudget != null) {
                    val selectedBudget = availableBudgets.firstOrNull { it.id == selectedBudgetId }
                    val selectedLabel = selectedBudget?.let {
                        YearMonthKey(it.year, it.month).displayLabel() +
                            if (it.id == originalBudgetId) " (current)" else ""
                    } ?: targetMonth.displayLabel()
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Budget Month",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Box {
                            Surface(
                                onClick = { budgetMenuExpanded = true },
                                shape = RoundedCornerShape(8.dp),
                                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                                color = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 12.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Text(
                                        text = selectedLabel,
                                        style = MaterialTheme.typography.bodyMedium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(
                                        imageVector = Icons.Outlined.ArrowDropDown,
                                        contentDescription = "Choose budget month",
                                    )
                                }
                            }
                            DropdownMenu(
                                expanded = budgetMenuExpanded,
                                onDismissRequest = { budgetMenuExpanded = false },
                            ) {
                                availableBudgets.forEach { b ->
                                    val label = YearMonthKey(b.year, b.month).displayLabel() +
                                        if (b.id == originalBudgetId) " (current)" else ""
                                    DropdownMenuItem(
                                        text = { Text(label) },
                                        onClick = {
                                            budgetMenuExpanded = false
                                            if (b.id != selectedBudgetId) {
                                                val prevOptionsById = activeOptions.associateBy { it.id }
                                                selectedBudgetId = b.id
                                                scope.launch {
                                                    val newOpts = loadLineItemsForBudget(b.id)
                                                    activeOptions = newOpts
                                                    val allowedKinds = if (kind == "income") setOf("income") else setOf("expense", "savings")
                                                    val eligible = newOpts.filter { it.groupKind in allowedKinds && !it.isArchived }
                                                    for (i in splitRows.indices) {
                                                        val prev = prevOptionsById[splitRows[i].lineItemId]
                                                        val mapped = matchTargetOptionId(
                                                            sourceLineName = prev?.name,
                                                            sourceGroupName = prev?.groupName,
                                                            eligible = eligible,
                                                            kind = kind,
                                                        )
                                                        splitRows[i] = splitRows[i].copy(lineItemId = mapped)
                                                    }
                                                }
                                            }
                                        },
                                    )
                                }
                            }
                        }
                        if (selectedBudgetId != originalBudgetId) {
                            Text(
                                text = "Keeps the real date ($dateText) and bank sync link while moving it into this month.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }

                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                    val kindChoices = listOf("expense" to "Expense", "income" to "Income", "refund" to "Refund")
                    kindChoices.forEachIndexed { idx, (value, label) ->
                        SegmentedButton(
                            selected = kind == value,
                            onClick = {
                                if (kind != value) {
                                    kind = value
                                    // A refund offsets spending; it is never a liquidity transfer.
                                    if (value == "refund") isTransfer = false
                                    // Clear any split row whose line item does not fit the new type.
                                    val cleared = SplitValidator.clearIncompatibleSelections(
                                        newKind = value,
                                        selectedLineItemIds = splitRows.map { it.lineItemId },
                                        groupKindByLineItemId = groupKindById,
                                    )
                                    cleared.forEachIndexed { i, id ->
                                        if (i < splitRows.size && splitRows[i].lineItemId != id) {
                                            splitRows[i] = splitRows[i].copy(lineItemId = id)
                                        }
                                    }
                                    if (!isEdit && splitRows.size == 1 &&
                                        (!userPickedLineItemManually || splitRows[0].lineItemId.isBlank())
                                    ) {
                                        splitRows[0] = splitRows[0].copy(
                                            lineItemId = pickDefaultLineItemId(activeOptions, value),
                                        )
                                    } else {
                                        for (i in splitRows.indices) {
                                            if (splitRows[i].lineItemId.isBlank() && !isEdit) {
                                                splitRows[i] = splitRows[i].copy(
                                                    lineItemId = pickDefaultLineItemId(activeOptions, value),
                                                )
                                            }
                                        }
                                    }
                                }
                            },
                            shape = SegmentedButtonDefaults.itemShape(idx, kindChoices.size),
                            icon = {},
                        ) {
                            Text(label)
                        }
                    }
                }

                if (kind == "refund") {
                    Text(
                        text = "Assign to the expense or savings item being refunded. Reduces spent and adds back to checking without counting as income.",
                        style = MaterialTheme.typography.bodySmall,
                        color = refundTealColor(),
                    )
                }

                MoneyTextField(
                    cents = totalCents,
                    onCentsChange = { next ->
                        totalCents = next
                        if (multiSplitMode) {
                            lastSplitManuallyEdited = false
                            applyAutoRebalance(next)
                        }
                    },
                    label = "Total Amount",
                    clearOnFocus = isEdit,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = merchantText,
                    onValueChange = { merchantText = it },
                    label = { Text("Merchant") },
                    singleLine = true,
                    supportingText = if (!isEdit && matchedRuleOption != null) {
                        {
                            Text(
                                "Rule matched: ${matchedRuleOption.groupName} · ${matchedRuleOption.name}",
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = dateText,
                    onValueChange = { dateText = it },
                    label = { Text("Date (YYYY-MM-DD)") },
                    singleLine = true,
                    isError = !dateValid,
                    supportingText = if (!dateValid) {
                        { Text("Use YYYY-MM-DD format") }
                    } else null,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = memoText,
                    onValueChange = { memoText = it },
                    label = { Text("Memo (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                HorizontalDivider()

                if (!multiSplitMode && splitRows.isNotEmpty()) {
                    val row = splitRows[0]
                    LineItemPickerField(
                        label = "Line Item",
                        selectedOption = activeOptions.firstOrNull { it.id == row.lineItemId },
                        fallbackLabel = existing?.splits?.firstOrNull()?.lineItemNameSnapshot,
                        onClick = { pickerTargetRowIndex = 0 },
                    )

                    if (merchantText.trim().isNotEmpty() && selectedSingleOption != null && !isTransfer) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { saveMerchantRule = !saveMerchantRule },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(
                                checked = saveMerchantRule,
                                onCheckedChange = { saveMerchantRule = it },
                            )
                            Text(
                                text = "Always categorize future '${merchantText.trim()}' here",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            multiSplitMode = true
                            lastSplitManuallyEdited = false
                            if (splitRows.size == 1) {
                                val firstHalf = totalCents / 2L
                                val secondHalf = totalCents - firstHalf
                                splitRows[0] = splitRows[0].copy(amountCents = firstHalf)
                                splitRows.add(
                                    EditableSplitRow(
                                        id = nextRowId++,
                                        lineItemId = defaultOptionId,
                                        amountCents = secondHalf,
                                    )
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Split Across Line Items")
                    }
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Splits (last row auto-fills remainder)",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = when {
                                remainingCents == 0L -> "Balanced"
                                remainingCents > 0L -> "Left: ${MoneyFormat.formatCents(remainingCents)}"
                                else -> "Over: ${MoneyFormat.formatCents(-remainingCents)}"
                            },
                            style = MaterialTheme.typography.labelMedium,
                            color = if (remainingCents == 0L) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                    }

                    splitRows.forEachIndexed { index, row ->
                        val isLastRow = index == splitRows.lastIndex
                        Column(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                LineItemPickerField(
                                    label = "Split ${index + 1}",
                                    selectedOption = activeOptions.firstOrNull { it.id == row.lineItemId },
                                    fallbackLabel = existing?.splits?.getOrNull(index)?.lineItemNameSnapshot,
                                    onClick = { pickerTargetRowIndex = index },
                                    modifier = Modifier.weight(1f),
                                )
                                if (splitRows.size > 1) {
                                    IconButton(
                                        onClick = {
                                            splitRows.removeAt(index)
                                            if (splitRows.size == 1) {
                                                multiSplitMode = false
                                                splitRows[0] = splitRows[0].copy(amountCents = totalCents)
                                            } else {
                                                lastSplitManuallyEdited = false
                                                applyAutoRebalance(totalCents)
                                            }
                                        },
                                        modifier = Modifier.size(32.dp),
                                    ) {
                                        Icon(Icons.Outlined.Close, contentDescription = "Remove split")
                                    }
                                }
                            }
                            MoneyTextField(
                                cents = row.amountCents,
                                onCentsChange = { next ->
                                    splitRows[index] = row.copy(amountCents = next)
                                    if (isLastRow) {
                                        lastSplitManuallyEdited = true
                                    } else {
                                        lastSplitManuallyEdited = false
                                        applyAutoRebalance(totalCents)
                                    }
                                },
                                label = if (isLastRow) "Amount (Auto-remainder)" else "Amount",
                                clearOnFocus = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    }

                    OutlinedButton(
                        onClick = {
                            lastSplitManuallyEdited = false
                            splitRows.add(
                                EditableSplitRow(
                                    id = nextRowId++,
                                    lineItemId = defaultOptionId,
                                    amountCents = 0L,
                                )
                            )
                            applyAutoRebalance(totalCents)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.size(4.dp))
                        Text("Add Split Row")
                    }
                }

                HorizontalDivider()

                if (kind != "refund") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Transfer", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = isTransfer, onCheckedChange = { isTransfer = it })
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Pending", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = isPending, onCheckedChange = { isPending = it })
                }

                if (kindError != null && currentSplitDrafts.any { it.lineItemId.isNotBlank() }) {
                    Text(
                        text = kindError,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                if (validation is SplitValidationResult.Invalid && totalCents > 0L) {
                    Text(
                        text = validation.reason,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = canSave,
                onClick = {
                    val ruleOpt = if (!multiSplitMode && saveMerchantRule) selectedSingleOption else null
                    onSave(
                        selectedBudgetId,
                        kind,
                        dateText.trim(),
                        merchantText.trim().ifBlank { null },
                        memoText.trim().ifBlank { null },
                        totalCents,
                        SplitValidator.effectiveIsTransfer(kind, isTransfer),
                        isPending,
                        currentSplitDrafts,
                        ruleOpt != null,
                        ruleOpt?.groupName,
                        ruleOpt?.name,
                    )
                },
            ) {
                Text(if (isEdit) "Save" else "Add")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun LineItemPickerField(
    label: String,
    selectedOption: BudgetLineItemOption?,
    fallbackLabel: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val display = selectedOption?.let { "${it.groupName} · ${it.name}" }
        ?: fallbackLabel?.let { "$it (Retired)" }
        ?: "Select line item..."

    Surface(
        shape = RoundedCornerShape(8.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        color = MaterialTheme.colorScheme.surface,
        modifier = modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = display,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.Outlined.ArrowDropDown,
                contentDescription = "Choose line item",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

private fun pickDefaultLineItemId(
    options: List<BudgetLineItemOption>,
    kind: String,
): String {
    val preferred = options.firstOrNull { opt ->
        if (kind == "income") opt.groupKind == "income" else opt.groupKind != "income"
    }
    return preferred?.id ?: options.firstOrNull()?.id.orEmpty()
}

private fun YearMonthKey.defaultTransactionDateIso(): String {
    val today = LocalDate.now()
    return if (today.year == year && today.monthValue == month) {
        today.toString()
    } else {
        LocalDate.of(year, month, 1).toString()
    }
}

private fun matchTargetOptionId(
    sourceLineName: String?,
    sourceGroupName: String?,
    eligible: List<BudgetLineItemOption>,
    kind: String,
): String {
    if (eligible.isEmpty()) return ""
    val wantedLine = sourceLineName?.trim()?.lowercase().orEmpty()
    val wantedGroup = sourceGroupName?.trim()?.lowercase().orEmpty()
    if (wantedGroup.isNotEmpty() && wantedLine.isNotEmpty()) {
        eligible.firstOrNull {
            it.groupName.trim().lowercase() == wantedGroup &&
                it.name.trim().lowercase() == wantedLine
        }?.let { return it.id }
    }
    if (wantedLine.isNotEmpty()) {
        eligible.firstOrNull {
            it.name.trim().lowercase() == wantedLine
        }?.let { return it.id }
    }
    val fallbacks = if (kind == "income") listOf("unassigned income", "other income") else listOf("uncategorized")
    for (fb in fallbacks) {
        eligible.firstOrNull { it.name.trim().lowercase() == fb }?.let { return it.id }
    }
    return eligible.first().id
}
