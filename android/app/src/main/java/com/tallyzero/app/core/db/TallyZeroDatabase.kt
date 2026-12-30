package com.tallyzero.app.core.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Database(
    entities = [
        BudgetEntity::class,
        CategoryGroupEntity::class,
        LineItemEntity::class,
        TransactionEntity::class,
        TransactionSplitEntity::class,
        RecurringBillEntity::class,
        MerchantRuleEntity::class,
        SyncStateEntity::class,
        PendingMutationEntity::class,
    ],
    version = 4,
    exportSchema = false,
)
abstract class TallyZeroDatabase : RoomDatabase() {
    abstract fun budgetDao(): BudgetDao
    abstract fun transactionDao(): TransactionDao
    abstract fun recurringBillDao(): RecurringBillDao
    abstract fun merchantRuleDao(): MerchantRuleDao
    abstract fun syncDao(): SyncDao

    /**
     * Clears every cached table on the IO dispatcher so per-user isolation holds on device
     * whenever the user signs out or switches server/account.
     */
    suspend fun clearAllTablesSuspending() = withContext(Dispatchers.IO) {
        clearAllTables()
    }

    companion object {
        private const val DB_NAME = "tallyzero_offline.db"

        /**
         * Preserves all cached v1.0.0 local data when upgrading to v1.1.0:
         * - line_items: auto_remainder + archived_at
         * - transaction_splits: line_item_name_snapshot + category_group_name_snapshot
         * - recurring_bills: cadence + due_month + last_paid_amount_cents
         * - merchant_rules: new table for cached merchant auto-categorization rules
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE line_items ADD COLUMN auto_remainder INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE line_items ADD COLUMN archived_at TEXT")
                db.execSQL("ALTER TABLE transaction_splits ADD COLUMN line_item_name_snapshot TEXT")
                db.execSQL("ALTER TABLE transaction_splits ADD COLUMN category_group_name_snapshot TEXT")
                db.execSQL("ALTER TABLE recurring_bills ADD COLUMN cadence TEXT NOT NULL DEFAULT 'monthly'")
                db.execSQL("ALTER TABLE recurring_bills ADD COLUMN due_month INTEGER")
                db.execSQL("ALTER TABLE recurring_bills ADD COLUMN last_paid_amount_cents INTEGER")
                db.execSQL(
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
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS index_merchant_rules_merchant_pattern ON merchant_rules(merchant_pattern)"
                )
            }
        }

        /**
         * v1.2.2: recurring_bills.line_item_name (optional designated budget line item).
         * Existing cached rows keep all their data and get NULL (legacy behaviour).
         */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE recurring_bills ADD COLUMN line_item_name TEXT")
            }
        }

        /**
         * v1.3.0: budgets.period_start_date (optional custom YYYY-MM-DD budget period start date).
         * Existing cached rows keep all their data and get NULL (defaults to YYYY-MM-01).
         */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE budgets ADD COLUMN period_start_date TEXT DEFAULT NULL")
            }
        }

        fun create(context: Context): TallyZeroDatabase =
            Room.databaseBuilder(
                context.applicationContext,
                TallyZeroDatabase::class.java,
                DB_NAME,
            )
                .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                .fallbackToDestructiveMigration()
                .build()
    }
}
