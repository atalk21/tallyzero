package com.tallyzero.app

import com.tallyzero.app.feature.transactions.SplitDraft
import com.tallyzero.app.feature.transactions.SplitValidationResult
import com.tallyzero.app.feature.transactions.SplitValidator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitValidatorTest {

    @Test
    fun balancedSingleAndMultiSplitsAreValid() {
        val single = SplitValidator.validate(
            totalCents = 4250L,
            splits = listOf(SplitDraft("item-1", 4250L)),
        )
        assertEquals(SplitValidationResult.Valid, single)
        assertEquals(0L, SplitValidator.remainingCents(4250L, listOf(SplitDraft("item-1", 4250L))))

        val multiSplits = listOf(
            SplitDraft("item-1", 3000L),
            SplitDraft("item-2", 1250L),
        )
        val multi = SplitValidator.validate(totalCents = 4250L, splits = multiSplits)
        assertEquals(SplitValidationResult.Valid, multi)
        assertEquals(0L, SplitValidator.remainingCents(4250L, multiSplits))
    }

    @Test
    fun underAssignedReportsExactRemainingCents() {
        val splits = listOf(
            SplitDraft("item-1", 2000L),
            SplitDraft("item-2", 1500L),
        )
        val result = SplitValidator.validate(totalCents = 5000L, splits = splits)
        assertTrue(result is SplitValidationResult.Invalid)
        val invalid = result as SplitValidationResult.Invalid
        assertEquals(1500L, invalid.remainingCents)
        assertTrue(invalid.reason.contains("$15.00"))
    }

    @Test
    fun overAssignedReportsNegativeRemainingCents() {
        val splits = listOf(
            SplitDraft("item-1", 3000L),
            SplitDraft("item-2", 2500L),
        )
        val result = SplitValidator.validate(totalCents = 5000L, splits = splits)
        assertTrue(result is SplitValidationResult.Invalid)
        val invalid = result as SplitValidationResult.Invalid
        assertEquals(-500L, invalid.remainingCents)
        assertTrue(invalid.reason.contains("$5.00"))
    }

    @Test
    fun emptyZeroOrMissingLineItemSplitsAreRejected() {
        val empty = SplitValidator.validate(totalCents = 1000L, splits = emptyList())
        assertTrue(empty is SplitValidationResult.Invalid)
        assertEquals(1000L, (empty as SplitValidationResult.Invalid).remainingCents)

        val zeroSplit = SplitValidator.validate(
            totalCents = 1000L,
            splits = listOf(SplitDraft("item-1", 1000L), SplitDraft("item-2", 0L)),
        )
        assertTrue(zeroSplit is SplitValidationResult.Invalid)

        val blankItem = SplitValidator.validate(
            totalCents = 1000L,
            splits = listOf(SplitDraft("   ", 1000L)),
        )
        assertTrue(blankItem is SplitValidationResult.Invalid)

        val zeroTotal = SplitValidator.validate(
            totalCents = 0L,
            splits = listOf(SplitDraft("item-1", 0L)),
        )
        assertTrue(zeroTotal is SplitValidationResult.Invalid)
    }
}
