package com.tallyzero.app.feature.budget

import com.tallyzero.app.core.db.BudgetEntity
import com.tallyzero.app.core.db.CategoryGroupEntity
import com.tallyzero.app.core.db.LineItemEntity
import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionWithSplits

data class ComputedLineItem(
    val entity: LineItemEntity,
    val groupKind: String,
    val actualCents: Long,
    val remainingCents: Long,
    val sinkingAvailableCents: Long?,
    val transactionCount: Int,
    val isArchived: Boolean = entity.archivedAt != null,
)

data class ComputedCategoryGroup(
    val entity: CategoryGroupEntity,
    val plannedCents: Long,
    val actualCents: Long,
    val remainingCents: Long,
    val items: List<ComputedLineItem>,
)

data class ComputedBudget(
    val budget: BudgetEntity,
    val groups: List<ComputedCategoryGroup>,
    val plannedIncomeCents: Long,
    val plannedExpenseCents: Long,
    val plannedSavingsCents: Long,
    val plannedOutflowCents: Long,
    val leftToBudgetCents: Long,
    /** One of "zeroed", "unassigned", "over_allocated". */
    val status: String,
    val actualIncomeCents: Long,
    val actualSpentCents: Long,
    val transferInCents: Long,
    val transferOutCents: Long,
    val netTransfersCents: Long,
    val checkingBalanceCents: Long,
    val transactionCount: Int,
)

data class LineItemActuals(
    val actualCents: Long,
    val transactionCount: Int,
)

data class ItemTransactionRow(
    val transaction: TransactionEntity,
    val txWithSplits: TransactionWithSplits,
    val splitAmountCents: Long,
    val splitMemo: String?,
    val isSplitTransaction: Boolean,
)

/**
 * Pure integer-cent budget calculations matching Phase 1 backend/app/services/budgets.py.
 * All money math uses Long cents — never Float or Double.
 */
object BudgetCalculations {

    /**
     * Signed contribution of one split toward its line item's actual.
     * Transfers contribute nothing; refunds subtract so actuals are net of refunds.
     * Shared by [computeBudget] and the Budget Item detail screen so they cannot drift.
     */
    fun signedSplitActualCents(kind: String, isTransfer: Boolean, amountCents: Long): Long = when {
        isTransfer -> 0L
        kind == "refund" -> -amountCents
        else -> amountCents
    }

    /**
     * Actual and transaction count for one line item across [transactions]
     * (deleted transactions are ignored; each transaction counts once even if split).
     */
    fun lineItemActuals(
        lineItemId: String,
        transactions: List<TransactionWithSplits>,
    ): LineItemActuals {
        var actual = 0L
        var count = 0
        for (txWithSplits in transactions) {
            val tx = txWithSplits.transaction
            if (tx.deletedAt != null) continue
            val matching = txWithSplits.splits.filter { it.lineItemId == lineItemId }
            if (matching.isEmpty()) continue
            count++
            for (split in matching) {
                actual += signedSplitActualCents(tx.kind, tx.isTransfer, split.amountCents)
            }
        }
        return LineItemActuals(actualCents = actual, transactionCount = count)
    }

    /**
     * Builds the [ComputedLineItem] shown on the Budget Item detail screen,
     * using the same signed actuals as [computeBudget].
     */
    fun computeLineItem(
        item: LineItemEntity,
        groupKind: String,
        transactions: List<TransactionWithSplits>,
    ): ComputedLineItem {
        val actuals = lineItemActuals(item.id, transactions)
        val actual = actuals.actualCents
        return ComputedLineItem(
            entity = item,
            groupKind = groupKind,
            actualCents = actual,
            remainingCents = item.plannedCents - actual,
            sinkingAvailableCents = if (item.isSinkingFund) {
                item.sinkingCarryoverCents + item.plannedCents - actual
            } else {
                null
            },
            transactionCount = actuals.transactionCount,
        )
    }

    fun statusFor(leftToBudgetCents: Long): String = when {
        leftToBudgetCents == 0L -> "zeroed"
        leftToBudgetCents > 0L -> "unassigned"
        else -> "over_allocated"
    }

    /**
     * Pure helper for local optimistic recalculation of the budget's single auto-remainder
     * expense/savings line item:
     *   autoRemainderItem.plannedCents = max(0L, plannedIncome - otherOutflows)
     */
    fun recomputeAutoRemainder(
        groups: List<CategoryGroupEntity>,
        lineItems: List<LineItemEntity>,
    ): List<LineItemEntity> {
        val groupKindById = groups.filter { it.deletedAt == null }.associate { it.id to it.kind }
        val activeItems = lineItems.filter { it.deletedAt == null && it.archivedAt == null }
        val autoItem = activeItems.firstOrNull {
            it.autoRemainder && groupKindById[it.groupId] != "income"
        } ?: return lineItems

        var plannedIncome = 0L
        var otherOutflows = 0L
        for (item in activeItems) {
            val kind = groupKindById[item.groupId] ?: continue
            if (kind == "income") {
                plannedIncome += item.plannedCents
            } else if (item.id != autoItem.id) {
                otherOutflows += item.plannedCents
            }
        }
        val computedMargin = maxOf(0L, plannedIncome - otherOutflows)
        if (autoItem.plannedCents == computedMargin) return lineItems
        return lineItems.map { item ->
            if (item.id == autoItem.id) item.copy(plannedCents = computedMargin) else item
        }
    }

    fun computeBudget(
        budget: BudgetEntity,
        groups: List<CategoryGroupEntity>,
        lineItems: List<LineItemEntity>,
        transactions: List<TransactionWithSplits>,
    ): ComputedBudget {
        val liveTx = transactions.filter { it.transaction.deletedAt == null && it.transaction.budgetId == budget.id }

        // Per-line-item actuals: signed split amounts for live, non-transfer transactions (refunds negative).
        val actualByLineItem = mutableMapOf<String, Long>()
        val txCountByLineItem = mutableMapOf<String, Int>()

        var actualIncome = 0L
        var actualSpent = 0L
        var transferIn = 0L
        var transferOut = 0L

        for (txWithSplits in liveTx) {
            val tx = txWithSplits.transaction
            if (tx.isTransfer) {
                when (tx.kind) {
                    "income" -> transferIn += tx.totalCents
                    "expense" -> transferOut += tx.totalCents
                }
            } else {
                when (tx.kind) {
                    "income" -> actualIncome += tx.totalCents
                    "expense" -> actualSpent += tx.totalCents
                    // Refunds offset spending and add back to checking; they are never income.
                    "refund" -> actualSpent -= tx.totalCents
                }
            }

            val seenItemsInTx = mutableSetOf<String>()
            for (split in txWithSplits.splits) {
                // Refund splits subtract, so the line item's actual is net of refunds; transfers add nothing.
                actualByLineItem[split.lineItemId] =
                    (actualByLineItem[split.lineItemId] ?: 0L) +
                        signedSplitActualCents(tx.kind, tx.isTransfer, split.amountCents)
                if (seenItemsInTx.add(split.lineItemId)) {
                    txCountByLineItem[split.lineItemId] =
                        (txCountByLineItem[split.lineItemId] ?: 0) + 1
                }
            }
        }

        val liveGroups = groups
            .filter { it.deletedAt == null && it.budgetId == budget.id }
            .sortedWith(compareBy<CategoryGroupEntity> { it.sortOrder }.thenBy { it.name.lowercase() })

        val itemsByGroup = lineItems
            .filter { it.deletedAt == null && it.budgetId == budget.id }
            .groupBy { it.groupId }

        var plannedIncome = 0L
        var plannedExpense = 0L
        var plannedSavings = 0L

        val computedGroups = liveGroups.map { group ->
            val groupItems = itemsByGroup[group.id]
                .orEmpty()
                .sortedWith(
                    compareBy<LineItemEntity> { it.archivedAt != null }
                        .thenBy { it.sortOrder }
                        .thenBy { it.name.lowercase() }
                )

            var groupPlanned = 0L
            var groupActual = 0L

            val computedItems = groupItems.mapNotNull { item ->
                val actual = actualByLineItem[item.id] ?: 0L
                val txCount = txCountByLineItem[item.id] ?: 0
                val isArchived = item.archivedAt != null
                // Hide archived line items that have no historical activity in this month
                if (isArchived && actual == 0L && txCount == 0) {
                    return@mapNotNull null
                }
                val effectivePlanned = if (isArchived) 0L else item.plannedCents
                val remaining = effectivePlanned - actual
                val sinkingAvailable = if (item.isSinkingFund && !isArchived) {
                    item.sinkingCarryoverCents + effectivePlanned - actual
                } else {
                    null
                }
                groupPlanned += effectivePlanned
                groupActual += actual

                ComputedLineItem(
                    entity = item,
                    groupKind = group.kind,
                    actualCents = actual,
                    remainingCents = remaining,
                    sinkingAvailableCents = sinkingAvailable,
                    transactionCount = txCount,
                    isArchived = isArchived,
                )
            }

            when (group.kind) {
                "income" -> plannedIncome += groupPlanned
                "expense" -> plannedExpense += groupPlanned
                "savings" -> plannedSavings += groupPlanned
            }

            ComputedCategoryGroup(
                entity = group,
                plannedCents = groupPlanned,
                actualCents = groupActual,
                remainingCents = groupPlanned - groupActual,
                items = computedItems,
            )
        }

        val plannedOutflow = plannedExpense + plannedSavings
        val leftToBudget = plannedIncome - plannedOutflow
        val netTransfers = transferIn - transferOut
        val checkingBalance = budget.startingCheckingBalanceCents + actualIncome - actualSpent + netTransfers

        return ComputedBudget(
            budget = budget,
            groups = computedGroups,
            plannedIncomeCents = plannedIncome,
            plannedExpenseCents = plannedExpense,
            plannedSavingsCents = plannedSavings,
            plannedOutflowCents = plannedOutflow,
            leftToBudgetCents = leftToBudget,
            status = statusFor(leftToBudget),
            actualIncomeCents = actualIncome,
            actualSpentCents = actualSpent,
            transferInCents = transferIn,
            transferOutCents = transferOut,
            netTransfersCents = netTransfers,
            checkingBalanceCents = checkingBalance,
            transactionCount = liveTx.size,
        )
    }

    /**
     * Returns all non-deleted transactions that include a split for [lineItemId],
     * sorted newest first, preserving split-specific amount & badges.
     */
    fun transactionsForLineItem(
        lineItemId: String,
        transactions: List<TransactionWithSplits>,
    ): List<ItemTransactionRow> {
        val rows = mutableListOf<ItemTransactionRow>()
        for (txWithSplits in transactions) {
            val tx = txWithSplits.transaction
            if (tx.deletedAt != null) continue
            val matchingSplits = txWithSplits.splits.filter { it.lineItemId == lineItemId }
            if (matchingSplits.isEmpty()) continue
            val splitSum = matchingSplits.fold(0L) { acc, s -> acc + s.amountCents }
            val splitMemo = matchingSplits.firstOrNull { !it.memo.isNullOrBlank() }?.memo
            rows.add(
                ItemTransactionRow(
                    transaction = tx,
                    txWithSplits = txWithSplits,
                    splitAmountCents = splitSum,
                    splitMemo = splitMemo,
                    isSplitTransaction = txWithSplits.splits.size > 1,
                )
            )
        }
        return rows.sortedWith(
            compareByDescending<ItemTransactionRow> { it.transaction.occurredOn }
                .thenByDescending { it.transaction.createdAt }
        )
    }
}
