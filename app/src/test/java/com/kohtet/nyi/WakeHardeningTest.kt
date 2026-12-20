package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeHardeningTest {

    @Test
    fun backoffDoublesToCap() {
        assertEquals(1_000L, BackoffPolicy.delayMs(0))
        assertEquals(2_000L, BackoffPolicy.delayMs(1))
        assertEquals(4_000L, BackoffPolicy.delayMs(2))
        assertEquals(8_000L, BackoffPolicy.delayMs(3))
        assertEquals(8_000L, BackoffPolicy.delayMs(10))
        assertEquals(1_000L, BackoffPolicy.delayMs(-1))
    }

    @Test
    fun watchdogDaytimeOnly() {
        assertFalse(WatchdogPolicy.shouldCheck(5))
        assertTrue(WatchdogPolicy.shouldCheck(6))
        assertTrue(WatchdogPolicy.shouldCheck(12))
        assertTrue(WatchdogPolicy.shouldCheck(21))
        assertFalse(WatchdogPolicy.shouldCheck(22))
        assertFalse(WatchdogPolicy.shouldCheck(0))
    }

    @Test
    fun wakeResendScheduleUnchanged() {
        assertFalse(WakePolicy.shouldResend(29_999L, 0))
        assertTrue(WakePolicy.shouldResend(30_000L, 0))
        assertTrue(WakePolicy.shouldResend(90_000L, 1))
        assertFalse(WakePolicy.shouldResend(999_999L, 2))
        assertTrue(WakePolicy.timedOut(180_000L))
    }
}
