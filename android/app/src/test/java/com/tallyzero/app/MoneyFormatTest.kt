package com.tallyzero.app

import com.tallyzero.app.core.model.MoneyFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class MoneyFormatTest {

    @Test
    fun formatCents_handlesZeroPositivesNegativesAndCommas() {
        assertEquals("$0.00", MoneyFormat.formatCents(0L))
        assertEquals("$0.05", MoneyFormat.formatCents(5L))
        assertEquals("$0.50", MoneyFormat.formatCents(50L))
        assertEquals("$1.00", MoneyFormat.formatCents(100L))
        assertEquals("$1,234.56", MoneyFormat.formatCents(123_456L))
        assertEquals("$12,345,678.90", MoneyFormat.formatCents(1_234_567_890L))
        assertEquals("-$0.05", MoneyFormat.formatCents(-5L))
        assertEquals("-$42.10", MoneyFormat.formatCents(-4_210L))
        assertEquals("-$1,000,000.01", MoneyFormat.formatCents(-100_000_001L))
    }

    @Test
    fun formatCents_handlesLargeValuesWithoutOverflow() {
        // Long.MAX_VALUE = 9,223,372,036,854,775,807 -> $92,233,720,368,547,758.07
        assertEquals("$92,233,720,368,547,758.07", MoneyFormat.formatCents(Long.MAX_VALUE))
        // Long.MIN_VALUE = -9,223,372,036,854,775,808 -> -$92,233,720,368,547,758.08
        assertEquals("-$92,233,720,368,547,758.08", MoneyFormat.formatCents(Long.MIN_VALUE))
    }

    @Test
    fun parseDollarsToCents_parsesValidFormatsExactly() {
        assertEquals(0L, MoneyFormat.parseDollarsToCents("0"))
        assertEquals(0L, MoneyFormat.parseDollarsToCents("0.00"))
        assertEquals(10_000L, MoneyFormat.parseDollarsToCents("100"))
        assertEquals(123_456L, MoneyFormat.parseDollarsToCents("1234.56"))
        assertEquals(123_456L, MoneyFormat.parseDollarsToCents("$1,234.56"))
        assertEquals(123_456L, MoneyFormat.parseDollarsToCents("  $1,234.56  "))
        assertEquals(-4_550L, MoneyFormat.parseDollarsToCents("-45.5"))
        assertEquals(-5L, MoneyFormat.parseDollarsToCents("-$0.05"))
        assertEquals(-5L, MoneyFormat.parseDollarsToCents("$-0.05"))
        assertEquals(50L, MoneyFormat.parseDollarsToCents(".50"))
        assertEquals(50L, MoneyFormat.parseDollarsToCents(".5"))
        // Values that cause floating-point drift in Double (e.g. 19.99 * 100 or 100000000.01)
        assertEquals(1_999L, MoneyFormat.parseDollarsToCents("19.99"))
        assertEquals(10_000_000_001L, MoneyFormat.parseDollarsToCents("100,000,000.01"))
    }

    @Test
    fun parseDollarsToCents_rejectsInvalidStrings() {
        assertNull(MoneyFormat.parseDollarsToCents(""))
        assertNull(MoneyFormat.parseDollarsToCents("   "))
        assertNull(MoneyFormat.parseDollarsToCents("$"))
        assertNull(MoneyFormat.parseDollarsToCents("."))
        assertNull(MoneyFormat.parseDollarsToCents("abc"))
        assertNull(MoneyFormat.parseDollarsToCents("12.345"))
        assertNull(MoneyFormat.parseDollarsToCents("12..34"))
        assertNull(MoneyFormat.parseDollarsToCents("--5.00"))
        assertNull(MoneyFormat.parseDollarsToCents("-$-5.00"))
        assertNull(MoneyFormat.parseDollarsToCents("99999999999999999999.00"))
    }
}
