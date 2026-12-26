package com.tallyzero.app.feature.budget

/**
 * Decides whether the Budget list should jump back to the top.
 * Returning from a budget item keeps the previous month key, so the scroll position stays.
 * Changing the viewed month resets to the top.
 */
object BudgetScrollMemory {
    fun monthKey(year: Int, month: Int): String = "$year-$month"

    fun shouldResetScroll(previousMonthKey: String?, currentMonthKey: String): Boolean =
        previousMonthKey != null && previousMonthKey != currentMonthKey
}
