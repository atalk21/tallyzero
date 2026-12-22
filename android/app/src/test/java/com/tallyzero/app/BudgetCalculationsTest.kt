package com.tallyzero.app

import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.feature.budget.BudgetCalculations
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetCalculationsTest {

    private val budget = BudgetEntity(
        id = "b1",
        year = 2026,
        month = 12,
        startingCheckingBalanceCents = 100_000L, // $1,000.00
    )

    private val incomeGroup = CategoryGroupEntity(id = "g-inc", budgetId = "b1", name = "Income", kind = "income", sortOrder = 0)
    private val expenseGroup = CategoryGroupEntity(id = "g-exp", budgetId = "b1", name = "Living", kind = "expense", sortOrder = 1)
    private val savingsGroup = CategoryGroupEntity(id = "g-sav", budgetId = "b1", name = "Savings", kind = "savings", sortOrder = 2)

    @Test
    fun computeBudget_zeroBasedLeftToBudgetAndCheckingBalanceWithTransfersAndSplits() {
        val items = listOf(
            LineItemEntity(id = "li-pay", budgetId = "b1", groupId = "g-inc", name = "Paycheck", plannedCents = 500_000L, sortOrder = 0),
            LineItemEntity(id = "li-groc", budgetId = "b1", groupId = "g-exp", name = "Groceries", plannedCents = 250_000L, sortOrder = 0),
            LineItemEntity(id = "li-gas", budgetId = "b1", groupId = "g-exp", name = "Gas", plannedCents = 150_000L, sortOrder = 1),
            LineItemEntity(
                id = "li-car",
                budgetId = "b1",
                groupId = "g-sav",
                name = "Car Fund",
                plannedCents = 100_000L,
                isSinkingFund = true,
                sinkingCarryoverCents = 50_000L,
                sortOrder = 0,
            ),
        )

        // Transactions:
        // 1. Paycheck income: $5,000.00
        // 2. Split expense (Costco): $120.00 Groceries + $30.00 Gas = $150.00 (pending!)
        // 3. Transfer out (savings sweep): $200.00 (must affect checking, NOT line item actuals)
        // 4. Transfer in (refund from savings): $50.00
        // 5. Soft-deleted expense: must be completely ignored
        val txs = listOf(
            TransactionWithSplits(
                transaction = TransactionEntity(
                    id = "t1", budgetId = "b1", kind = "income", occurredOn = "2026-12-01",
                    merchant = "Employer", totalCents = 500_000L, isTransfer = false, isPending = false,
                ),
                splits = listOf(TransactionSplitEntity("s1", "t1", "li-pay", 500_000L)),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(
                    id = "t2", budgetId = "b1", kind = "expense", occurredOn = "2026-12-05",
                    merchant = "Costco", totalCents = 15_000L, isTransfer = false, isPending = true,
                ),
                splits = listOf(
                    TransactionSplitEntity("s2a", "t2", "li-groc", 12_000L, memo = "Food"),
                    TransactionSplitEntity("s2b", "t2", "li-gas", 3_000L, memo = "Fuel"),
                ),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(
                    id = "t3", budgetId = "b1", kind = "expense", occurredOn = "2026-12-06",
                    merchant = "Transfer to HYSA", totalCents = 20_000L, isTransfer = true, isPending = false,
                ),
                splits = listOf(TransactionSplitEntity("s3", "t3", "li-car", 20_000L)),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(
                    id = "t4", budgetId = "b1", kind = "income", occurredOn = "2026-12-07",
                    merchant = "Transfer from HYSA", totalCents = 5_000L, isTransfer = true, isPending = false,
                ),
                splits = listOf(TransactionSplitEntity("s4", "t4", "li-car", 5_000L)),
            ),
            TransactionWithSplits(
                transaction = TransactionEntity(
                    id = "t5", budgetId = "b1", kind = "expense", occurredOn = "2026-12-08",
                    merchant = "Deleted", totalCents = 99_999L, deletedAt = "2026-12-08T12:00:00Z",
                ),
                splits = listOf(TransactionSplitEntity("s5", "t5", "li-groc", 99_999L)),
            ),
        )

        val computed = BudgetCalculations.computeBudget(
            budget = budget,
            groups = listOf(incomeGroup, expenseGroup, savingsGroup),
            lineItems = items,
            transactions = txs,
        )

        // Zero-based planned totals: 500,000 - (400,000 + 100,000) = 0
        assertEquals(500_000L, computed.plannedIncomeCents)
        assertEquals(400_000L, computed.plannedExpenseCents)
        assertEquals(100_000L, computed.plannedSavingsCents)
        assertEquals(0L, computed.leftToBudgetCents)
        assertEquals("zeroed", computed.status)

        // Checking balance = 100,000 + 500,000 - 15,000 + (5,000 - 20,000) = 570,000
        assertEquals(500_000L, computed.actualIncomeCents)
        assertEquals(15_000L, computed.actualSpentCents)
        assertEquals(5_000L, computed.transferInCents)
        assertEquals(20_000L, computed.transferOutCents)
        assertEquals(-15_000L, computed.netTransfersCents)
        assertEquals(570_000L, computed.checkingBalanceCents)
        assertEquals(4, computed.transactionCount)

        // Line item actuals & remaining
        val groceries = computed.groups[1].items.first { it.entity.id == "li-groc" }
        assertEquals(12_000L, groceries.actualCents)
        assertEquals(238_000L, groceries.remainingCents)

        val gas = computed.groups[1].items.first { it.entity.id == "li-gas" }
        assertEquals(3_000L, gas.actualCents)
        assertEquals(147_000L, gas.remainingCents)

        // Car Fund: transfers excluded from actuals, sinkingAvailable = 50,000 + 100,000 - 0 = 150,000
        val carFund = computed.groups[2].items.first { it.entity.id == "li-car" }
        assertEquals(0L, carFund.actualCents)
        assertEquals(100_000L, carFund.remainingCents)
        assertEquals(150_000L, carFund.sinkingAvailableCents)

        // Split-aware item transaction rows for Groceries
        val groceryRows = BudgetCalculations.transactionsForLineItem("li-groc", txs)
        assertEquals(1, groceryRows.size)
        assertEquals(12_000L, groceryRows[0].splitAmountCents)
        assertTrue(groceryRows[0].isSplitTransaction)
        assertTrue(groceryRows[0].transaction.isPending)
        assertFalse(groceryRows[0].transaction.isTransfer)
    }

    @Test
    fun computeBudget_detectsUnassignedAndOverAllocatedStatuses() {
        val itemsUnassigned = listOf(
            LineItemEntity(id = "i1", budgetId = "b1", groupId = "g-inc", name = "Pay", plannedCents = 100_000L),
            LineItemEntity(id = "i2", budgetId = "b1", groupId = "g-exp", name = "Rent", plannedCents = 60_000L),
        )
        val unassigned = BudgetCalculations.computeBudget(budget, listOf(incomeGroup, expenseGroup), itemsUnassigned, emptyList())
        assertEquals(40_000L, unassigned.leftToBudgetCents)
        assertEquals("unassigned", unassigned.status)

        val itemsOver = listOf(
            LineItemEntity(id = "i1", budgetId = "b1", groupId = "g-inc", name = "Pay", plannedCents = 100_000L),
            LineItemEntity(id = "i2", budgetId = "b1", groupId = "g-exp", name = "Rent", plannedCents = 120_000L),
        )
        val over = BudgetCalculations.computeBudget(budget, listOf(incomeGroup, expenseGroup), itemsOver, emptyList())
        assertEquals(-20_000L, over.leftToBudgetCents)
        assertEquals("over_allocated", over.status)
    }
}
