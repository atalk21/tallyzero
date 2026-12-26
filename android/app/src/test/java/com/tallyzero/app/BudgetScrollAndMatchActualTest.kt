package com.tallyzero.app

import com.tallyzero.app.feature.budget.BudgetScrollMemory
import com.tallyzero.app.feature.budget.MatchActual
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BudgetScrollAndMatchActualTest {
    @Test
    fun returningToTheSameMonthKeepsScroll() {
        val december = BudgetScrollMemory.monthKey(2026, 12)
        assertFalse(BudgetScrollMemory.shouldResetScroll(null, december))
        assertFalse(BudgetScrollMemory.shouldResetScroll(december, december))
    }

    @Test
    fun changingMonthResetsScroll() {
        val december = BudgetScrollMemory.monthKey(2026, 12)
        val january = BudgetScrollMemory.monthKey(2027, 1)
        assertTrue(BudgetScrollMemory.shouldResetScroll(december, january))
    }

    @Test
    fun matchActualUsesIntegerCentsAndClampsNegativeActual() {
        assertEquals(544L, MatchActual.plannedCentsForActual(544L))
        assertEquals(0L, MatchActual.plannedCentsForActual(-24L))
        assertTrue(MatchActual.alreadyMatches(544L, 544L))
        assertFalse(MatchActual.alreadyMatches(500L, 544L))
        assertTrue(MatchActual.alreadyMatches(0L, -24L))
        assertFalse(MatchActual.alreadyMatches(24L, -24L))
    }
}
