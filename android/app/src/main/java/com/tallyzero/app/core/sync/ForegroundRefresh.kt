package com.tallyzero.app.core.sync

/** Throttle foreground refreshes so quick app switches do not hammer the server. */
object ForegroundRefresh {
    const val MIN_INTERVAL_MS: Long = 60_000L

    fun shouldRefresh(
        lastForegroundRefreshEpochMs: Long?,
        nowEpochMs: Long,
        minIntervalMs: Long = MIN_INTERVAL_MS,
    ): Boolean {
        if (lastForegroundRefreshEpochMs == null) return true
        return nowEpochMs - lastForegroundRefreshEpochMs >= minIntervalMs
    }
}
