package com.tallyzero.app

import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.MutationOperation
import com.tallyzero.app.core.db.PendingMutationEntity
import com.tallyzero.app.core.db.RecurringBillEntity
import com.tallyzero.app.core.db.SyncStateEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class TallyZeroDatabaseTest {

    private lateinit var db: TallyZeroDatabase

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        db = Room.inMemoryDatabaseBuilder(context, TallyZeroDatabase::class.java)
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    @Test
    fun integerCentPrecision_largeAndNegativeValues() = runTest {
        val largeCents = 999_999_999_999L // $9,999,999,999.99
        val negativeBalance = -452_389L   // -$4,523.89

        db.budgetDao().upsertBudget(
            BudgetEntity(
                id = "b-1",
                year = 2026,
                month = 12,
                currencyCode = "USD",
                startingCheckingBalanceCents = negativeBalance,
                version = 1,
            )
        )
        db.budgetDao().upsertGroup(
            CategoryGroupEntity(
                id = "g-1",
                budgetId = "b-1",
                name = "Savings",
                kind = "savings",
                sortOrder = 0,
            )
        )
        db.budgetDao().upsertLineItem(
            LineItemEntity(
                id = "li-1",
                budgetId = "b-1",
                groupId = "g-1",
                name = "Long-Term Reserve",
                plannedCents = largeCents,
                isSinkingFund = true,
                sinkingTargetCents = largeCents,
                sinkingCarryoverCents = -12_345L,
            )
        )

        val budget = db.budgetDao().getLiveBudgetForMonth(2026, 12)!!
        val item = db.budgetDao().getLineItemById("li-1")!!

        assertEquals(negativeBalance, budget.startingCheckingBalanceCents)
        assertEquals(largeCents, item.plannedCents)
        assertEquals(largeCents, item.sinkingTargetCents)
        assertEquals(-12_345L, item.sinkingCarryoverCents)
    }

    @Test
    fun transactionSplits_sumExcludesDeletedAndTransfers() = runTest {
        val tx1 = TransactionEntity(
            id = "tx-1",
            budgetId = "b-1",
            kind = "expense",
            occurredOn = "2026-12-10",
            merchant = "Grocery Co",
            totalCents = 10_050L,
        )
        db.transactionDao().upsertTransactionWithSplits(
            tx1,
            listOf(
                TransactionSplitEntity("s-1", "tx-1", "li-food", 7_525L, "Produce"),
                TransactionSplitEntity("s-2", "tx-1", "li-home", 2_525L, "Paper towels"),
            ),
        )

        // Transfer transaction should be excluded from non-transfer kind sums
        val transferTx = TransactionEntity(
            id = "tx-2",
            budgetId = "b-1",
            kind = "expense",
            occurredOn = "2026-12-11",
            merchant = "Savings Transfer",
            totalCents = 50_000L,
            isTransfer = true,
        )
        db.transactionDao().upsertTransactionWithSplits(
            transferTx,
            listOf(TransactionSplitEntity("s-3", "tx-2", "li-save", 50_000L)),
        )

        // Soft-deleted transaction should be excluded from all live sums
        val deletedTx = TransactionEntity(
            id = "tx-3",
            budgetId = "b-1",
            kind = "expense",
            occurredOn = "2026-12-12",
            merchant = "Refunded",
            totalCents = 9_999L,
            deletedAt = "2026-12-13T00:00:00Z",
        )
        db.transactionDao().upsertTransactionWithSplits(
            deletedTx,
            listOf(TransactionSplitEntity("s-4", "tx-3", "li-food", 9_999L)),
        )

        assertEquals(7_525L, db.transactionDao().sumLiveSplitsForLineItem("li-food"))
        assertEquals(2_525L, db.transactionDao().sumLiveSplitsForLineItem("li-home"))
        assertEquals(10_050L, db.transactionDao().sumLiveNonTransferSplitsByKind("b-1", "expense"))

        val searchHits = db.transactionDao().searchTransactions("b-1", "Grocery")
        assertEquals(1, searchHits.size)
        assertEquals(2, searchHits.first().splits.size)
    }

    @Test
    fun clearAllTables_enforcesPerUserIsolationOnLogout() = runTest {
        db.budgetDao().upsertBudget(BudgetEntity("b-1", 2026, 12))
        db.budgetDao().upsertGroup(CategoryGroupEntity("g-1", "b-1", "Housing", "expense"))
        db.budgetDao().upsertLineItem(LineItemEntity("li-1", "b-1", "g-1", "Rent", 180_000L))
        db.transactionDao().upsertTransactionWithSplits(
            TransactionEntity("tx-1", "b-1", "expense", "2026-12-01", "Landlord", totalCents = 180_000L),
            listOf(TransactionSplitEntity("s-1", "tx-1", "li-1", 180_000L)),
        )
        db.recurringBillDao().upsertBill(RecurringBillEntity("rb-1", "Internet", "Utilities", 7_999L, 15))
        db.syncDao().upsertSyncState(SyncStateEntity(lastSeq = 42L, lastSyncedAtEpochMs = 1_700_000_000L))
        db.syncDao().upsertMutation(
            PendingMutationEntity(
                id = "m-1",
                entityType = "line_items",
                entityId = "li-1",
                operation = MutationOperation.UPDATE,
                endpoint = "api/v1/line-items/li-1",
                httpMethod = "PATCH",
                payloadJson = "{\"version\":1}",
                createdAtEpochMs = 1000L,
            )
        )

        db.clearAllTablesSuspending()

        assertTrue(db.budgetDao().getLiveBudgets().isEmpty())
        assertTrue(db.budgetDao().getGroupsForBudget("b-1").isEmpty())
        assertTrue(db.budgetDao().getLineItemsForBudget("b-1").isEmpty())
        assertNull(db.transactionDao().getTransactionWithSplits("tx-1"))
        assertTrue(db.recurringBillDao().getLiveBills().isEmpty())
        assertNull(db.syncDao().getSyncState())
        assertEquals(0, db.syncDao().getPendingCount())
    }
}
