package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** v0.3: schedule freshness + screen-off wake policy. */
class RefreshWakePolicyTest {

    @Test
    fun `refresh chain is 2 minutes`() {
        // v0.4: dinner set 21:40 for 21:44 never fired on the
        // 15-minute chain (device 2026-12-10).
        assertEquals(2L, AlarmScheduler.REFRESH_MINUTES)
    }

    @Test
    fun `foreground refresh is throttled to 30 seconds`() {
        assertTrue(RefreshPolicy.shouldRefreshOnForeground(0L, 1_000L))
        assertFalse(
            RefreshPolicy.shouldRefreshOnForeground(100_000L, 129_999L)
        )
        assertTrue(
            RefreshPolicy.shouldRefreshOnForeground(100_000L, 130_000L)
        )
    }

    @Test
    fun `revision comparison detects chat edits`() {
        assertTrue(RefreshPolicy.isNewer(5, 4))
        assertFalse(RefreshPolicy.isNewer(4, 4))
        assertFalse(RefreshPolicy.isNewer(-1, 4))
    }

    @Test
    fun `server revision is parsed, absent means minus one`() {
        val withRev = RoutineSchedule.fromServerJson(
            """{"revision":7,"standing":{"wake":"06:30"}}"""
        )!!
        assertEquals(7L, withRev.revision)
        val without = RoutineSchedule.fromServerJson(
            """{"standing":{"wake":"06:30"}}"""
        )!!
        assertEquals(-1L, without.revision)
    }

    @Test
    fun `wake poll is patient with one resend`() {
        assertFalse(WakePolicy.shouldResend(29_999L, alreadyResent = false))
        assertTrue(WakePolicy.shouldResend(30_000L, alreadyResent = false))
        assertFalse(WakePolicy.shouldResend(60_000L, alreadyResent = true))
        assertFalse(WakePolicy.timedOut(89_999L))
        assertTrue(WakePolicy.timedOut(90_000L))
    }
}
