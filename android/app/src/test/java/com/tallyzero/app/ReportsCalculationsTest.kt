package com.tallyzero.app

import com.tallyzero.app.core.config.YearMonthKey
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.feature.reports.ReportsCalculations
import com.tallyzero.app.feature.reports.SpendingReportMode
import org.junit.Assert.assertEquals
import org.junit.Test

class ReportsCalculationsTest {

    @Test
    fun spendingByCategory_excludesTransfersAndSoftDeletes_andComputesExactShares() {
        val groups = listOf(
            CategoryGroupEntity(id = "g-inc", budgetId = "b1", name = "Income", kind = "income", sortOrder = 0),
            CategoryGroupEntity(id = "g-house", budgetId = "b1", name = "Housing", kind = "expense", sortOrder = 1),
            CategoryGroupEntity(id = "g-food", budgetId = "b1", name = "Food", kind = "expense", sortOrder = 2),
            CategoryGroupEntity(id = "g-del", budgetId = "b1", name = "Old", kind = "expense", sortOrder = 3, deletedAt = "2026-12-01T00:00:00Z"),
        )
        val items = listOf(
            LineItemEntity(id = "i-pay", budgetId = "b1", groupId = "g-inc", name = "Paycheck", plannedCents = 500_000L),
            LineItemEntity(id = "i-rent", budgetId = "b1", groupId = "g-house", name = "Rent", plannedCents = 150_000L),
            LineItemEntity(id = "i-groc", budgetId = "b1", groupId = "g-food", name = "Groceries", plannedCents = 60_000L),
            LineItemEntity(id = "i-dine", budgetId = "b1", groupId = "g-food", name = "Dining", plannedCents = 20_000L),
        )
        val txs = listOf(
            // Income: $5,000.00
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t1", budgetId = "b1", kind = "income", occurredOn = "2026-12-01", totalCents = 500_000L),
                splits = listOf(TransactionSplitEntity(id = "s1", transactionId = "t1", lineItemId = "i-pay", amountCents = 500_000L)),
            ),
            // Housing Rent: $1,500.00 (75%)
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t2", budgetId = "b1", kind = "expense", occurredOn = "2026-12-02", totalCents = 150_000L),
                splits = listOf(TransactionSplitEntity(id = "s2", transactionId = "t2", lineItemId = "i-rent", amountCents = 150_000L)),
            ),
            // Food split: $400.00 Groceries + $100.00 Dining = $500.00 (25%)
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t3", budgetId = "b1", kind = "expense", occurredOn = "2026-12-05", totalCents = 50_000L),
                splits = listOf(
                    TransactionSplitEntity(id = "s3", transactionId = "t3", lineItemId = "i-groc", amountCents = 40_000L),
                    TransactionSplitEntity(id = "s4", transactionId = "t3", lineItemId = "i-dine", amountCents = 10_000L),
                ),
            ),
            // Liquidity transfer — must be excluded from both spending and income
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t4", budgetId = "b1", kind = "expense", occurredOn = "2026-12-06", totalCents = 99_900L, isTransfer = true),
                splits = listOf(TransactionSplitEntity(id = "s5", transactionId = "t4", lineItemId = "i-rent", amountCents = 99_900L)),
            ),
            // Soft-deleted expense — must be excluded
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t5", budgetId = "b1", kind = "expense", occurredOn = "2026-12-07", totalCents = 77_700L, deletedAt = "2026-12-08T00:00:00Z"),
                splits = listOf(TransactionSplitEntity(id = "s6", transactionId = "t5", lineItemId = "i-groc", amountCents = 77_700L)),
            ),
        )

        val summary = ReportsCalculations.computeSpendingByCategory(groups, items, txs)

        assertEquals(500_000L, summary.totalIncomeCents)
        assertEquals(200_000L, summary.totalSpentCents)
        assertEquals(300_000L, summary.netCents)
        assertEquals(2, summary.categories.size)

        val housing = summary.categories[0]
        assertEquals("Housing", housing.groupName)
        assertEquals(150_000L, housing.actualCents)
        assertEquals(7500, housing.shareBps)
        assertEquals("75%", ReportsCalculations.formatSharePercent(housing.shareBps))

        val food = summary.categories[1]
        assertEquals("Food", food.groupName)
        assertEquals(50_000L, food.actualCents)
        assertEquals(2500, food.shareBps)
        assertEquals(2, food.items.size)
        assertEquals("Groceries", food.items[0].name)
        assertEquals(40_000L, food.items[0].actualCents)
        assertEquals(2000, food.items[0].shareBps)
    }

    @Test
    fun monthlyTrend_ordersChronologically_limitsToSix_andExcludesTransfers() {
        val budgets = (6..12).map { m ->
            BudgetEntity(id = "b-$m", year = 2026, month = m)
        } + BudgetEntity(id = "b-del", year = 2026, month = 5, deletedAt = "2026-06-01T00:00:00Z")

        val txs = listOf(
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t-jul-in", budgetId = "b-7", kind = "income", occurredOn = "2026-07-01", totalCents = 400_000L),
                splits = emptyList(),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t-jul-out", budgetId = "b-7", kind = "expense", occurredOn = "2026-07-10", totalCents = 320_000L),
                splits = emptyList(),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t-jul-xfer", budgetId = "b-7", kind = "expense", occurredOn = "2026-07-11", totalCents = 50_000L, isTransfer = true),
                splits = emptyList(),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t-dec-in", budgetId = "b-12", kind = "income", occurredOn = "2026-12-01", totalCents = 500_000L),
                splits = emptyList(),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t-dec-out", budgetId = "b-12", kind = "expense", occurredOn = "2026-12-15", totalCents = 550_000L),
                splits = emptyList(),
            ),
        )

        val trend = ReportsCalculations.computeMonthlyTrend(
            budgets = budgets,
            allTransactions = txs,
            anchorMonth = YearMonthKey(2026, 12),
            maxMonths = 6,
        )

        assertEquals(6, trend.size)
        // Chronological: July (7) through December (12)
        assertEquals(7, trend.first().month)
        assertEquals(12, trend.last().month)

        assertEquals(400_000L, trend.first().incomeCents)
        assertEquals(320_000L, trend.first().spendingCents)
        assertEquals(80_000L, trend.first().netCents)

        assertEquals(500_000L, trend.last().incomeCents)
        assertEquals(550_000L, trend.last().spendingCents)
        assertEquals(-50_000L, trend.last().netCents)
    }
    private fun plannedFixture(): com.tallyzero.app.feature.reports.SpendingByCategorySummary {
        val groups = listOf(
            CategoryGroupEntity(id = "g-house", budgetId = "b1", name = "Housing", kind = "expense", sortOrder = 0),
            CategoryGroupEntity(id = "g-food", budgetId = "b1", name = "Food", kind = "expense", sortOrder = 1),
            CategoryGroupEntity(id = "g-save", budgetId = "b1", name = "Savings", kind = "savings", sortOrder = 2),
            CategoryGroupEntity(id = "g-fun", budgetId = "b1", name = "Fun", kind = "expense", sortOrder = 3),
        )
        val items = listOf(
            LineItemEntity(id = "i-rent", budgetId = "b1", groupId = "g-house", name = "Rent", plannedCents = 150_000L),
            LineItemEntity(id = "i-groc", budgetId = "b1", groupId = "g-food", name = "Groceries", plannedCents = 60_000L),
            LineItemEntity(id = "i-dine", budgetId = "b1", groupId = "g-food", name = "Dining", plannedCents = 20_000L),
            LineItemEntity(id = "i-snack", budgetId = "b1", groupId = "g-food", name = "Snacks", plannedCents = 0L),
            LineItemEntity(id = "i-ef", budgetId = "b1", groupId = "g-save", name = "Emergency", plannedCents = 270_000L),
            LineItemEntity(id = "i-fun", budgetId = "b1", groupId = "g-fun", name = "Movies", plannedCents = 0L),
        )
        val txs = listOf(
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t1", budgetId = "b1", kind = "expense", occurredOn = "2026-12-02", totalCents = 150_000L),
                splits = listOf(TransactionSplitEntity(id = "s1", transactionId = "t1", lineItemId = "i-rent", amountCents = 150_000L)),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t2", budgetId = "b1", kind = "expense", occurredOn = "2026-12-05", totalCents = 25_000L),
                splits = listOf(TransactionSplitEntity(id = "s2", transactionId = "t2", lineItemId = "i-groc", amountCents = 25_000L)),
            ),
            // Unplanned "Fun" spending keeps a 0-planned category visible in Actual mode only.
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t3", budgetId = "b1", kind = "expense", occurredOn = "2026-12-06", totalCents = 10_000L),
                splits = listOf(TransactionSplitEntity(id = "s3", transactionId = "t3", lineItemId = "i-fun", amountCents = 10_000L)),
            ),
        )
        return ReportsCalculations.computeSpendingByCategory(groups, items, txs)
    }

    @Test
    fun spendingByCategory_actualMode_keepsExistingOrderAndShares() {
        val summary = plannedFixture()
        val view = ReportsCalculations.viewForMode(summary, SpendingReportMode.ACTUAL)
        assertEquals(185_000L, view.totalCents)
        assertEquals(summary.categories, view.categories)
        assertEquals(listOf("Housing", "Food", "Fun", "Savings"), view.categories.map { it.groupName })
    }

    @Test
    fun spendingByCategory_plannedMode_sortsByPlanned_filtersZeroPlanned_andComputesPlannedShares() {
        val summary = plannedFixture()
        val view = ReportsCalculations.viewForMode(summary, SpendingReportMode.PLANNED)
        assertEquals(SpendingReportMode.PLANNED, view.mode)
        assertEquals(500_000L, view.totalCents)
        assertEquals(listOf("Savings", "Housing", "Food"), view.categories.map { it.groupName })
        assertEquals(listOf(270_000L, 150_000L, 80_000L), view.categories.map { it.plannedCents })
        assertEquals(listOf(5400, 3000, 1600), view.categories.map { it.plannedShareBps })

        val food = view.categories[2]
        assertEquals(listOf("Groceries", "Dining"), food.items.map { it.name })
        assertEquals(listOf(1200, 400), food.items.map { it.plannedShareBps })
        assertEquals(80_000L, ReportsCalculations.categoryAmount(food, SpendingReportMode.PLANNED))
        assertEquals(25_000L, ReportsCalculations.categoryAmount(food, SpendingReportMode.ACTUAL))
        assertEquals(1600, ReportsCalculations.categoryShare(food, SpendingReportMode.PLANNED))
    }

    @Test
    fun spendingByCategory_plannedMode_isEmptyWhenNothingIsPlanned() {
        val groups = listOf(
            CategoryGroupEntity(id = "g-food", budgetId = "b1", name = "Food", kind = "expense", sortOrder = 0),
        )
        val items = listOf(
            LineItemEntity(id = "i-groc", budgetId = "b1", groupId = "g-food", name = "Groceries", plannedCents = 0L),
        )
        val txs = listOf(
            TransactionWithSplits(
                transaction = TransactionEntity(id = "t1", budgetId = "b1", kind = "expense", occurredOn = "2026-12-02", totalCents = 1_000L),
                splits = listOf(TransactionSplitEntity(id = "s1", transactionId = "t1", lineItemId = "i-groc", amountCents = 1_000L)),
            ),
        )
        val summary = ReportsCalculations.computeSpendingByCategory(groups, items, txs)
        assertEquals(1, ReportsCalculations.viewForMode(summary, SpendingReportMode.ACTUAL).categories.size)
        val planned = ReportsCalculations.viewForMode(summary, SpendingReportMode.PLANNED)
        assertEquals(0, planned.categories.size)
        assertEquals(0L, planned.totalCents)
    }
}
