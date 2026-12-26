package com.tallyzero.app

import com.tallyzero.app.core.sync.ForegroundRefresh
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ForegroundRefreshTest {
    @Test
    fun firstResumeAlwaysRefreshes() {
        assertTrue(ForegroundRefresh.shouldRefresh(null, 1_000L))
    }

    @Test
    fun resumeWithinOneMinuteIsThrottled() {
        assertFalse(ForegroundRefresh.shouldRefresh(10_000L, 10_000L + 59_999L))
    }

    @Test
    fun resumeAfterOneMinuteRefreshes() {
        assertTrue(ForegroundRefresh.shouldRefresh(10_000L, 10_000L + 60_000L))
    }
}
