package com.tallyzero.app.feature.budget

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import androidx.compose.runtime.mutableLongStateOf
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.core.ui.MoneyTextField
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

@Composable
fun StartingBalanceDialog(
    budget: ComputedBudget,
    simpleFinAvailableCents: Long?,
    onDismiss: () -> Unit,
    onSave: (Long) -> Unit,
) {
    var startingCents by remember(budget.budget.id, budget.budget.startingCheckingBalanceCents) {
        mutableLongStateOf(budget.budget.startingCheckingBalanceCents)
    }
    val previewChecking = startingCents + budget.actualIncomeCents - budget.actualSpentCents + budget.netTransfersCents

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Checking Starting Balance") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Set the checking balance at the start of this month. Checking Balance updates automatically as transactions are recorded.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MoneyTextField(
                    cents = startingCents,
                    onCentsChange = { startingCents = it },
                    label = "Starting Balance",
                    allowNegative = true,
                    clearOnFocus = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Resulting Checking Balance: ${MoneyFormat.formatCents(previewChecking)}",
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (simpleFinAvailableCents != null) {
                    val matchedStarting = simpleFinAvailableCents -
                        budget.actualIncomeCents +
                        budget.actualSpentCents -
                        budget.netTransfersCents
                    OutlinedButton(
                        onClick = { onSave(matchedStarting) },
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            "Match Bank Available (${MoneyFormat.formatCents(simpleFinAvailableCents)})",
                            maxLines = 1,
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(startingCents) }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun QuickPlannedAmountDialog(
    itemName: String,
    currentPlannedCents: Long,
    onDismiss: () -> Unit,
    onSave: (Long) -> Unit,
) {
    var plannedCents by remember(currentPlannedCents) {
        mutableLongStateOf(currentPlannedCents)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(itemName) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MoneyTextField(
                    cents = plannedCents,
                    onCentsChange = { plannedCents = it },
                    label = "Planned Amount",
                    clearOnFocus = true,
                    onCommit = { onSave(it) },
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Tap to enter digits directly (auto decimal). Leave blank to keep ${MoneyFormat.formatCents(currentPlannedCents)}.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(plannedCents) }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun GroupEditorDialog(
    existing: CategoryGroupEntity?,
    onDismiss: () -> Unit,
    onSave: (name: String, kind: String) -> Unit,
) {
    var name by remember(existing?.id) { mutableStateOf(existing?.name ?: "") }
    var kind by remember(existing?.id) { mutableStateOf(existing?.kind ?: "expense") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Add Category Group" else "Rename Group") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        error = null
                    },
                    label = { Text("Group Name") },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { msg -> { Text(msg) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (existing == null) {
                    Text(
                        text = "Group Type",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("income" to "Income", "expense" to "Expense", "savings" to "Savings").forEach { (value, label) ->
                            FilterChip(
                                selected = kind == value,
                                onClick = { kind = value },
                                label = { Text(label) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    if (name.trim().isEmpty()) {
                        error = "Enter a group name"
                    } else {
                        onSave(name.trim(), kind)
                    }
                },
            ) {
                Text(if (existing == null) "Add" else "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun LineItemEditorDialog(
    groupName: String,
    groupKind: String = "expense",
    existing: LineItemEntity?,
    onDismiss: () -> Unit,
    onSave: (
        name: String,
        plannedCents: Long,
        isSinkingFund: Boolean,
        sinkingTargetCents: Long?,
        dueDay: Int?,
        autoRemainder: Boolean,
    ) -> Unit,
) {
    var name by remember(existing?.id) { mutableStateOf(existing?.name ?: "") }
    var plannedCents by remember(existing?.id) { mutableLongStateOf(existing?.plannedCents ?: 0L) }
    var autoRemainder by remember(existing?.id) { mutableStateOf(existing?.autoRemainder ?: false) }
    var isSinkingFund by remember(existing?.id) { mutableStateOf(existing?.isSinkingFund ?: false) }
    var targetCents by remember(existing?.id) { mutableLongStateOf(existing?.sinkingTargetCents ?: 0L) }
    var hasTarget by remember(existing?.id) { mutableStateOf((existing?.sinkingTargetCents ?: 0L) > 0L) }
    var dueDayText by remember(existing?.id) { mutableStateOf(existing?.dueDay?.toString() ?: "") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) "Add Item to $groupName" else "Edit Item") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = {
                        name = it
                        error = null
                    },
                    label = { Text("Item Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                MoneyTextField(
                    cents = plannedCents,
                    onCentsChange = { plannedCents = it; error = null },
                    label = if (autoRemainder) "Planned (Auto-filled from Margin)" else "Planned Amount",
                    clearOnFocus = true,
                    enabled = !autoRemainder,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (groupKind != "income") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Auto-fill remaining margin", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Sets planned amount to all Left to Budget margin automatically.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Switch(checked = autoRemainder, onCheckedChange = { autoRemainder = it })
                    }
                }
                OutlinedTextField(
                    value = dueDayText,
                    onValueChange = {
                        dueDayText = it.filter { ch -> ch.isDigit() }.take(2)
                        error = null
                    },
                    label = { Text("Due Day (optional, 1-31)") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Sinking Fund", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = isSinkingFund, onCheckedChange = { isSinkingFund = it })
                }
                if (isSinkingFund) {
                    MoneyTextField(
                        cents = targetCents,
                        onCentsChange = {
                            targetCents = it
                            hasTarget = it > 0L
                            error = null
                        },
                        label = "Sinking Target (optional)",
                        clearOnFocus = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (error != null) {
                    Text(
                        text = error!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmedName = name.trim()
                    val dueDay = dueDayText.takeIf { it.isNotBlank() }?.toIntOrNull()
                    val target = if (isSinkingFund && hasTarget && targetCents > 0L) targetCents else null
                    when {
                        trimmedName.isEmpty() -> error = "Enter an item name"
                        dueDay != null && dueDay !in 1..31 -> error = "Due day must be between 1 and 31"
                        else -> onSave(trimmedName, plannedCents, isSinkingFund, target, dueDay, autoRemainder)
                    }
                },
            ) {
                Text(if (existing == null) "Add" else "Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun MoveLineItemDialog(
    item: LineItemEntity,
    targetGroups: List<CategoryGroupEntity>,
    onDismiss: () -> Unit,
    onSelectGroup: (String) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Move \"${item.name}\"") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Choose another group of the same type:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(4.dp))
                targetGroups.forEach { group ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectGroup(group.id) }
                            .padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(
                            selected = group.id == item.groupId,
                            onClick = { onSelectGroup(group.id) },
                        )
                        Text(
                            text = group.name,
                            style = MaterialTheme.typography.bodyLarge,
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun CopyBudgetDialog(
    targetMonth: YearMonthKey,
    availableSources: List<BudgetEntity>,
    overwrite: Boolean,
    onDismiss: () -> Unit,
    onSelectSource: (sourceYear: Int, sourceMonth: Int, periodStartDate: String?) -> Unit,
) {
    val defaultStart = String.format(java.util.Locale.US, "%04d-%02d-01", targetMonth.year, targetMonth.month)
    var periodStartText by remember { mutableStateOf("") }
    var periodStartError by remember { mutableStateOf<String?>(null) }
    var showCalendarPicker by remember { mutableStateOf(false) }

    if (showCalendarPicker) {
        PeriodStartCalendarDialog(
            initialIsoDate = periodStartText,
            fallbackYear = targetMonth.year,
            fallbackMonth = targetMonth.month,
            onDismiss = { showCalendarPicker = false },
            onSelectIsoDate = { picked ->
                periodStartText = picked
                periodStartError = null
                showCalendarPicker = false
            },
        )
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                if (overwrite) {
                    "Overwrite ${targetMonth.displayLabel()}"
                } else {
                    "Copy Into ${targetMonth.displayLabel()}"
                }
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (overwrite) {
                    Text(
                        text = "This replaces ${targetMonth.displayLabel()}'s categories and planned amounts with a copy of the selected month.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                } else {
                    Text(
                        text = "Select a month to copy categories and planned amounts from:",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (availableSources.isEmpty()) {
                    Text(
                        text = "No other months exist yet to copy from.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    OutlinedTextField(
                        value = periodStartText,
                        onValueChange = {
                            periodStartText = it
                            periodStartError = null
                        },
                        label = { Text("Start date (optional, YYYY-MM-DD)") },
                        placeholder = { Text(defaultStart) },
                        singleLine = true,
                        isError = periodStartError != null,
                        supportingText = periodStartError?.let { msg -> { Text(msg) } },
                        trailingIcon = {
                            IconButton(onClick = { showCalendarPicker = true }) {
                                Icon(
                                    imageVector = Icons.Outlined.CalendarMonth,
                                    contentDescription = "Pick start date from calendar",
                                )
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    availableSources.take(12).forEach { src ->
                        val label = YearMonthKey(src.year, src.month).displayLabel()
                        OutlinedButton(
                            onClick = {
                                val trimmed = periodStartText.trim()
                                if (trimmed.isNotEmpty() && !ISO_DATE_REGEX.matches(trimmed)) {
                                    periodStartError = "Use YYYY-MM-DD format"
                                } else {
                                    onSelectSource(src.year, src.month, trimmed.ifEmpty { null })
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(label)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun ConfirmActionDialog(
    title: String,
    body: String,
    confirmLabel: String,
    destructive: Boolean = false,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(body, style = MaterialTheme.typography.bodyMedium) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = if (destructive) {
                    ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                    )
                } else {
                    ButtonDefaults.buttonColors()
                },
            ) {
                Text(confirmLabel)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
fun AddItemTransactionDialog(
    itemName: String,
    defaultKind: String,
    defaultDateIso: String,
    onDismiss: () -> Unit,
    onSave: (
        kind: String,
        occurredOn: String,
        merchant: String?,
        memo: String?,
        amountCents: Long,
        isTransfer: Boolean,
        isPending: Boolean,
    ) -> Unit,
) {
    var kind by remember(defaultKind) { mutableStateOf(if (defaultKind == "income") "income" else "expense") }
    var dateText by remember(defaultDateIso) { mutableStateOf(defaultDateIso) }
    var merchant by remember { mutableStateOf("") }
    var amountText by remember { mutableStateOf("") }
    var memo by remember { mutableStateOf("") }
    var isTransfer by remember { mutableStateOf(false) }
    var isPending by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add to $itemName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(
                        selected = kind == "expense",
                        onClick = { kind = "expense" },
                        label = { Text("Expense") },
                    )
                    FilterChip(
                        selected = kind == "income",
                        onClick = { kind = "income" },
                        label = { Text("Income") },
                    )
                }
                OutlinedTextField(
                    value = amountText,
                    onValueChange = {
                        amountText = it
                        error = null
                    },
                    label = { Text("Amount") },
                    prefix = { Text("$") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = merchant,
                    onValueChange = { merchant = it },
                    label = { Text("Merchant / Payee") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = dateText,
                    onValueChange = {
                        dateText = it
                        error = null
                    },
                    label = { Text("Date (YYYY-MM-DD)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = memo,
                    onValueChange = { memo = it },
                    label = { Text("Memo (optional)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Pending", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = isPending, onCheckedChange = { isPending = it })
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Liquidity Transfer", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = isTransfer, onCheckedChange = { isTransfer = it })
                }
                if (error != null) {
                    Text(
                        text = error!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val cents = MoneyFormat.parseDollarsToCents(amountText)
                    val dateOk = Regex("""^\d{4}-\d{2}-\d{2}$""").matches(dateText.trim())
                    when {
                        cents == null || cents <= 0L -> error = "Enter an amount greater than $0.00"
                        !dateOk -> error = "Use YYYY-MM-DD date format"
                        else -> onSave(
                            kind,
                            dateText.trim(),
                            merchant.trim().takeIf { it.isNotEmpty() },
                            memo.trim().takeIf { it.isNotEmpty() },
                            cents,
                            isTransfer,
                            isPending,
                        )
                    }
                },
            ) {
                Text("Add")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

private val ISO_DATE_REGEX = Regex("^\\d{4}-\\d{2}-\\d{2}$")
private val SHORT_MONTH_NAMES = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

/**
 * Convert an ISO date string (or fallback YYYY-MM-01) to UTC midnight epoch millis for Material 3 DatePicker.
 * Material 3 DatePicker operates strictly in UTC midnight millis, so using ZoneOffset.UTC prevents
 * off-by-one-day shifts in negative-offset timezones such as America/Denver.
 */
fun isoDateToUtcPickerMillis(isoDate: String?, fallbackYear: Int, fallbackMonth: Int): Long {
    val parsed = isoDate?.trim()?.takeIf { it.isNotEmpty() }?.let {
        runCatching { LocalDate.parse(it) }.getOrNull()
    }
    val date = parsed ?: LocalDate.of(fallbackYear, fallbackMonth, 1)
    return date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}

/** Convert Material 3 DatePicker UTC midnight epoch millis back to an ISO YYYY-MM-DD date string. */
fun utcPickerMillisToIsoDate(millis: Long): String =
    Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate().toString()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PeriodStartCalendarDialog(
    initialIsoDate: String?,
    fallbackYear: Int,
    fallbackMonth: Int,
    onDismiss: () -> Unit,
    onSelectIsoDate: (String) -> Unit,
) {
    val pickerState = rememberDatePickerState(
        initialSelectedDateMillis = isoDateToUtcPickerMillis(
            isoDate = initialIsoDate,
            fallbackYear = fallbackYear,
            fallbackMonth = fallbackMonth,
        )
    )
    DatePickerDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = {
                    val millis = pickerState.selectedDateMillis
                    if (millis != null) {
                        onSelectIsoDate(utcPickerMillisToIsoDate(millis))
                    } else {
                        onDismiss()
                    }
                },
            ) {
                Text("OK")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    ) {
        DatePicker(state = pickerState)
    }
}

fun formatPeriodStartPill(year: Int, month: Int, periodStartDate: String?): String? {
    val clean = periodStartDate?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val defaultStart = String.format(java.util.Locale.US, "%04d-%02d-01", year, month)
    if (clean == defaultStart) return null
    val parts = clean.split("-")
    if (parts.size != 3) return null
    val m = parts[1].toIntOrNull() ?: return null
    val d = parts[2].toIntOrNull() ?: return null
    val mon = SHORT_MONTH_NAMES.getOrNull(m - 1) ?: return null
    return "Starts $mon $d"
}

@Composable
fun PeriodStartDateDialog(
    budget: BudgetEntity,
    onDismiss: () -> Unit,
    onSave: (String?) -> Unit,
) {
    val defaultStart = String.format(java.util.Locale.US, "%04d-%02d-01", budget.year, budget.month)
    var dateText by remember { mutableStateOf(budget.periodStartDate.orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }
    var showCalendarPicker by remember { mutableStateOf(false) }

    if (showCalendarPicker) {
        PeriodStartCalendarDialog(
            initialIsoDate = dateText,
            fallbackYear = budget.year,
            fallbackMonth = budget.month,
            onDismiss = { showCalendarPicker = false },
            onSelectIsoDate = { picked ->
                dateText = picked
                error = null
                showCalendarPicker = false
            },
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${YearMonthKey(budget.year, budget.month).displayLabel()} Start Date") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Optional. Leave blank to start on the 1st ($defaultStart). New SimpleFIN imports on or after this date route into this month automatically.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = dateText,
                    onValueChange = {
                        dateText = it
                        error = null
                    },
                    label = { Text("Start date (YYYY-MM-DD)") },
                    placeholder = { Text(defaultStart) },
                    singleLine = true,
                    isError = error != null,
                    supportingText = error?.let { msg -> { Text(msg) } },
                    trailingIcon = {
                        IconButton(onClick = { showCalendarPicker = true }) {
                            Icon(
                                imageVector = Icons.Outlined.CalendarMonth,
                                contentDescription = "Pick start date from calendar",
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (!budget.periodStartDate.isNullOrBlank()) {
                    TextButton(
                        onClick = { onSave(null) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Reset to 1st of month ($defaultStart)")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val trimmed = dateText.trim()
                    if (trimmed.isNotEmpty() && !ISO_DATE_REGEX.matches(trimmed)) {
                        error = "Use YYYY-MM-DD format (for example $defaultStart)"
                    } else {
                        onSave(trimmed.ifEmpty { null })
                    }
                },
            ) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}
