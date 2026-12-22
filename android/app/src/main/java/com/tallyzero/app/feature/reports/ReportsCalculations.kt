package com.tallyzero.app.feature.reports

import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TransactionWithSplits

data class LineItemSpendingRow(
    val lineItemId: String,
    val name: String,
    val actualCents: Long,
    val plannedCents: Long,
    /** Percentage share of total monthly spending in basis points (0..10000). */
    val shareBps: Int,
)

data class CategorySpendingRow(
    val groupId: String,
    val groupName: String,
    val kind: String,
    val actualCents: Long,
    val plannedCents: Long,
    /** Percentage share of total monthly spending in basis points (0..10000). */
    val shareBps: Int,
    val items: List<LineItemSpendingRow>,
)

data class SpendingByCategorySummary(
    val totalIncomeCents: Long,
    val totalSpentCents: Long,
    val netCents: Long,
    val categories: List<CategorySpendingRow>,
)

data class MonthlyTrendPoint(
    val budgetId: String,
    val year: Int,
    val month: Int,
    val label: String,
    val shortLabel: String,
    val incomeCents: Long,
    val spendingCents: Long,
    val netCents: Long,
)

/**
 * Pure integer-cent report calculations.
 * Excludes soft-deleted records and liquidity transfers (isTransfer == true).
 * Floating-point types are never used for money.
 */
object ReportsCalculations {

    /**
     * Computes integer basis points (0..10000) for part / total with round-half-up.
     * Returns 0 when total <= 0 or part <= 0.
     */
    fun shareBasisPoints(partCents: Long, totalCents: Long): Int {
        if (totalCents <= 0L || partCents <= 0L) return 0
        val bps = (partCents * 10_000L + (totalCents / 2L)) / totalCents
        return bps.coerceIn(0L, 10_000L).toInt()
    }

    /**
     * Formats integer basis points (e.g. 3450 -> "34.5%", 10000 -> "100%", 0 -> "0%").
     */
    fun formatSharePercent(shareBps: Int): String {
        val clamped = shareBps.coerceIn(0, 10_000)
        val whole = clamped / 100
        val tenth = (clamped % 100) / 10
        return if (tenth == 0 || whole == 100) "$whole%" else "$whole.$tenth%"
    }

    fun computeSpendingByCategory(
        groups: List<CategoryGroupEntity>,
        lineItems: List<LineItemEntity>,
        transactions: List<TransactionWithSplits>,
    ): SpendingByCategorySummary {
        val liveGroups = groups.filter { it.deletedAt == null }
        val liveItems = lineItems.filter { it.deletedAt == null }
        val liveNonTransferTxs = transactions.filter {
            it.transaction.deletedAt == null && !it.transaction.isTransfer
        }

        var totalIncomeCents = 0L
        var totalSpentCents = 0L
        val spentByLineItem = mutableMapOf<String, Long>()

        for (txWithSplits in liveNonTransferTxs) {
            val tx = txWithSplits.transaction
            when (tx.kind) {
                "income" -> totalIncomeCents += tx.totalCents
                "expense", "refund" -> {
                    // Refunds are negative expenses: they reduce net spending and line-item actuals.
                    val sign = if (tx.kind == "refund") -1L else 1L
                    totalSpentCents += sign * tx.totalCents
                    for (split in txWithSplits.splits) {
                        val lineId = split.lineItemId
                        spentByLineItem[lineId] = (spentByLineItem[lineId] ?: 0L) + sign * split.amountCents
                    }
                }
            }
        }

        val itemsByGroup = liveItems.groupBy { it.groupId }
        val spendingGroups = liveGroups
            .filter { it.kind != "income" }
            .mapNotNull { group ->
                val groupItems = itemsByGroup[group.id].orEmpty()
                val itemRows = groupItems.map { item ->
                    val actual = spentByLineItem[item.id] ?: 0L
                    LineItemSpendingRow(
                        lineItemId = item.id,
                        name = item.name,
                        actualCents = actual,
                        plannedCents = item.plannedCents,
                        shareBps = 0,
                    )
                }.sortedWith(
                    compareByDescending<LineItemSpendingRow> { it.actualCents }
                        .thenBy { it.name.lowercase() }
                )

                val groupActual = itemRows.sumOf { it.actualCents }
                val groupPlanned = itemRows.sumOf { it.plannedCents }

                if (groupActual == 0L && groupPlanned == 0L) {
                    null
                } else {
                    CategorySpendingRow(
                        groupId = group.id,
                        groupName = group.name,
                        kind = group.kind,
                        actualCents = groupActual,
                        plannedCents = groupPlanned,
                        shareBps = 0,
                        items = itemRows,
                    )
                }
            }
            .sortedWith(
                compareByDescending<CategorySpendingRow> { it.actualCents }
                    .thenBy { it.groupName.lowercase() }
            )

        // Include any uncategorized / orphaned expense spending not mapped to a live non-income line item
        val assignedSpent = spendingGroups.sumOf { it.actualCents }
        val uncategorizedSpent = (totalSpentCents - assignedSpent).coerceAtLeast(0L)
        val finalCategories = if (uncategorizedSpent > 0L) {
            (spendingGroups + CategorySpendingRow(
                groupId = "__uncategorized__",
                groupName = "Uncategorized",
                kind = "expense",
                actualCents = uncategorizedSpent,
                plannedCents = 0L,
                shareBps = 0,
                items = emptyList(),
            )).sortedWith(
                compareByDescending<CategorySpendingRow> { it.actualCents }
                    .thenBy { it.groupName.lowercase() }
            )
        } else {
            spendingGroups
        }

        val withShares = assignShares(finalCategories, totalSpentCents)

        return SpendingByCategorySummary(
            totalIncomeCents = totalIncomeCents,
            totalSpentCents = totalSpentCents,
            netCents = totalIncomeCents - totalSpentCents,
            categories = withShares,
        )
    }

    /**
     * Assigns category and line-item shares. When every amount is non-negative, each share is
     * computed independently against [totalSpentCents] (unchanged behaviour). When refunds push
     * any category or line item negative, shares follow the backend rule: negative amounts get a
     * 0 share and the positive amounts share 100% among themselves.
     */
    private fun assignShares(
        categories: List<CategorySpendingRow>,
        totalSpentCents: Long,
    ): List<CategorySpendingRow> {
        val anyNegative = categories.any { c -> c.actualCents < 0L || c.items.any { it.actualCents < 0L } }
        if (!anyNegative) {
            return categories.map { c ->
                c.copy(
                    shareBps = shareBasisPoints(c.actualCents, totalSpentCents),
                    items = c.items.map { it.copy(shareBps = shareBasisPoints(it.actualCents, totalSpentCents)) },
                )
            }
        }
        val positiveGroupTotal = categories.sumOf { maxOf(it.actualCents, 0L) }
        val positiveLineTotal = categories.sumOf { c -> c.items.sumOf { maxOf(it.actualCents, 0L) } }
        return categories.map { c ->
            c.copy(
                shareBps = shareBasisPoints(maxOf(c.actualCents, 0L), positiveGroupTotal),
                items = c.items.map { it.copy(shareBps = shareBasisPoints(maxOf(it.actualCents, 0L), positiveLineTotal)) },
            )
        }
    }

    /**
     * Computes chronological month-over-month income, spending, and net trend
     * across up to [maxMonths] cached live budgets.
     */
    fun computeMonthlyTrend(
        budgets: List<BudgetEntity>,
        allTransactions: List<TransactionWithSplits>,
        anchorMonth: YearMonthKey? = null,
        maxMonths: Int = 6,
    ): List<MonthlyTrendPoint> {
        val liveBudgets = budgets.filter { it.deletedAt == null }
        if (liveBudgets.isEmpty()) return emptyList()

        val sortedAsc = liveBudgets.sortedWith(compareBy<BudgetEntity>({ it.year }, { it.month }))
        val filtered = if (anchorMonth != null) {
            val upToAnchor = sortedAsc.filter {
                it.year < anchorMonth.year || (it.year == anchorMonth.year && it.month <= anchorMonth.month)
            }
            if (upToAnchor.isNotEmpty()) upToAnchor else sortedAsc
        } else {
            sortedAsc
        }

        val selected = filtered.takeLast(maxMonths.coerceAtLeast(1))
        val selectedIds = selected.mapTo(mutableSetOf()) { it.id }

        val incomeByBudget = mutableMapOf<String, Long>()
        val spentByBudget = mutableMapOf<String, Long>()

        for (txWithSplits in allTransactions) {
            val tx = txWithSplits.transaction
            if (tx.deletedAt != null || tx.isTransfer || tx.budgetId !in selectedIds) continue
            when (tx.kind) {
                "income" -> incomeByBudget[tx.budgetId] = (incomeByBudget[tx.budgetId] ?: 0L) + tx.totalCents
                "expense" -> spentByBudget[tx.budgetId] = (spentByBudget[tx.budgetId] ?: 0L) + tx.totalCents
                "refund" -> spentByBudget[tx.budgetId] = (spentByBudget[tx.budgetId] ?: 0L) - tx.totalCents
            }
        }

        return selected.map { budget ->
            val key = YearMonthKey(budget.year, budget.month)
            val income = incomeByBudget[budget.id] ?: 0L
            val spent = spentByBudget[budget.id] ?: 0L
            MonthlyTrendPoint(
                budgetId = budget.id,
                year = budget.year,
                month = budget.month,
                label = key.displayLabel(),
                shortLabel = key.shortLabel(),
                incomeCents = income,
                spendingCents = spent,
                netCents = income - spent,
            )
        }
    }
}
