package com.tallyzero.app.core.db

import androidx.room.ColumnInfo
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Relation

/**
 * All monetary amounts across the database are stored strictly as integer cents (Long).
 * Floating-point types are never used for money.
 */
@Entity(
    tableName = "budgets",
    indices = [
        Index(value = ["year", "month"]),
        Index(value = ["deleted_at"]),
    ]
)
data class BudgetEntity(
    @PrimaryKey val id: String,
    val year: Int,
    val month: Int,
    @ColumnInfo(name = "currency_code") val currencyCode: String = "USD",
    @ColumnInfo(name = "starting_checking_balance_cents") val startingCheckingBalanceCents: Long = 0L,
    val version: Int = 1,
    @ColumnInfo(name = "created_at") val createdAt: String = "",
    @ColumnInfo(name = "updated_at") val updatedAt: String = "",
    @ColumnInfo(name = "deleted_at") val deletedAt: String? = null,
    @ColumnInfo(name = "period_start_date") val periodStartDate: String? = null,
)

@Entity(
    tableName = "category_groups",
    indices = [
        Index(value = ["budget_id"]),
        Index(value = ["deleted_at"]),
    ]
)
data class CategoryGroupEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "budget_id") val budgetId: String,
    val name: String,
    /** One of "income", "expense", "savings". */
    val kind: String,
    @ColumnInfo(name = "sort_order") val sortOrder: Int = 0,
    val version: Int = 1,
    @ColumnInfo(name = "created_at") val createdAt: String = "",
    @ColumnInfo(name = "updated_at") val updatedAt: String = "",
    @ColumnInfo(name = "deleted_at") val deletedAt: String? = null,
)

@Entity(
    tableName = "line_items",
    indices = [
        Index(value = ["budget_id"]),
        Index(value = ["group_id"]),
        Index(value = ["deleted_at"]),
    ]
)
data class LineItemEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "budget_id") val budgetId: String,
    @ColumnInfo(name = "group_id") val groupId: String,
    val name: String,
    @ColumnInfo(name = "planned_cents") val plannedCents: Long = 0L,
    @ColumnInfo(name = "is_sinking_fund") val isSinkingFund: Boolean = false,
    @ColumnInfo(name = "sinking_target_cents") val sinkingTargetCents: Long? = null,
    @ColumnInfo(name = "sinking_carryover_cents") val sinkingCarryoverCents: Long = 0L,
    @ColumnInfo(name = "due_day") val dueDay: Int? = null,
    @ColumnInfo(name = "recurring_bill_id") val recurringBillId: String? = null,
    @ColumnInfo(name = "sort_order") val sortOrder: Int = 0,
    val version: Int = 1,
    @ColumnInfo(name = "created_at") val createdAt: String = "",
    @ColumnInfo(name = "updated_at") val updatedAt: String = "",
    @ColumnInfo(name = "deleted_at") val deletedAt: String? = null,
    @ColumnInfo(name = "auto_remainder") val autoRemainder: Boolean = false,
    @ColumnInfo(name = "archived_at") val archivedAt: String? = null,
)

@Entity(
    tableName = "transactions",
    indices = [
        Index(value = ["budget_id"]),
        Index(value = ["occurred_on"]),
        Index(value = ["deleted_at"]),
    ]
)
data class TransactionEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "budget_id") val budgetId: String,
    /** One of "income", "expense", "refund" (refunds offset expense/savings spending). */
    val kind: String,
    /** ISO local date YYYY-MM-DD. */
    @ColumnInfo(name = "occurred_on") val occurredOn: String,
    val merchant: String? = null,
    val memo: String? = null,
    @ColumnInfo(name = "total_cents") val totalCents: Long,
    @ColumnInfo(name = "is_transfer") val isTransfer: Boolean = false,
    @ColumnInfo(name = "is_pending") val isPending: Boolean = false,
    @ColumnInfo(name = "simplefin_account_id") val simplefinAccountId: String? = null,
    @ColumnInfo(name = "import_hash") val importHash: String? = null,
    val version: Int = 1,
    @ColumnInfo(name = "created_at") val createdAt: String = "",
    @ColumnInfo(name = "updated_at") val updatedAt: String = "",
    @ColumnInfo(name = "deleted_at") val deletedAt: String? = null,
)

@Entity(
    tableName = "transaction_splits",
    foreignKeys = [
        ForeignKey(
            entity = TransactionEntity::class,
            parentColumns = ["id"],
            childColumns = ["transaction_id"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
    indices = [
        Index(value = ["transaction_id"]),
        Index(value = ["line_item_id"]),
    ]
)
data class TransactionSplitEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "transaction_id") val transactionId: String,
    @ColumnInfo(name = "line_item_id") val lineItemId: String,
    @ColumnInfo(name = "amount_cents") val amountCents: Long,
    val memo: String? = null,
    @ColumnInfo(name = "line_item_name_snapshot") val lineItemNameSnapshot: String? = null,
    @ColumnInfo(name = "category_group_name_snapshot") val categoryGroupNameSnapshot: String? = null,
)

data class TransactionWithSplits(
    @Embedded val transaction: TransactionEntity,
    @Relation(
        parentColumn = "id",
        entityColumn = "transaction_id",
    )
    val splits: List<TransactionSplitEntity>,
)

@Entity(
    tableName = "recurring_bills",
    indices = [
        Index(value = ["deleted_at"]),
    ]
)
data class RecurringBillEntity(
    @PrimaryKey val id: String,
    val name: String,
    @ColumnInfo(name = "category_group_name") val categoryGroupName: String? = null,
    @ColumnInfo(name = "amount_cents") val amountCents: Long,
    @ColumnInfo(name = "due_day") val dueDay: Int,
    @ColumnInfo(name = "is_active") val isActive: Boolean = true,
    val version: Int = 1,
    @ColumnInfo(name = "created_at") val createdAt: String = "",
    @ColumnInfo(name = "updated_at") val updatedAt: String = "",
    @ColumnInfo(name = "deleted_at") val deletedAt: String? = null,
    /** One of "monthly", "semi_annual", "annual". */
    val cadence: String = "monthly",
    @ColumnInfo(name = "due_month") val dueMonth: Int? = null,
    @ColumnInfo(name = "last_paid_amount_cents") val lastPaidAmountCents: Long? = null,
    /** Designated budget line item (inside categoryGroupName); null = line item named after the bill. */
    @ColumnInfo(name = "line_item_name") val lineItemName: String? = null,
)

@Entity(
    tableName = "merchant_rules",
    indices = [
        Index(value = ["merchant_pattern"]),
    ]
)
data class MerchantRuleEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "merchant_pattern") val merchantPattern: String,
    /** One of "contains", "exact". */
    @ColumnInfo(name = "match_type") val matchType: String = "contains",
    @ColumnInfo(name = "category_group_name") val categoryGroupName: String,
    @ColumnInfo(name = "line_item_name") val lineItemName: String,
    @ColumnInfo(name = "created_at") val createdAt: String = "",
    @ColumnInfo(name = "updated_at") val updatedAt: String = "",
)

@Entity(tableName = "sync_state")
data class SyncStateEntity(
    @PrimaryKey val id: Int = SINGLETON_ID,
    @ColumnInfo(name = "last_seq") val lastSeq: Long = 0L,
    @ColumnInfo(name = "last_synced_at_epoch_ms") val lastSyncedAtEpochMs: Long? = null,
    @ColumnInfo(name = "last_error") val lastError: String? = null,
) {
    companion object {
        const val SINGLETON_ID = 1
    }
}

object MutationOperation {
    const val CREATE = "CREATE"
    const val UPDATE = "UPDATE"
    const val DELETE = "DELETE"
    const val REORDER = "REORDER"
    const val ACTION = "ACTION"
}

object MutationStatus {
    const val PENDING = "PENDING"
    const val CONFLICT = "CONFLICT"
    const val FAILED = "FAILED"
}

@Entity(
    tableName = "pending_mutations",
    indices = [
        Index(value = ["status", "created_at_epoch_ms"]),
        Index(value = ["entity_type", "entity_id"]),
    ]
)
data class PendingMutationEntity(
    @PrimaryKey val id: String,
    @ColumnInfo(name = "entity_type") val entityType: String,
    @ColumnInfo(name = "entity_id") val entityId: String,
    val operation: String,
    val endpoint: String,
    @ColumnInfo(name = "http_method") val httpMethod: String,
    @ColumnInfo(name = "payload_json") val payloadJson: String? = null,
    @ColumnInfo(name = "base_version") val baseVersion: Int? = null,
    @ColumnInfo(name = "base_updated_at") val baseUpdatedAt: String? = null,
    @ColumnInfo(name = "created_at_epoch_ms") val createdAtEpochMs: Long,
    val status: String = MutationStatus.PENDING,
    @ColumnInfo(name = "retry_count") val retryCount: Int = 0,
    @ColumnInfo(name = "error_message") val errorMessage: String? = null,
    @ColumnInfo(name = "server_snapshot_json") val serverSnapshotJson: String? = null,
)
