package com.tallyzero.app.feature.recurring

import java.time.LocalDate
import java.time.YearMonth

/**
 * Pure integer-cent recurring bill cadence calculations matching Phase 1 backend/app/services/budgets.py.
 */
object RecurringCalculations {
    const val CADENCE_MONTHLY = "monthly"
    const val CADENCE_SEMI_ANNUAL = "semi_annual"
    const val CADENCE_ANNUAL = "annual"

    private val MONTH_NAMES = listOf(
        "January", "February", "March", "April", "May", "June",
        "July", "August", "September", "October", "November", "December",
    )

    fun monthName(month: Int): String = MONTH_NAMES.getOrElse(month - 1) { "January" }

    fun cadenceLabel(cadence: String): String = when (cadence) {
        CADENCE_SEMI_ANNUAL -> "Every 6 Months"
        CADENCE_ANNUAL -> "Annual"
        else -> "Monthly"
    }

    /**
     * Half-up integer-cents monthly set-aside (never floats):
     * - semi_annual: (amount + 3) / 6
     * - annual: (amount + 6) / 12
     * - monthly: amount
     */
    fun monthlySetAsideCents(amountCents: Long, cadence: String): Long {
        val safe = maxOf(0L, amountCents)
        return when (cadence) {
            CADENCE_SEMI_ANNUAL -> (safe + 3L) / 6L
            CADENCE_ANNUAL -> (safe + 6L) / 12L
            else -> safe
        }
    }

    fun dueMonthsForBill(cadence: String, dueMonth: Int?): List<Int> {
        if (cadence == CADENCE_MONTHLY) return (1..12).toList()
        val m = (dueMonth ?: 1).coerceIn(1, 12)
        if (cadence == CADENCE_SEMI_ANNUAL) {
            val other = ((m - 1 + 6) % 12) + 1
            return listOf(m, other).sorted()
        }
        return listOf(m)
    }

    fun nextDueDate(
        cadence: String,
        dueDay: Int,
        dueMonth: Int?,
        today: LocalDate = LocalDate.now(),
    ): LocalDate {
        val months = dueMonthsForBill(cadence, dueMonth)
        val clampedDay = dueDay.coerceIn(1, 31)
        for (year in listOf(today.year, today.year + 1)) {
            for (m in months) {
                val lastDay = YearMonth.of(year, m).lengthOfMonth()
                val candidate = LocalDate.of(year, m, minOf(clampedDay, lastDay))
                if (!candidate.isBefore(today)) {
                    return candidate
                }
            }
        }
        val m = months.first()
        val lastDay = YearMonth.of(today.year + 1, m).lengthOfMonth()
        return LocalDate.of(today.year + 1, m, minOf(clampedDay, lastDay))
    }
}
