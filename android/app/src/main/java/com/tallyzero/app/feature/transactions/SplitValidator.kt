package com.tallyzero.app.feature.transactions

import com.tallyzero.app.core.db.TransactionEntity
import com.tallyzero.app.core.db.TransactionSplitEntity
import com.tallyzero.app.core.model.MoneyFormat

data class SplitDraft(
    val lineItemId: String,
    val amountCents: Long,
    val memo: String? = null,
)

sealed interface SplitValidationResult {
    data object Valid : SplitValidationResult
    data class Invalid(
        val reason: String,
        val remainingCents: Long,
    ) : SplitValidationResult
}

/**
 * Pure integer-cent split validation, auto-remainder split rebalancing, and
 * uncategorized transaction detection matching Phase 1 backend rules.
 * Never uses floating-point arithmetic.
 */
object SplitValidator {

    private val UNCATEGORIZED_LINE_NAMES = setOf("uncategorized", "unassigned income")

    fun remainingCents(totalCents: Long, splits: List<SplitDraft>): Long {
        val assigned = splits.fold(0L) { acc, split -> acc + split.amountCents }
        return totalCents - assigned
    }

    /**
     * Automatically fills the last split row with the remaining balance:
     *   last = max(0L, totalCents - sum(earlierSplits))
     * Pure integer-cent math. Returns [splits] unchanged if empty.
     */
    fun rebalanceLastSplit(totalCents: Long, splits: List<SplitDraft>): List<SplitDraft> {
        if (splits.isEmpty()) return splits
        val safeTotal = maxOf(0L, totalCents)
        if (splits.size == 1) {
            return listOf(splits[0].copy(amountCents = safeTotal))
        }
        val earlierSum = splits.dropLast(1).fold(0L) { acc, s -> acc + maxOf(0L, s.amountCents) }
        val remainder = maxOf(0L, safeTotal - earlierSum)
        return splits.dropLast(1) + splits.last().copy(amountCents = remainder)
    }

    /**
     * Returns true when a non-transfer transaction has no splits or has any split
     * pointing to "Uncategorized" / "Unassigned Income".
     */
    fun isUncategorizedTransaction(
        tx: TransactionEntity,
        splits: List<TransactionSplitEntity>,
        lineItemNamesById: Map<String, String>,
    ): Boolean {
        if (tx.isTransfer) return false
        if (splits.isEmpty()) return true
        return splits.any { split ->
            val resolvedName = (lineItemNamesById[split.lineItemId] ?: split.lineItemNameSnapshot)
                ?.trim()
                ?.lowercase()
            resolvedName == null || resolvedName in UNCATEGORIZED_LINE_NAMES
        }
    }

    const val KIND_INCOME = "income"
    const val KIND_EXPENSE = "expense"
    const val KIND_REFUND = "refund"

    /** Income transactions go to income line items; expenses and refunds go to expense/savings items. */
    fun isLineItemCompatible(txKind: String, groupKind: String): Boolean =
        if (txKind == KIND_INCOME) groupKind == "income" else groupKind != "income"

    /** Returns the line item ids of [splitLineItemIds] that are incompatible with [txKind]. */
    fun incompatibleLineItemIds(
        txKind: String,
        splitLineItemIds: List<String>,
        groupKindByLineItemId: Map<String, String>,
    ): Set<String> = splitLineItemIds.filterTo(mutableSetOf()) { id ->
        val gk = groupKindByLineItemId[id]
        gk != null && !isLineItemCompatible(txKind, gk)
    }

    /**
     * When switching a transaction to [newKind], clears (sets to "") every split row whose line item
     * is known to be incompatible with the new kind. Unknown ids (e.g. retired items) are kept.
     */
    fun clearIncompatibleSelections(
        newKind: String,
        selectedLineItemIds: List<String>,
        groupKindByLineItemId: Map<String, String>,
    ): List<String> = selectedLineItemIds.map { id ->
        val gk = groupKindByLineItemId[id]
        if (gk != null && !isLineItemCompatible(newKind, gk)) "" else id
    }

    /** Refunds are never liquidity transfers. */
    fun effectiveIsTransfer(txKind: String, isTransfer: Boolean): Boolean =
        if (txKind == KIND_REFUND) false else isTransfer

    /**
     * Validates the transaction kind and its kind-specific rules, matching the Phase 1 backend:
     *   - kind must be income, expense or refund
     *   - a refund cannot be a liquidity transfer
     *   - splits must target income items for income, expense/savings items for expense and refund
     * Returns an error message, or null when valid.
     */
    fun validateKind(
        txKind: String,
        isTransfer: Boolean,
        splits: List<SplitDraft>,
        groupKindByLineItemId: Map<String, String>,
    ): String? {
        if (txKind != KIND_INCOME && txKind != KIND_EXPENSE && txKind != KIND_REFUND) {
            return "Transaction type must be expense, income or refund"
        }
        if (txKind == KIND_REFUND && isTransfer) {
            return "A refund cannot be marked as a liquidity transfer"
        }
        for (split in splits) {
            val gk = groupKindByLineItemId[split.lineItemId] ?: continue
            if (!isLineItemCompatible(txKind, gk)) {
                return if (txKind == KIND_INCOME) {
                    "An income transaction can only be assigned to an income line item"
                } else {
                    "A $txKind transaction can only be assigned to an expense or savings line item"
                }
            }
        }
        return null
    }

    fun validate(totalCents: Long, splits: List<SplitDraft>): SplitValidationResult {
        val remaining = remainingCents(totalCents, splits)
        if (totalCents <= 0L) {
            return SplitValidationResult.Invalid(
                reason = "Total amount must be greater than $0.00",
                remainingCents = remaining,
            )
        }
        if (splits.isEmpty()) {
            return SplitValidationResult.Invalid(
                reason = "Add at least one line item split",
                remainingCents = totalCents,
            )
        }
        if (splits.any { it.lineItemId.isBlank() }) {
            return SplitValidationResult.Invalid(
                reason = "Choose a line item for every split",
                remainingCents = remaining,
            )
        }
        if (splits.any { it.amountCents <= 0L }) {
            return SplitValidationResult.Invalid(
                reason = "Every split amount must be greater than $0.00",
                remainingCents = remaining,
            )
        }
        if (remaining > 0L) {
            return SplitValidationResult.Invalid(
                reason = "Remaining to assign: ${MoneyFormat.formatCents(remaining)}",
                remainingCents = remaining,
            )
        }
        if (remaining < 0L) {
            return SplitValidationResult.Invalid(
                reason = "Over-assigned by ${MoneyFormat.formatCents(-remaining)}",
                remainingCents = remaining,
            )
        }
        return SplitValidationResult.Valid
    }
}
