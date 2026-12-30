package com.tallyzero.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import org.robolectric.RuntimeEnvironment
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.MerchantRuleEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.db.TransactionWithSplits
import com.tallyzero.app.core.model.MoneyFormat
import com.tallyzero.app.feature.budget.BudgetCalculations
import com.tallyzero.app.feature.recurring.RecurringCalculations
import com.tallyzero.app.feature.transactions.BudgetLineItemOption
import com.tallyzero.app.feature.transactions.SplitDraft
import com.tallyzero.app.feature.transactions.SplitValidator
import com.tallyzero.app.feature.transactions.TransactionsRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.time.LocalDate

@RunWith(RobolectricTestRunner::class)
class UxUpgradesTest {

    // --------------------------------------------------------- #5 ATM Money Input
    @Test
    fun atmMoneyInput_rightToLeftTypingAndBackspace() {
        assertEquals("0.00", MoneyFormat.formatAtmCents(0L))
        assertEquals("0.01", MoneyFormat.formatAtmCents(1L))
        assertEquals("12.34", MoneyFormat.formatAtmCents(1234L))
        assertEquals("-12.34", MoneyFormat.formatAtmCents(-1234L))

        val c1 = MoneyFormat.applyAtmInput("", "1")
        assertEquals(1L, c1)
        val c2 = MoneyFormat.applyAtmInput("0.01", "0.012")
        assertEquals(12L, c2)
        val c3 = MoneyFormat.applyAtmInput("0.12", "0.123")
        assertEquals(123L, c3)
        val c4 = MoneyFormat.applyAtmInput("1.23", "1.234")
        assertEquals(1234L, c4)
        // Backspace drops rightmost digit
        val c5 = MoneyFormat.applyAtmInput("12.34", "12.3")
        assertEquals(123L, c5)
    }

    @Test
    fun atmMoneyInput_pasteFormattedAndNegative() {
        assertEquals(4550L, MoneyFormat.applyAtmInput("", "45.50"))
        assertEquals(123456L, MoneyFormat.applyAtmInput("", "$1,234.56"))
        assertEquals(4550L, MoneyFormat.applyAtmInput("", "-45.50", allowNegative = false))
        assertEquals(-4550L, MoneyFormat.applyAtmInput("", "-45.50", allowNegative = true))
    }

    // --------------------------------------------------------- #10 Split Auto-Remainder
    @Test
    fun rebalanceLastSplit_fillsRemainderAndClampsAtZero() {
        val single = SplitValidator.rebalanceLastSplit(
            totalCents = 10000L,
            splits = listOf(SplitDraft("li-1", 0L)),
        )
        assertEquals(listOf(10000L), single.map { it.amountCents })

        val three = SplitValidator.rebalanceLastSplit(
            totalCents = 10000L,
            splits = listOf(
                SplitDraft("li-1", 3500L),
                SplitDraft("li-2", 2500L),
                SplitDraft("li-3", 999L),
            ),
        )
        assertEquals(listOf(3500L, 2500L, 4000L), three.map { it.amountCents })

        // Earlier splits exceed total -> last split clamps to 0L
        val over = SplitValidator.rebalanceLastSplit(
            totalCents = 5000L,
            splits = listOf(
                SplitDraft("li-1", 4000L),
                SplitDraft("li-2", 2500L),
                SplitDraft("li-3", 100L),
            ),
        )
        assertEquals(listOf(4000L, 2500L, 0L), over.map { it.amountCents })
    }

    // --------------------------------------------------------- #2 Auto-Remainder & #9 Archived
    @Test
    fun autoRemainder_absorbsRemainingMarginAndArchivedExcludedFromPlanned() {
        val budget = BudgetEntity(id = "b1", year = 2026, month = 12)
        val gInc = CategoryGroupEntity(id = "g-inc", budgetId = "b1", name = "Income", kind = "income")
        val gExp = CategoryGroupEntity(id = "g-exp", budgetId = "b1", name = "Expenses", kind = "expense")
        val gSav = CategoryGroupEntity(id = "g-sav", budgetId = "b1", name = "Savings", kind = "savings")

        val liPay = LineItemEntity(id = "li-pay", budgetId = "b1", groupId = "g-inc", name = "Paycheck", plannedCents = 500000L)
        val liRent = LineItemEntity(id = "li-rent", budgetId = "b1", groupId = "g-exp", name = "Rent", plannedCents = 180000L)
        val liDebt = LineItemEntity(
            id = "li-debt",
            budgetId = "b1",
            groupId = "g-sav",
            name = "Extra Debt",
            plannedCents = 0L,
            autoRemainder = true,
        )
        val liOld = LineItemEntity(
            id = "li-old",
            budgetId = "b1",
            groupId = "g-exp",
            name = "Old Cable",
            plannedCents = 9900L,
            archivedAt = "2026-12-01T00:00:00Z",
        )

        val recomputed = BudgetCalculations.recomputeAutoRemainder(
            groups = listOf(gInc, gExp, gSav),
            lineItems = listOf(liPay, liRent, liDebt, liOld),
        )
        val debtAfter = recomputed.first { it.id == "li-debt" }
        // Archived liOld does NOT count against margin; 500000 - 180000 = 320000
        assertEquals(320000L, debtAfter.plannedCents)

        // With a historical transaction on liOld, liOld remains visible as Retired with 0 planned
        val histTx = TransactionWithSplits(
            transaction = TransactionEntity(
                id = "tx-1",
                budgetId = "b1",
                kind = "expense",
                occurredOn = "2026-12-05",
                totalCents = 7500L,
            ),
            splits = listOf(
                TransactionSplitEntity(
                    id = "sp-1",
                    transactionId = "tx-1",
                    lineItemId = "li-old",
                    amountCents = 7500L,
                    lineItemNameSnapshot = "Old Cable",
                    categoryGroupNameSnapshot = "Expenses",
                )
            ),
        )
        val computed = BudgetCalculations.computeBudget(
            budget = budget,
            groups = listOf(gInc, gExp, gSav),
            lineItems = recomputed,
            transactions = listOf(histTx),
        )
        assertEquals(0L, computed.leftToBudgetCents)
        assertEquals("zeroed", computed.status)
        val expGroup = computed.groups.first { it.entity.id == "g-exp" }
        val retiredItem = expGroup.items.firstOrNull { it.entity.id == "li-old" }
        assertNotNull(retiredItem)
        assertTrue(retiredItem!!.isArchived)
        assertEquals(7500L, retiredItem.actualCents)
    }

    // --------------------------------------------------------- #7 Uncategorized Detection
    @Test
    fun uncategorizedDetection_flagsEmptyAndUncategorizedButNotTransfers() {
        val names = mapOf("li-groc" to "Groceries", "li-uncat" to "Uncategorized")

        val normalTx = TransactionEntity(id = "t1", budgetId = "b1", kind = "expense", occurredOn = "2026-12-10", totalCents = 5000L)
        assertFalse(
            SplitValidator.isUncategorizedTransaction(
                normalTx,
                listOf(TransactionSplitEntity("s1", "t1", "li-groc", 5000L)),
                names,
            )
        )
        assertTrue(
            SplitValidator.isUncategorizedTransaction(
                normalTx,
                listOf(TransactionSplitEntity("s2", "t1", "li-uncat", 5000L)),
                names,
            )
        )
        assertTrue(SplitValidator.isUncategorizedTransaction(normalTx, emptyList(), names))

        val transferTx = normalTx.copy(id = "t2", isTransfer = true)
        assertFalse(SplitValidator.isUncategorizedTransaction(transferTx, emptyList(), names))
    }

    // --------------------------------------------------------- #3 Merchant Rule Matching
    @Test
    fun merchantRuleMatching_prefersExactThenLongestContains() {
        val options = listOf(
            BudgetLineItemOption("li-1", "Groceries", "Food", "expense"),
            BudgetLineItemOption("li-2", "Coffee", "Food", "expense"),
            BudgetLineItemOption("li-3", "Retired Coffee", "Food", "expense", isArchived = true),
        )
        val rules = listOf(
            MerchantRuleEntity("r1", "star", "contains", "Food", "Groceries"),
            MerchantRuleEntity("r2", "starbucks", "contains", "Food", "Coffee"),
            MerchantRuleEntity("r3", "archived cafe", "exact", "Food", "Retired Coffee"),
        )
        val matched = TransactionsRepository.matchMerchantRule("STARBUCKS #1234", rules, options)
        assertEquals("li-2", matched?.id)
        // Archived option is skipped
        assertNull(TransactionsRepository.matchMerchantRule("Archived Cafe", rules, options))
    }

    // --------------------------------------------------------- #6 Periodic Recurring Bills
    @Test
    fun recurringCalculations_monthlySetAsideAndNextDueDate() {
        // Monthly
        assertEquals(12500L, RecurringCalculations.monthlySetAsideCents(12500L, "monthly"))
        // Semi-annual: half-up rounding: 60000 / 6 = 10000; 10000 / 6 = 1666.67 -> 1667
        assertEquals(10000L, RecurringCalculations.monthlySetAsideCents(60000L, "semi_annual"))
        assertEquals(1667L, RecurringCalculations.monthlySetAsideCents(10000L, "semi_annual"))
        // Annual: 13900 / 12 = 1158.33 -> 1158; 10000 / 12 = 833.33 -> 833; 10006 / 12 = 833.83 -> 834
        assertEquals(1158L, RecurringCalculations.monthlySetAsideCents(13900L, "annual"))
        assertEquals(834L, RecurringCalculations.monthlySetAsideCents(10006L, "annual"))

        // Next due date: semi-annual due month 3 & 9, day 15, today = 2026-04-01 -> 2026-09-15
        assertEquals(
            LocalDate.of(2026, 9, 15),
            RecurringCalculations.nextDueDate("semi_annual", 15, 3, LocalDate.of(2026, 4, 1)),
        )
        // Annual due Feb 31 clamps to Feb 28 in non-leap year 2027
        assertEquals(
            LocalDate.of(2027, 2, 28),
            RecurringCalculations.nextDueDate("annual", 31, 2, LocalDate.of(2026, 3, 1)),
        )
    }

    // --------------------------------------------------------- Room MIGRATION_1_2
    @Test
    fun roomMigration_1_to_2_preservesExistingDataAndCreatesMerchantRulesTable() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbName = "migration_1_2_test.db"
        context.deleteDatabase(dbName)

        // Create a real v1 SQLite database with the exact v1.0.0 schema and seed rows
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        val v1Db = SQLiteDatabase.openOrCreateDatabase(dbFile.path, null)
        v1Db.execSQL("CREATE TABLE budgets (id TEXT NOT NULL PRIMARY KEY, year INTEGER NOT NULL, month INTEGER NOT NULL, currency_code TEXT NOT NULL, starting_checking_balance_cents INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        v1Db.execSQL("CREATE INDEX index_budgets_year_month ON budgets(year, month)")
        v1Db.execSQL("CREATE INDEX index_budgets_deleted_at ON budgets(deleted_at)")
        v1Db.execSQL("CREATE TABLE category_groups (id TEXT NOT NULL PRIMARY KEY, budget_id TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, sort_order INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        v1Db.execSQL("CREATE INDEX index_category_groups_budget_id ON category_groups(budget_id)")
        v1Db.execSQL("CREATE INDEX index_category_groups_deleted_at ON category_groups(deleted_at)")
        v1Db.execSQL("CREATE TABLE line_items (id TEXT NOT NULL PRIMARY KEY, budget_id TEXT NOT NULL, group_id TEXT NOT NULL, name TEXT NOT NULL, planned_cents INTEGER NOT NULL, is_sinking_fund INTEGER NOT NULL, sinking_target_cents INTEGER, sinking_carryover_cents INTEGER NOT NULL, due_day INTEGER, recurring_bill_id TEXT, sort_order INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        v1Db.execSQL("CREATE INDEX index_line_items_budget_id ON line_items(budget_id)")
        v1Db.execSQL("CREATE INDEX index_line_items_group_id ON line_items(group_id)")
        v1Db.execSQL("CREATE INDEX index_line_items_deleted_at ON line_items(deleted_at)")
        v1Db.execSQL("CREATE TABLE transactions (id TEXT NOT NULL PRIMARY KEY, budget_id TEXT NOT NULL, kind TEXT NOT NULL, occurred_on TEXT NOT NULL, merchant TEXT, memo TEXT, total_cents INTEGER NOT NULL, is_transfer INTEGER NOT NULL, is_pending INTEGER NOT NULL, simplefin_account_id TEXT, import_hash TEXT, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        v1Db.execSQL("CREATE INDEX index_transactions_budget_id ON transactions(budget_id)")
        v1Db.execSQL("CREATE INDEX index_transactions_occurred_on ON transactions(occurred_on)")
        v1Db.execSQL("CREATE INDEX index_transactions_deleted_at ON transactions(deleted_at)")
        v1Db.execSQL("CREATE TABLE transaction_splits (id TEXT NOT NULL PRIMARY KEY, transaction_id TEXT NOT NULL, line_item_id TEXT NOT NULL, amount_cents INTEGER NOT NULL, memo TEXT, FOREIGN KEY(transaction_id) REFERENCES transactions(id) ON DELETE CASCADE)")
        v1Db.execSQL("CREATE INDEX index_transaction_splits_transaction_id ON transaction_splits(transaction_id)")
        v1Db.execSQL("CREATE INDEX index_transaction_splits_line_item_id ON transaction_splits(line_item_id)")
        v1Db.execSQL("CREATE TABLE recurring_bills (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, category_group_name TEXT, amount_cents INTEGER NOT NULL, due_day INTEGER NOT NULL, is_active INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        v1Db.execSQL("CREATE INDEX index_recurring_bills_deleted_at ON recurring_bills(deleted_at)")
        v1Db.execSQL("CREATE TABLE sync_state (id INTEGER NOT NULL PRIMARY KEY, last_seq INTEGER NOT NULL, last_synced_at_epoch_ms INTEGER, last_error TEXT)")
        v1Db.execSQL("CREATE TABLE pending_mutations (id TEXT NOT NULL PRIMARY KEY, entity_type TEXT NOT NULL, entity_id TEXT NOT NULL, operation TEXT NOT NULL, endpoint TEXT NOT NULL, http_method TEXT NOT NULL, payload_json TEXT, base_version INTEGER, base_updated_at TEXT, created_at_epoch_ms INTEGER NOT NULL, status TEXT NOT NULL, retry_count INTEGER NOT NULL, error_message TEXT, server_snapshot_json TEXT)")
        v1Db.execSQL("CREATE INDEX index_pending_mutations_status_created_at_epoch_ms ON pending_mutations(status, created_at_epoch_ms)")
        v1Db.execSQL("CREATE INDEX index_pending_mutations_entity_type_entity_id ON pending_mutations(entity_type, entity_id)")

        v1Db.execSQL("INSERT INTO budgets VALUES ('b1', 2026, 12, 'USD', 100000, 1, '', '', NULL)")
        v1Db.execSQL("INSERT INTO line_items VALUES ('li1', 'b1', 'g1', 'Groceries', 50000, 0, NULL, 0, NULL, NULL, 0, 1, '', '', NULL)")
        v1Db.execSQL("INSERT INTO recurring_bills VALUES ('rb1', 'Internet', 'Bills', 7500, 15, 1, 1, '', '', NULL)")
        v1Db.version = 1
        v1Db.close()

        // Open with Room at v2 using MIGRATION_1_2 (no destructive fallback!)
        val migratedDb = Room.databaseBuilder(context, TallyZeroDatabase::class.java, dbName)
            .addMigrations(TallyZeroDatabase.MIGRATION_1_2, TallyZeroDatabase.MIGRATION_2_3, TallyZeroDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()

        try {
            val item = migratedDb.budgetDao().getLineItemById("li1")
            assertNotNull(item)
            assertEquals("Groceries", item!!.name)
            assertFalse(item.autoRemainder)
            assertNull(item.archivedAt)

            val bill = migratedDb.recurringBillDao().getBillById("rb1")
            assertNotNull(bill)
            assertEquals("monthly", bill!!.cadence)
            assertNull(bill.dueMonth)
            assertNull(bill.lastPaidAmountCents)

            migratedDb.merchantRuleDao().upsert(
                MerchantRuleEntity("mr1", "Costco", "contains", "Food", "Groceries")
            )
            val rules = migratedDb.merchantRuleDao().getAll()
            assertEquals(1, rules.size)
            assertEquals("Costco", rules.first().merchantPattern)
        } finally {
            migratedDb.close()
            context.deleteDatabase(dbName)
        }
    }
}
