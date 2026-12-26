package com.tallyzero.app.feature.budget

/**
 * Planned amounts are stored as non-negative integer cents.
 * A net refund can make Actual negative; matching then plans $0.00.
 */
object MatchActual {
    fun plannedCentsForActual(actualCents: Long): Long = if (actualCents < 0L) 0L else actualCents

    fun alreadyMatches(plannedCents: Long, actualCents: Long): Boolean =
        plannedCents == plannedCentsForActual(actualCents)
}
