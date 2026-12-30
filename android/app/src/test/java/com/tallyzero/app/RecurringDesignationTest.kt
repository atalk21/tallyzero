package com.tallyzero.app

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.RecurringBillEntity
import com.tallyzero.app.core.db.TallyZeroDatabase
import com.tallyzero.app.core.network.NetworkFactory
import com.tallyzero.app.core.network.RecurringBillDto
import com.tallyzero.app.core.network.RecurringBillUpdateRequestDto
import com.tallyzero.app.core.sync.SyncMappers
import com.tallyzero.app.feature.recurring.designatedBudgetItemLabel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], manifest = Config.NONE)
class RecurringDesignationTest {

    private fun createV1(path: String): SQLiteDatabase {
        val db = SQLiteDatabase.openOrCreateDatabase(path, null)
        db.execSQL("CREATE TABLE budgets (id TEXT NOT NULL PRIMARY KEY, year INTEGER NOT NULL, month INTEGER NOT NULL, currency_code TEXT NOT NULL, starting_checking_balance_cents INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        db.execSQL("CREATE INDEX index_budgets_year_month ON budgets(year, month)")
        db.execSQL("CREATE INDEX index_budgets_deleted_at ON budgets(deleted_at)")
        db.execSQL("CREATE TABLE category_groups (id TEXT NOT NULL PRIMARY KEY, budget_id TEXT NOT NULL, name TEXT NOT NULL, kind TEXT NOT NULL, sort_order INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        db.execSQL("CREATE INDEX index_category_groups_budget_id ON category_groups(budget_id)")
        db.execSQL("CREATE INDEX index_category_groups_deleted_at ON category_groups(deleted_at)")
        db.execSQL("CREATE TABLE line_items (id TEXT NOT NULL PRIMARY KEY, budget_id TEXT NOT NULL, group_id TEXT NOT NULL, name TEXT NOT NULL, planned_cents INTEGER NOT NULL, is_sinking_fund INTEGER NOT NULL, sinking_target_cents INTEGER, sinking_carryover_cents INTEGER NOT NULL, due_day INTEGER, recurring_bill_id TEXT, sort_order INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        db.execSQL("CREATE INDEX index_line_items_budget_id ON line_items(budget_id)")
        db.execSQL("CREATE INDEX index_line_items_group_id ON line_items(group_id)")
        db.execSQL("CREATE INDEX index_line_items_deleted_at ON line_items(deleted_at)")
        db.execSQL("CREATE TABLE transactions (id TEXT NOT NULL PRIMARY KEY, budget_id TEXT NOT NULL, kind TEXT NOT NULL, occurred_on TEXT NOT NULL, merchant TEXT, memo TEXT, total_cents INTEGER NOT NULL, is_transfer INTEGER NOT NULL, is_pending INTEGER NOT NULL, simplefin_account_id TEXT, import_hash TEXT, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        db.execSQL("CREATE INDEX index_transactions_budget_id ON transactions(budget_id)")
        db.execSQL("CREATE INDEX index_transactions_occurred_on ON transactions(occurred_on)")
        db.execSQL("CREATE INDEX index_transactions_deleted_at ON transactions(deleted_at)")
        db.execSQL("CREATE TABLE transaction_splits (id TEXT NOT NULL PRIMARY KEY, transaction_id TEXT NOT NULL, line_item_id TEXT NOT NULL, amount_cents INTEGER NOT NULL, memo TEXT, FOREIGN KEY(transaction_id) REFERENCES transactions(id) ON DELETE CASCADE)")
        db.execSQL("CREATE INDEX index_transaction_splits_transaction_id ON transaction_splits(transaction_id)")
        db.execSQL("CREATE INDEX index_transaction_splits_line_item_id ON transaction_splits(line_item_id)")
        db.execSQL("CREATE TABLE recurring_bills (id TEXT NOT NULL PRIMARY KEY, name TEXT NOT NULL, category_group_name TEXT, amount_cents INTEGER NOT NULL, due_day INTEGER NOT NULL, is_active INTEGER NOT NULL, version INTEGER NOT NULL, created_at TEXT NOT NULL, updated_at TEXT NOT NULL, deleted_at TEXT)")
        db.execSQL("CREATE INDEX index_recurring_bills_deleted_at ON recurring_bills(deleted_at)")
        db.execSQL("CREATE TABLE sync_state (id INTEGER NOT NULL PRIMARY KEY, last_seq INTEGER NOT NULL, last_synced_at_epoch_ms INTEGER, last_error TEXT)")
        db.execSQL("CREATE TABLE pending_mutations (id TEXT NOT NULL PRIMARY KEY, entity_type TEXT NOT NULL, entity_id TEXT NOT NULL, operation TEXT NOT NULL, endpoint TEXT NOT NULL, http_method TEXT NOT NULL, payload_json TEXT, base_version INTEGER, base_updated_at TEXT, created_at_epoch_ms INTEGER NOT NULL, status TEXT NOT NULL, retry_count INTEGER NOT NULL, error_message TEXT, server_snapshot_json TEXT)")
        db.execSQL("CREATE INDEX index_pending_mutations_status_created_at_epoch_ms ON pending_mutations(status, created_at_epoch_ms)")
        db.execSQL("CREATE INDEX index_pending_mutations_entity_type_entity_id ON pending_mutations(entity_type, entity_id)")
        return db
    }

    private fun openRoom(context: Context, dbName: String) =
        Room.databaseBuilder(context, TallyZeroDatabase::class.java, dbName)
            .addMigrations(TallyZeroDatabase.MIGRATION_1_2, TallyZeroDatabase.MIGRATION_2_3, TallyZeroDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()

    @Test
    fun roomMigration_2_to_3_addsLineItemNameAndKeepsBills() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbName = "migration_2_3_test.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()

        // Build a v2 database: v1 schema, then the 1->2 changes applied by hand.
        val raw = createV1(dbFile.path)
        raw.execSQL("ALTER TABLE line_items ADD COLUMN auto_remainder INTEGER NOT NULL DEFAULT 0")
        raw.execSQL("ALTER TABLE line_items ADD COLUMN archived_at TEXT")
        raw.execSQL("ALTER TABLE transaction_splits ADD COLUMN line_item_name_snapshot TEXT")
        raw.execSQL("ALTER TABLE transaction_splits ADD COLUMN category_group_name_snapshot TEXT")
        raw.execSQL("ALTER TABLE recurring_bills ADD COLUMN cadence TEXT NOT NULL DEFAULT 'monthly'")
        raw.execSQL("ALTER TABLE recurring_bills ADD COLUMN due_month INTEGER")
        raw.execSQL("ALTER TABLE recurring_bills ADD COLUMN last_paid_amount_cents INTEGER")
        raw.execSQL(
            """
            CREATE TABLE IF NOT EXISTS merchant_rules (
                id TEXT NOT NULL PRIMARY KEY,
                merchant_pattern TEXT NOT NULL,
                match_type TEXT NOT NULL DEFAULT 'contains',
                category_group_name TEXT NOT NULL,
                line_item_name TEXT NOT NULL,
                created_at TEXT NOT NULL DEFAULT '',
                updated_at TEXT NOT NULL DEFAULT ''
            )
            """.trimIndent()
        )
        raw.execSQL("CREATE INDEX IF NOT EXISTS index_merchant_rules_merchant_pattern ON merchant_rules(merchant_pattern)")
        raw.execSQL("INSERT INTO recurring_bills (id, name, category_group_name, amount_cents, due_day, is_active, version, created_at, updated_at, deleted_at, cadence) VALUES ('rb1', 'Club Annual', 'Living', 15000, 10, 1, 2, '', '', NULL, 'annual')")
        raw.version = 2
        raw.close()

        val db = openRoom(context, dbName)
        try {
            assertEquals(4, db.openHelper.readableDatabase.version)
            val bill = db.recurringBillDao().getBillById("rb1")
            assertEquals("Club Annual", bill!!.name)
            assertEquals(15000L, bill.amountCents)
            assertEquals("annual", bill.cadence)
            assertEquals(2, bill.version)
            assertNull(bill.lineItemName)
            db.recurringBillDao().upsertBill(bill.copy(lineItemName = "Memberships"))
            assertEquals("Memberships", db.recurringBillDao().getBillById("rb1")!!.lineItemName)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun roomMigration_1_to_3_chainsAndKeepsBills() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbName = "migration_1_3_test.db"
        context.deleteDatabase(dbName)
        val dbFile = context.getDatabasePath(dbName)
        dbFile.parentFile?.mkdirs()
        val raw = createV1(dbFile.path)
        raw.execSQL("INSERT INTO recurring_bills VALUES ('rb1', 'Internet', 'Bills', 7500, 15, 1, 1, '', '', NULL)")
        raw.version = 1
        raw.close()
        val db = openRoom(context, dbName)
        try {
            assertEquals(4, db.openHelper.readableDatabase.version)
            val bill = db.recurringBillDao().getBillById("rb1")
            assertEquals("Internet", bill!!.name)
            assertNull(bill.lineItemName)
        } finally {
            db.close()
            context.deleteDatabase(dbName)
        }
    }

    @Test
    fun dtoAndSyncRecordCarryLineItemName() {
        val json = NetworkFactory.createJson()
        val dto = json.decodeFromString(
            RecurringBillDto.serializer(),
            """{"id":"rb1","name":"Club","category_group_name":"Living","amount_cents":15000,"due_day":10,"line_item_name":"Memberships"}""",
        )
        assertEquals("Memberships", dto.lineItemName)
        assertEquals("Memberships", SyncMappers.recurringFromDto(dto).lineItemName)

        val record = JsonObject(
            mapOf(
                "id" to JsonPrimitive("rb1"),
                "name" to JsonPrimitive("Club"),
                "amount_cents" to JsonPrimitive(15000),
                "due_day" to JsonPrimitive(10),
                "line_item_name" to JsonPrimitive("Memberships"),
                "version" to JsonPrimitive(1),
                "created_at" to JsonPrimitive(""),
                "updated_at" to JsonPrimitive(""),
            )
        )
        assertEquals("Memberships", SyncMappers.recurringFromSyncRecord(record).lineItemName)

        val clear = json.encodeToString(
            RecurringBillUpdateRequestDto.serializer(),
            RecurringBillUpdateRequestDto(version = 2, lineItemName = ""),
        )
        assertTrue(clear.contains(""""line_item_name":"""""))
        val untouched = json.encodeToString(
            RecurringBillUpdateRequestDto.serializer(),
            RecurringBillUpdateRequestDto(version = 2),
        )
        assertFalse(untouched.contains("line_item_name"))
    }

    @Test
    fun designatedLabelUsesGroupAndDesignatedItemOrBillName() {
        val base = RecurringBillEntity(id = "rb1", name = "Club", categoryGroupName = "Living", amountCents = 1, dueDay = 1)
        assertEquals("Living / Club", designatedBudgetItemLabel(base))
        assertEquals("Living / Memberships", designatedBudgetItemLabel(base.copy(lineItemName = "Memberships")))
        assertEquals("Bills / Club", designatedBudgetItemLabel(base.copy(categoryGroupName = null)))
    }
}
