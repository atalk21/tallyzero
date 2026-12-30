package com.tallyzero.app.core.sync

import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.MerchantRuleEntity
import com.tallyzero.app.core.db.RecurringBillEntity
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.network.BudgetDetailDto
import com.tallyzero.app.core.network.CategoryGroupDto
import com.tallyzero.app.core.network.LineItemDto
import com.tallyzero.app.core.network.MerchantRuleDto
import com.tallyzero.app.core.network.RecurringBillDto
import com.tallyzero.app.core.network.TransactionDto
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

object SyncMappers {
    private fun JsonObject.str(key: String): String? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.contentOrNull
    }

    private fun JsonObject.reqStr(key: String, fallback: String = ""): String = str(key) ?: fallback

    private fun JsonObject.intVal(key: String, fallback: Int = 0): Int {
        val el = this[key] ?: return fallback
        if (el is JsonNull) return fallback
        return (el as? JsonPrimitive)?.intOrNull ?: fallback
    }

    private fun JsonObject.intOrNull(key: String): Int? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.intOrNull
    }

    private fun JsonObject.longVal(key: String, fallback: Long = 0L): Long {
        val el = this[key] ?: return fallback
        if (el is JsonNull) return fallback
        return (el as? JsonPrimitive)?.longOrNull ?: fallback
    }

    private fun JsonObject.longOrNull(key: String): Long? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.longOrNull
    }

    private fun JsonObject.boolVal(key: String, fallback: Boolean = false): Boolean {
        val el = this[key] ?: return fallback
        if (el is JsonNull) return fallback
        return (el as? JsonPrimitive)?.booleanOrNull ?: fallback
    }

    fun budgetFromDetail(dto: BudgetDetailDto): BudgetEntity = BudgetEntity(
        id = dto.id,
        year = dto.year,
        month = dto.month,
        currencyCode = dto.currencyCode,
        startingCheckingBalanceCents = dto.startingCheckingBalanceCents,
        periodStartDate = dto.periodStartDate,
        version = dto.version,
        createdAt = dto.createdAt,
        updatedAt = dto.updatedAt,
        deletedAt = null,
    )

    fun groupFromDto(dto: CategoryGroupDto): CategoryGroupEntity = CategoryGroupEntity(
        id = dto.id,
        budgetId = dto.budgetId,
        name = dto.name,
        kind = dto.kind,
        sortOrder = dto.sortOrder,
        version = dto.version,
        createdAt = dto.createdAt,
        updatedAt = dto.updatedAt,
        deletedAt = null,
    )

    fun lineItemFromDto(dto: LineItemDto): LineItemEntity = LineItemEntity(
        id = dto.id,
        budgetId = dto.budgetId,
        groupId = dto.groupId,
        name = dto.name,
        plannedCents = dto.plannedCents,
        isSinkingFund = dto.isSinkingFund,
        sinkingTargetCents = dto.sinkingTargetCents,
        sinkingCarryoverCents = dto.sinkingCarryoverCents,
        dueDay = dto.dueDay,
        recurringBillId = dto.recurringBillId,
        autoRemainder = dto.autoRemainder,
        archivedAt = dto.archivedAt,
        sortOrder = dto.sortOrder,
        version = dto.version,
        createdAt = dto.createdAt,
        updatedAt = dto.updatedAt,
        deletedAt = null,
    )

    fun transactionFromDto(dto: TransactionDto): Pair<TransactionEntity, List<TransactionSplitEntity>> {
        val tx = TransactionEntity(
            id = dto.id,
            budgetId = dto.budgetId,
            kind = dto.kind,
            occurredOn = dto.occurredOn,
            merchant = dto.merchant,
            memo = dto.memo,
            totalCents = dto.totalCents,
            isTransfer = dto.isTransfer,
            isPending = dto.isPending,
            importHash = dto.importHash,
            version = dto.version,
            createdAt = dto.createdAt,
            updatedAt = dto.updatedAt,
            deletedAt = null,
        )
        val splits = dto.splits.map { s ->
            TransactionSplitEntity(
                id = s.id,
                transactionId = dto.id,
                lineItemId = s.lineItemId,
                amountCents = s.amountCents,
                memo = s.memo,
                lineItemNameSnapshot = s.lineItemName,
                categoryGroupNameSnapshot = s.groupName,
            )
        }
        return tx to splits
    }

    fun recurringFromDto(dto: RecurringBillDto): RecurringBillEntity = RecurringBillEntity(
        id = dto.id,
        name = dto.name,
        categoryGroupName = dto.categoryGroupName,
        amountCents = dto.amountCents,
        dueDay = dto.dueDay,
        cadence = dto.cadence,
        dueMonth = dto.dueMonth,
        lastPaidAmountCents = dto.lastPaidAmountCents,
        lineItemName = dto.lineItemName?.trim()?.ifBlank { null },
        isActive = dto.isActive,
        version = dto.version,
        createdAt = dto.createdAt,
        updatedAt = dto.updatedAt,
        deletedAt = null,
    )

    fun merchantRuleFromDto(dto: MerchantRuleDto): MerchantRuleEntity = MerchantRuleEntity(
        id = dto.id,
        merchantPattern = dto.merchantPattern,
        matchType = dto.matchType,
        categoryGroupName = dto.categoryGroupName,
        lineItemName = dto.lineItemName,
        createdAt = dto.createdAt,
        updatedAt = dto.updatedAt,
    )

    // Sync feed (/api/v1/sync/changes) raw record mappers
    fun budgetFromSyncRecord(record: JsonObject): BudgetEntity = BudgetEntity(
        id = record.reqStr("id"),
        year = record.intVal("year"),
        month = record.intVal("month"),
        currencyCode = record.reqStr("currency_code", "USD"),
        startingCheckingBalanceCents = record.longVal("starting_checking_balance_cents", 0L),
        periodStartDate = record.str("period_start_date"),
        version = record.intVal("version", 1),
        createdAt = record.reqStr("created_at"),
        updatedAt = record.reqStr("updated_at"),
        deletedAt = record.str("deleted_at"),
    )

    fun groupFromSyncRecord(record: JsonObject): CategoryGroupEntity = CategoryGroupEntity(
        id = record.reqStr("id"),
        budgetId = record.reqStr("budget_id"),
        name = record.reqStr("name"),
        kind = record.reqStr("kind", "expense"),
        sortOrder = record.intVal("sort_order", 0),
        version = record.intVal("version", 1),
        createdAt = record.reqStr("created_at"),
        updatedAt = record.reqStr("updated_at"),
        deletedAt = record.str("deleted_at"),
    )

    fun lineItemFromSyncRecord(record: JsonObject): LineItemEntity = LineItemEntity(
        id = record.reqStr("id"),
        budgetId = record.reqStr("budget_id"),
        groupId = record.reqStr("group_id"),
        name = record.reqStr("name"),
        plannedCents = record.longVal("planned_cents", 0L),
        isSinkingFund = record.boolVal("is_sinking_fund", false),
        sinkingTargetCents = record.longOrNull("sinking_target_cents"),
        sinkingCarryoverCents = record.longVal("sinking_carryover_cents", 0L),
        dueDay = record.intOrNull("due_day"),
        recurringBillId = record.str("recurring_bill_id"),
        autoRemainder = record.boolVal("auto_remainder", false),
        archivedAt = record.str("archived_at"),
        sortOrder = record.intVal("sort_order", 0),
        version = record.intVal("version", 1),
        createdAt = record.reqStr("created_at"),
        updatedAt = record.reqStr("updated_at"),
        deletedAt = record.str("deleted_at"),
    )

    fun recurringFromSyncRecord(record: JsonObject): RecurringBillEntity = RecurringBillEntity(
        id = record.reqStr("id"),
        name = record.reqStr("name"),
        categoryGroupName = record.str("category_group_name"),
        amountCents = record.longVal("amount_cents", 0L),
        dueDay = record.intVal("due_day", 1),
        cadence = record.reqStr("cadence", "monthly"),
        dueMonth = record.intOrNull("due_month"),
        lastPaidAmountCents = record.longOrNull("last_paid_amount_cents"),
        lineItemName = record.str("line_item_name")?.trim()?.ifBlank { null },
        isActive = record.boolVal("is_active", true),
        version = record.intVal("version", 1),
        createdAt = record.reqStr("created_at"),
        updatedAt = record.reqStr("updated_at"),
        deletedAt = record.str("deleted_at"),
    )

    fun transactionFromSyncRecord(record: JsonObject): Pair<TransactionEntity, List<TransactionSplitEntity>> {
        val txId = record.reqStr("id")
        val tx = TransactionEntity(
            id = txId,
            budgetId = record.reqStr("budget_id"),
            kind = record.reqStr("kind", "expense"),
            occurredOn = record.reqStr("occurred_on"),
            merchant = record.str("merchant"),
            memo = record.str("memo"),
            totalCents = record.longVal("total_cents", 0L),
            isTransfer = record.boolVal("is_transfer", false),
            isPending = record.boolVal("is_pending", false),
            simplefinAccountId = record.str("simplefin_account_id"),
            importHash = record.str("import_hash"),
            version = record.intVal("version", 1),
            createdAt = record.reqStr("created_at"),
            updatedAt = record.reqStr("updated_at"),
            deletedAt = record.str("deleted_at"),
        )
        val splitsArray: JsonArray = (record["splits"] as? JsonArray) ?: JsonArray(emptyList())
        val splits = splitsArray.mapNotNull { el ->
            val obj = runCatching { el.jsonObject }.getOrNull() ?: return@mapNotNull null
            TransactionSplitEntity(
                id = obj.reqStr("id"),
                transactionId = obj.reqStr("transaction_id", txId),
                lineItemId = obj.reqStr("line_item_id"),
                amountCents = obj.longVal("amount_cents", 0L),
                memo = obj.str("memo"),
                lineItemNameSnapshot = obj.str("line_item_name_snapshot"),
                categoryGroupNameSnapshot = obj.str("category_group_name_snapshot"),
            )
        }
        return tx to splits
    }
}
