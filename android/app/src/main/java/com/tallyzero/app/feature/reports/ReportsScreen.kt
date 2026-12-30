package com.tallyzero.app.feature.reports

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.TableChart
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.core.ui.refundTealColor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReportsScreen(
    viewModel: ReportsViewModel,
    exportsRepository: ExportsRepository,
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(viewModel) {
        viewModel.effects.collect { effect ->
            when (effect) {
                is ReportsEffect.CopyToClipboard -> {
                    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    clipboard.setPrimaryClip(ClipData.newPlainText(effect.label, effect.text))
                    snackbarHostState.showSnackbar(effect.toastMessage)
                }
                is ReportsEffect.ShareFile -> {
                    try {
                        val uri = exportsRepository.uriForExportedFile(context, effect.exported.file)
                        val sendIntent = Intent(Intent.ACTION_SEND).apply {
                            type = effect.exported.mimeType
                            putExtra(Intent.EXTRA_STREAM, uri)
                            putExtra(Intent.EXTRA_SUBJECT, effect.exported.fileName)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(sendIntent, effect.chooserTitle))
                    } catch (e: Exception) {
                        snackbarHostState.showSnackbar(e.message ?: "Unable to share exported file")
                    }
                }
                is ReportsEffect.ShowMessage -> {
                    snackbarHostState.showSnackbar(effect.message)
                }
            }
        }
    }

    // Nested inside MainShellScreen's Scaffold, which already pads for the status bar,
    // the bottom NavigationBar and the system navigation bar. The default
    // contentWindowInsets would apply the system bar insets a second time, leaving a
    // solid band (as tall as the system navigation bar) that clips the report.
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
    ) { innerPadding ->
        PullToRefreshBox(
            isRefreshing = state.isRefreshing || state.syncStatus.isSyncing,
            onRefresh = viewModel::refresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                // Header with synced < Month Year > switcher
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Reports",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { viewModel.stepMonth(-1) }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowLeft,
                                contentDescription = "Previous month",
                            )
                        }
                        Text(
                            text = state.activeMonth.displayLabel(),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        IconButton(onClick = { viewModel.stepMonth(1) }) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                                contentDescription = "Next month",
                            )
                        }
                    }
                }

                // Month summary strip
                MonthSummaryStrip(summary = state.spendingSummary)

                // Spending by Category card
                SpendingByCategoryCard(
                    hasBudget = state.hasBudgetForMonth,
                    summary = state.spendingSummary,
                    mode = state.spendingMode,
                    onModeChange = viewModel::setSpendingMode,
                )

                // Month-over-Month trend card
                MonthOverMonthCard(trend = state.monthlyTrend)

                // Exports & AI Context card
                ExportsCard(
                    monthLabel = state.activeMonth.shortLabel(),
                    txScope = state.txExportScope,
                    busyExport = state.busyExport,
                    onTxScopeChange = viewModel::setTransactionsExportScope,
                    onCopyAi = viewModel::copyAiContext,
                    onShareAi = viewModel::shareAiContext,
                    onShareBudgetCsv = viewModel::shareBudgetCsv,
                    onShareTransactionsCsv = viewModel::shareTransactionsCsv,
                )

                Spacer(Modifier.height(16.dp))
            }
        }
    }
}

@Composable
private fun MonthSummaryStrip(summary: SpendingByCategorySummary) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            SummaryMetric(
                label = "Income",
                value = MoneyFormat.formatCents(summary.totalIncomeCents),
                valueColor = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            SummaryMetric(
                label = "Spent",
                value = MoneyFormat.formatCents(summary.totalSpentCents),
                valueColor = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.weight(1f),
            )
            SummaryMetric(
                label = "Net",
                value = if (summary.netCents > 0L) "+${MoneyFormat.formatCents(summary.netCents)}"
                else MoneyFormat.formatCents(summary.netCents),
                valueColor = if (summary.netCents >= 0L) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.error
                },
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun SummaryMetric(
    label: String,
    value: String,
    valueColor: Color,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
            color = valueColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun SpendingByCategoryCard(
    hasBudget: Boolean,
    summary: SpendingByCategorySummary,
    mode: SpendingReportMode,
    onModeChange: (SpendingReportMode) -> Unit,
) {
    val barPalette = listOf(
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.secondary,
        Color(0xFF0284C7),
        Color(0xFF7C3AED),
        Color(0xFFD97706),
        Color(0xFF059669),
        Color(0xFFDB2777),
        Color(0xFF475569),
    )
    val plannedMode = mode == SpendingReportMode.PLANNED
    val view = ReportsCalculations.viewForMode(summary, mode)

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Spending by Category",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (plannedMode && view.totalCents != 0L) {
                        Text(
                            text = "Planned " + MoneyFormat.formatCents(view.totalCents),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (!plannedMode && summary.totalSpentCents != 0L) {
                    Text(
                        text = MoneyFormat.formatCents(summary.totalSpentCents),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                    )
                }
                Spacer(Modifier.width(8.dp))
                SpendingModeToggle(selected = mode, onSelect = onModeChange)
            }

            // Actual: categories net-negative after refunds are still shown (with -$ amounts and 0% share).
            // Planned: categories with nothing planned (including Uncategorized) are hidden.
            val visibleCategories = if (plannedMode) {
                view.categories
            } else {
                view.categories.filter { it.actualCents != 0L }
            }
            if (!hasBudget) {
                Text(
                    text = "No budget exists for this month yet.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (visibleCategories.isEmpty()) {
                Text(
                    text = if (plannedMode) {
                        "Nothing is planned for this month."
                    } else {
                        "No spending transactions recorded for this month (transfers excluded)."
                    },
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val maxCategoryCents = visibleCategories
                    .maxOf { ReportsCalculations.categoryAmount(it, mode) }
                    .coerceAtLeast(1L)
                visibleCategories.forEachIndexed { idx, row ->
                    val amount = ReportsCalculations.categoryAmount(row, mode)
                    CategoryBarRow(
                        row = row,
                        mode = mode,
                        barColor = barPalette[idx % barPalette.size],
                        fraction = if (amount <= 0L) {
                            0f
                        } else {
                            (amount.toFloat() / maxCategoryCents.toFloat()).coerceIn(0.03f, 1f)
                        },
                    )
                }
            }
        }
    }
}

/** Compact Actual | Planned pill toggle sized to sit in the card header on narrow phones. */
@Composable
private fun SpendingModeToggle(
    selected: SpendingReportMode,
    onSelect: (SpendingReportMode) -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(BorderStroke(1.dp, MaterialTheme.colorScheme.outline), RoundedCornerShape(50))
            .padding(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        SpendingReportMode.entries.forEach { mode ->
            val active = mode == selected
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (active) MaterialTheme.colorScheme.surface else Color.Transparent)
                    .clickable { onSelect(mode) }
                    .padding(horizontal = 10.dp, vertical = 5.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = mode.label,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (active) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun CategoryBarRow(
    row: CategorySpendingRow,
    mode: SpendingReportMode,
    barColor: Color,
    fraction: Float,
) {
    var expanded by rememberSaveable(row.groupId) { mutableStateOf(false) }
    val plannedMode = mode == SpendingReportMode.PLANNED
    val visibleItems = if (plannedMode) row.items else row.items.filter { it.actualCents != 0L }
    val rowAmount = ReportsCalculations.categoryAmount(row, mode)
    val rowShare = ReportsCalculations.categoryShare(row, mode)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .clickable(enabled = visibleItems.isNotEmpty()) { expanded = !expanded }
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.weight(1f),
            ) {
                Box(
                    modifier = Modifier
                        .size(10.dp)
                        .clip(CircleShape)
                        .background(barColor),
                )
                Text(
                    text = row.groupName,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (visibleItems.isNotEmpty()) {
                    Icon(
                        imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = if (expanded) "Collapse" else "Expand",
                        modifier = Modifier.size(16.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            Text(
                text = "${MoneyFormat.formatCents(rowAmount)} · ${ReportsCalculations.formatSharePercent(rowShare)}",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = if (!plannedMode && row.actualCents < 0L) refundTealColor() else MaterialTheme.colorScheme.onSurface,
            )
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            if (fraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction.coerceIn(0f, 1f))
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(barColor),
                )
            }
        }

        if (expanded && visibleItems.isNotEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 18.dp, top = 4.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                visibleItems.forEach { item ->
                    val itemAmount = ReportsCalculations.lineItemAmount(item, mode)
                    val itemShare = ReportsCalculations.lineItemShare(item, mode)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = item.name,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "${MoneyFormat.formatCents(itemAmount)} (${ReportsCalculations.formatSharePercent(itemShare)})",
                            style = MaterialTheme.typography.bodySmall,
                            color = if (!plannedMode && item.actualCents < 0L) refundTealColor() else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthOverMonthCard(trend: List<MonthlyTrendPoint>) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Month-over-Month",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LegendDot(color = MaterialTheme.colorScheme.primary, label = "Income")
                    LegendDot(color = MaterialTheme.colorScheme.secondary, label = "Spent")
                }
            }

            if (trend.isEmpty()) {
                Text(
                    text = "Sync or create monthly budgets to see your month-over-month trend.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                val maxVal = trend.maxOf { maxOf(it.incomeCents, it.spendingCents, 0L) }.coerceAtLeast(1L)
                trend.forEachIndexed { index, point ->
                    if (index > 0) {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))
                    }
                    val incomeFraction = (point.incomeCents.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
                    val spentFraction = (point.spendingCents.toFloat() / maxVal.toFloat()).coerceIn(0f, 1f)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = point.shortLabel,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = "Net " + (if (point.netCents > 0L) "+${MoneyFormat.formatCents(point.netCents)}" else MoneyFormat.formatCents(point.netCents)),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = if (point.netCents >= 0L) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    MaterialTheme.colorScheme.error
                                },
                            )
                        }

                        TrendBarLine(
                            label = "In",
                            amount = MoneyFormat.formatCents(point.incomeCents),
                            fraction = incomeFraction,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        TrendBarLine(
                            label = "Out",
                            amount = MoneyFormat.formatCents(point.spendingCents),
                            fraction = spentFraction,
                            color = MaterialTheme.colorScheme.secondary,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LegendDot(color: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(color),
        )
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun TrendBarLine(
    label: String,
    amount: String,
    fraction: Float,
    color: Color,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.width(24.dp),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant),
        ) {
            if (fraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction.coerceAtLeast(0.03f))
                        .height(8.dp)
                        .clip(RoundedCornerShape(4.dp))
                        .background(color),
                )
            }
        }
        Text(
            text = amount,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun ExportsCard(
    monthLabel: String,
    txScope: TransactionsExportScope,
    busyExport: ExportAction?,
    onTxScopeChange: (TransactionsExportScope) -> Unit,
    onCopyAi: () -> Unit,
    onShareAi: () -> Unit,
    onShareBudgetCsv: () -> Unit,
    onShareTransactionsCsv: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(20.dp),
                )
                Text(
                    text = "Exports & AI Context",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            Text(
                text = "Export $monthLabel data directly from your TallyZero server to share via Android or paste into an AI assistant.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Button(
                onClick = onCopyAi,
                enabled = busyExport == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busyExport == ExportAction.COPY_AI) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        strokeWidth = 2.dp,
                        color = MaterialTheme.colorScheme.onPrimary,
                    )
                } else {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text("Copy for AI ($monthLabel)")
            }

            OutlinedButton(
                onClick = onShareAi,
                enabled = busyExport == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busyExport == ExportAction.SHARE_AI) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Outlined.Description, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text("Share AI Context (.md)")
            }

            OutlinedButton(
                onClick = onShareBudgetCsv,
                enabled = busyExport == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busyExport == ExportAction.SHARE_BUDGET_CSV) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Outlined.TableChart, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                Text("Share Budget CSV ($monthLabel)")
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f))

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TransactionsExportScope.entries.forEach { scope ->
                    FilterChip(
                        selected = txScope == scope,
                        onClick = { onTxScopeChange(scope) },
                        label = { Text(scope.label) },
                    )
                }
            }
            OutlinedButton(
                onClick = onShareTransactionsCsv,
                enabled = busyExport == null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (busyExport == ExportAction.SHARE_TRANSACTIONS_CSV) {
                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                } else {
                    Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(8.dp))
                val scopeLabel = if (txScope == TransactionsExportScope.SELECTED_MONTH) monthLabel else "All Months"
                Text("Share Transactions CSV ($scopeLabel)")
            }
        }
    }
}
