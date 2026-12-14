package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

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
    fun `wake poll is patient with two resends`() {
        // v0.8.1: 180 s budget (cold load measured 88.23 s),
        // re-sends due at 30 s and 90 s, then no more.
        assertFalse(WakePolicy.shouldResend(29_999L, resendsDone = 0))
        assertTrue(WakePolicy.shouldResend(30_000L, resendsDone = 0))
        assertFalse(WakePolicy.shouldResend(89_999L, resendsDone = 1))
        assertTrue(WakePolicy.shouldResend(90_000L, resendsDone = 1))
        assertFalse(WakePolicy.shouldResend(179_000L, resendsDone = 2))
        assertFalse(WakePolicy.timedOut(179_999L))
        assertTrue(WakePolicy.timedOut(180_000L))
    }

    @Test
    fun `prewake is five minutes before the firing`() {
        val firing = Firing(RoutineKind.BREAKFAST, LocalDateTime.of(2026, 12, 14, 7, 30))
        assertEquals(
            LocalDateTime.of(2026, 12, 14, 7, 25),
            PreWakePolicy.preWakeAt(firing, LocalDateTime.of(2026, 12, 14, 7, 0))
        )
        assertEquals(5L, PreWakePolicy.PREWAKE_MINUTES)
    }

    @Test
    fun `no prewake when firing is within the window or past`() {
        val firing = Firing(RoutineKind.WAKE, LocalDateTime.of(2026, 12, 14, 6, 30))
        // Exactly at T-5: too late to arm, firing path wakes itself.
        assertEquals(null, PreWakePolicy.preWakeAt(firing, LocalDateTime.of(2026, 12, 14, 6, 25)))
        assertEquals(null, PreWakePolicy.preWakeAt(firing, LocalDateTime.of(2026, 12, 14, 6, 29)))
        assertEquals(null, PreWakePolicy.preWakeAt(firing, LocalDateTime.of(2026, 12, 14, 7, 0)))
    }
}
