package com.tallyzero.app.core.config

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import java.time.LocalDate
import java.time.Month
import java.time.YearMonth
import java.time.format.TextStyle
import java.util.Locale

data class YearMonthKey(
    val year: Int,
    val month: Int,
) {
    init {
        require(month in 1..12) { "Month must be in 1..12, got $month" }
    }

    fun previous(): YearMonthKey = if (month == 1) YearMonthKey(year - 1, 12) else YearMonthKey(year, month - 1)

    fun next(): YearMonthKey = if (month == 12) YearMonthKey(year + 1, 1) else YearMonthKey(year, month + 1)

    fun displayLabel(locale: Locale = Locale.US): String {
        val monthName = Month.of(month).getDisplayName(TextStyle.FULL, locale)
        return "$monthName $year"
    }

    fun shortLabel(locale: Locale = Locale.US): String {
        val monthName = Month.of(month).getDisplayName(TextStyle.SHORT, locale)
        return "$monthName $year"
    }

    /** Returns today's ISO date if this is the current local month, otherwise YYYY-MM-01. */
    fun defaultTransactionDateIso(today: LocalDate = LocalDate.now()): String {
        return if (today.year == year && today.monthValue == month) {
            today.toString()
        } else {
            String.format(Locale.US, "%04d-%02d-01", year, month)
        }
    }

    companion object {
        fun current(): YearMonthKey {
            val now = YearMonth.now()
            return YearMonthKey(now.year, now.monthValue)
        }
    }
}

enum class BudgetMetricMode(val label: String) {
    PLANNED("Planned"),
    ACTUAL("Actual"),
    REMAINING("Remaining");

    companion object {
        fun fromStored(value: String?): BudgetMetricMode =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: REMAINING
    }
}

/**
 * Persists the user's active budgeting month, selected Budget metric mode,
 * and collapsed category group names in Jetpack DataStore so the Budget and
 * Transactions tabs stay synchronized across restarts.
 */
class ActiveMonthStore(
    private val dataStore: DataStore<Preferences>,
) {
    private val keyYear = intPreferencesKey("active_budget_year")
    private val keyMonth = intPreferencesKey("active_budget_month")
    private val keyMetricMode = stringPreferencesKey("budget_metric_mode")
    private val keyCollapsedGroups = stringSetPreferencesKey("budget_collapsed_groups")

    val activeMonthFlow: Flow<YearMonthKey> = dataStore.data.map { prefs ->
        val year = prefs[keyYear]
        val month = prefs[keyMonth]
        if (year != null && month != null && month in 1..12) {
            YearMonthKey(year, month)
        } else {
            YearMonthKey.current()
        }
    }

    val metricModeFlow: Flow<BudgetMetricMode> = dataStore.data.map { prefs ->
        BudgetMetricMode.fromStored(prefs[keyMetricMode])
    }

    val collapsedGroupsFlow: Flow<Set<String>> = dataStore.data.map { prefs ->
        prefs[keyCollapsedGroups] ?: emptySet()
    }

    suspend fun setActiveMonth(year: Int, month: Int) {
        require(month in 1..12) { "Invalid month $month" }
        dataStore.edit { prefs ->
            prefs[keyYear] = year
            prefs[keyMonth] = month
        }
    }

    suspend fun stepMonth(delta: Int) {
        dataStore.edit { prefs ->
            val current = YearMonthKey(
                year = prefs[keyYear] ?: YearMonth.now().year,
                month = (prefs[keyMonth] ?: YearMonth.now().monthValue).coerceIn(1, 12),
            )
            val target = YearMonth.of(current.year, current.month).plusMonths(delta.toLong())
            prefs[keyYear] = target.year
            prefs[keyMonth] = target.monthValue
        }
    }

    suspend fun setMetricMode(mode: BudgetMetricMode) {
        dataStore.edit { prefs ->
            prefs[keyMetricMode] = mode.name
        }
    }

    suspend fun toggleGroupCollapsed(groupName: String) {
        dataStore.edit { prefs ->
            val current = prefs[keyCollapsedGroups]?.toMutableSet() ?: mutableSetOf()
            if (!current.add(groupName)) {
                current.remove(groupName)
            }
            prefs[keyCollapsedGroups] = current
        }
    }
}
