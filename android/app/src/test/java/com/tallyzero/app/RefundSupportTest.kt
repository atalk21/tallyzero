package com.tallyzero.app

import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.TransactionCreateRequestDto
import com.tallyzero.app.core.network.TransactionDto
import com.tallyzero.app.core.sync.SyncMappers
import com.tallyzero.app.feature.budget.BudgetCalculations
import com.tallyzero.app.feature.reports.ReportsCalculations
import com.tallyzero.app.feature.transactions.SplitDraft
import com.tallyzero.app.feature.transactions.SplitValidator
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RefundSupportTest {

    private val budget = BudgetEntity(
        id = "b1",
        year = 2026,
        month = 12,
        startingCheckingBalanceCents = 100_000L,
    )
    private val groups = listOf(
        CategoryGroupEntity(id = "g-inc", budgetId = "b1", name = "Income", kind = "income", sortOrder = 0),
        CategoryGroupEntity(id = "g-shop", budgetId = "b1", name = "Shopping", kind = "expense", sortOrder = 1),
        CategoryGroupEntity(id = "g-food", budgetId = "b1", name = "Food", kind = "expense", sortOrder = 2),
        CategoryGroupEntity(id = "g-sav", budgetId = "b1", name = "Savings", kind = "savings", sortOrder = 3),
    )
    private val items = listOf(
        LineItemEntity(id = "li-pay", budgetId = "b1", groupId = "g-inc", name = "Paycheck", plannedCents = 500_000L),
        LineItemEntity(id = "li-clothes", budgetId = "b1", groupId = "g-shop", name = "Clothes", plannedCents = 20_000L),
        LineItemEntity(id = "li-groc", budgetId = "b1", groupId = "g-food", name = "Groceries", plannedCents = 60_000L),
        LineItemEntity(
            id = "li-car",
            budgetId = "b1",
            groupId = "g-sav",
            name = "Car Insurance",
            plannedCents = 10_000L,
            isSinkingFund = true,
            sinkingCarryoverCents = 5_000L,
        ),
    )

    private fun tx(
        id: String,
        kind: String,
        total: Long,
        vararg splits: Pair<String, Long>,
        transfer: Boolean = false,
        deletedAt: String? = null,
    ) = TransactionWithSplits(
        transaction = TransactionEntity(
            id = id,
            budgetId = "b1",
            kind = kind,
            occurredOn = "2026-12-10",
            totalCents = total,
            isTransfer = transfer,
            deletedAt = deletedAt,
        ),
        splits = splits.mapIndexed { i, (li, amt) ->
            TransactionSplitEntity(id = "$id-s$i", transactionId = id, lineItemId = li, amountCents = amt)
        },
    )

    @Test
    fun refund_reducesLineItemSpent_increasesRemainingAndSinkingAvailable() {
        val txs = listOf(
            tx("t1", "expense", 15_000L, "li-clothes" to 15_000L),
            tx("t2", "refund", 4_000L, "li-clothes" to 4_000L),
            tx("t3", "expense", 6_000L, "li-car" to 6_000L),
            tx("t4", "refund", 1_500L, "li-car" to 1_500L),
            // Deleted refunds are ignored
            tx("t5", "refund", 9_999L, "li-clothes" to 9_999L, deletedAt = "2026-12-11T00:00:00Z"),
        )
        val computed = BudgetCalculations.computeBudget(budget, groups, items, txs)
        val all = computed.groups.flatMap { it.items }.associateBy { it.entity.id }

        val clothes = all.getValue("li-clothes")
        assertEquals(11_000L, clothes.actualCents)
        assertEquals(9_000L, clothes.remainingCents)

        val car = all.getValue("li-car")
        assertEquals(4_500L, car.actualCents)
        // 5,000 carryover + 10,000 planned - 4,500 net actual
        assertEquals(10_500L, car.sinkingAvailableCents)
    }

    @Test
    fun refund_splitAcrossItems_subtractsEachSplit() {
        val txs = listOf(
            tx("t1", "expense", 10_000L, "li-clothes" to 6_000L, "li-groc" to 4_000L),
            tx("t2", "refund", 3_000L, "li-clothes" to 1_000L, "li-groc" to 2_000L),
        )
        val all = BudgetCalculations.computeBudget(budget, groups, items, txs)
            .groups.flatMap { it.items }.associateBy { it.entity.id }
        assertEquals(5_000L, all.getValue("li-clothes").actualCents)
        assertEquals(2_000L, all.getValue("li-groc").actualCents)
    }

    @Test
    fun refund_neverCountsAsIncome_andRaisesCheckingBalance() {
        val base = listOf(
            tx("t1", "income", 300_000L, "li-pay" to 300_000L),
            tx("t2", "expense", 50_000L, "li-groc" to 50_000L),
        )
        val without = BudgetCalculations.computeBudget(budget, groups, items, base)
        val with = BudgetCalculations.computeBudget(
            budget, groups, items, base + tx("t3", "refund", 12_500L, "li-groc" to 12_500L),
        )

        assertEquals(300_000L, with.actualIncomeCents)
        assertEquals(without.actualIncomeCents, with.actualIncomeCents)
        assertEquals(50_000L, without.actualSpentCents)
        assertEquals(37_500L, with.actualSpentCents)
        assertEquals(without.checkingBalanceCents + 12_500L, with.checkingBalanceCents)
        // starting 100,000 + income 300,000 - spent 37,500
        assertEquals(362_500L, with.checkingBalanceCents)
        // Left to budget is planned-only and unaffected by refunds
        assertEquals(without.leftToBudgetCents, with.leftToBudgetCents)
    }

    @Test
    fun reports_spendingByCategory_isNetOfRefunds_andNegativeCategoryShowsZeroShare() {
        val txs = listOf(
            tx("t1", "income", 300_000L, "li-pay" to 300_000L),
            tx("t2", "expense", 30_000L, "li-groc" to 30_000L),
            tx("t3", "expense", 2_000L, "li-clothes" to 2_000L),
            tx("t4", "refund", 7_000L, "li-clothes" to 7_000L),
            tx("t5", "expense", 10_000L, "li-car" to 10_000L),
        )
        val summary = ReportsCalculations.computeSpendingByCategory(groups, items, txs)
        assertEquals(300_000L, summary.totalIncomeCents)
        // 30,000 + 2,000 - 7,000 + 10,000
        assertEquals(35_000L, summary.totalSpentCents)
        assertEquals(265_000L, summary.netCents)

        val byName = summary.categories.associateBy { it.groupName }
        val shopping = byName.getValue("Shopping")
        assertEquals(-5_000L, shopping.actualCents)
        assertEquals(0, shopping.shareBps)
        assertEquals(0, shopping.items.single().shareBps)
        assertEquals("-$50.00", MoneyFormat.formatCents(shopping.actualCents))

        // Positive categories share 100% between themselves: Food 30,000 + Savings 10,000
        assertEquals(7_500, byName.getValue("Food").shareBps)
        assertEquals(2_500, byName.getValue("Savings").shareBps)
        assertFalse(summary.categories.any { it.groupName == "Income" })
    }

    @Test
    fun reports_monthlyTrend_netsRefundsOutOfSpending() {
        val txs = listOf(
            tx("t1", "income", 300_000L, "li-pay" to 300_000L),
            tx("t2", "expense", 80_000L, "li-groc" to 80_000L),
            tx("t3", "refund", 5_000L, "li-groc" to 5_000L),
            tx("t4", "refund", 1_000L, "li-groc" to 1_000L, transfer = true),
        )
        val trend = ReportsCalculations.computeMonthlyTrend(listOf(budget), txs)
        assertEquals(1, trend.size)
        assertEquals(300_000L, trend[0].incomeCents)
        assertEquals(75_000L, trend[0].spendingCents)
        assertEquals(225_000L, trend[0].netCents)
    }

    @Test
    fun validation_refundsOnlyTargetExpenseOrSavingsItems_andNeverTransfers() {
        val kinds = mapOf(
            "li-pay" to "income",
            "li-clothes" to "expense",
            "li-car" to "savings",
        )
        assertNull(SplitValidator.validateKind("refund", false, listOf(SplitDraft("li-clothes", 100L)), kinds))
        assertNull(SplitValidator.validateKind("refund", false, listOf(SplitDraft("li-car", 100L)), kinds))

        val incomeTarget = SplitValidator.validateKind("refund", false, listOf(SplitDraft("li-pay", 100L)), kinds)
        assertNotNull(incomeTarget)
        assertTrue(incomeTarget!!.contains("refund"))

        assertNotNull(SplitValidator.validateKind("refund", true, listOf(SplitDraft("li-clothes", 100L)), kinds))
        assertNotNull(SplitValidator.validateKind("expense", false, listOf(SplitDraft("li-pay", 100L)), kinds))
        assertNotNull(SplitValidator.validateKind("income", false, listOf(SplitDraft("li-clothes", 100L)), kinds))
        assertNotNull(SplitValidator.validateKind("gift", false, listOf(SplitDraft("li-clothes", 100L)), kinds))

        assertTrue(SplitValidator.isLineItemCompatible("refund", "expense"))
        assertTrue(SplitValidator.isLineItemCompatible("refund", "savings"))
        assertFalse(SplitValidator.isLineItemCompatible("refund", "income"))

        assertFalse(SplitValidator.effectiveIsTransfer("refund", true))
        assertTrue(SplitValidator.effectiveIsTransfer("expense", true))
    }

    @Test
    fun kindSwitching_clearsIncompatibleSplitSelections() {
        val kinds = mapOf(
            "li-pay" to "income",
            "li-clothes" to "expense",
            "li-car" to "savings",
        )
        // Expense -> Income: expense/savings rows cleared, retired/unknown kept
        assertEquals(
            listOf("", "", "li-pay", "li-retired"),
            SplitValidator.clearIncompatibleSelections(
                "income", listOf("li-clothes", "li-car", "li-pay", "li-retired"), kinds,
            ),
        )
        // Income -> Refund: income row cleared, expense/savings kept
        assertEquals(
            listOf("", "li-clothes", "li-car"),
            SplitValidator.clearIncompatibleSelections("refund", listOf("li-pay", "li-clothes", "li-car"), kinds),
        )
        // Expense -> Refund: nothing changes
        assertEquals(
            listOf("li-clothes", "li-car"),
            SplitValidator.clearIncompatibleSelections("refund", listOf("li-clothes", "li-car"), kinds),
        )
        assertEquals(
            setOf("li-pay"),
            SplitValidator.incompatibleLineItemIds("refund", listOf("li-pay", "li-car"), kinds),
        )
    }

    @Test
    fun dtoAndSyncRecord_preserveRefundKind() {
        val json: Json = NetworkFactory.createJson()
        val dto = json.decodeFromString(
            TransactionDto.serializer(),
            """
            {
              "id": "tx-r",
              "budget_id": "b1",
              "kind": "refund",
              "occurred_on": "2026-12-12",
              "merchant": "Return Store",
              "total_cents": 4599,
              "is_transfer": false,
              "version": 1,
              "created_at": "2026-12-12T10:00:00Z",
              "updated_at": "2026-12-12T10:00:00Z",
              "splits": [
                {"id": "s-r", "line_item_id": "li-clothes", "amount_cents": 4599}
              ]
            }
            """.trimIndent(),
        )
        val (entity, splits) = SyncMappers.transactionFromDto(dto)
        assertEquals("refund", entity.kind)
        assertEquals(4_599L, entity.totalCents)
        assertEquals("li-clothes", splits.single().lineItemId)

        val record = json.parseToJsonElement(
            """
            {
              "id": "tx-r2",
              "budget_id": "b1",
              "kind": "refund",
              "occurred_on": "2026-12-13",
              "total_cents": 1200,
              "is_transfer": false,
              "version": 2,
              "created_at": "2026-12-13T10:00:00Z",
              "updated_at": "2026-12-13T10:00:00Z",
              "splits": []
            }
            """.trimIndent(),
        ).jsonObject
        val (syncEntity, _) = SyncMappers.transactionFromSyncRecord(record)
        assertEquals("refund", syncEntity.kind)

        val request = TransactionCreateRequestDto(
            budgetId = "b1",
            kind = "refund",
            occurredOn = "2026-12-12",
            totalCents = 4_599L,
            splits = emptyList(),
            id = "tx-r",
        )
        val encoded = json.encodeToString(TransactionCreateRequestDto.serializer(), request)
        assertTrue(encoded.contains("\"kind\":\"refund\""))
    }
}
