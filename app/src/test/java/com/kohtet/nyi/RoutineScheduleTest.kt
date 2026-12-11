package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime

class RoutineScheduleTest {

    private val sampleJson = """
        {
          "standing": {"wake":"06:30","breakfast":"07:30","lunch":"12:00",
                       "dinner":"18:30","bedtime":"22:30"},
          "labels": {"wake":"မနက်နှိုးချိန်"},
          "today": {"date":"2026-12-10","routines":[]},
          "tomorrow": {"date":"2026-12-11","routines":[]},
          "overrides": {"2026-12-11":{"wake":"05:00"}},
          "skips": {"2026-12-10":["dinner"]},
          "next": {"kind":"bedtime","label":"အိပ်ချိန်","date":"2026-12-10",
                   "time":"22:30","at":"2026-12-10T22:30:00"},
          "now": "2026-12-10T19:45:00"
        }
    """.trimIndent()

    @Test
    fun `parses server payload with overrides and skips`() {
        val schedule = RoutineSchedule.fromServerJson(sampleJson)!!
        assertEquals(5, schedule.standing.size)
        assertEquals(LocalTime.of(6, 30), schedule.standing[RoutineKind.WAKE])
        assertEquals(
            LocalTime.of(5, 0),
            schedule.overrides[LocalDate.of(2026, 12, 11)]?.get(RoutineKind.WAKE)
        )
        assertEquals(
            setOf(RoutineKind.DINNER),
            schedule.skips[LocalDate.of(2026, 12, 10)]
        )
    }

    @Test
    fun `next firing respects skips and one-day overrides`() {
        val schedule = RoutineSchedule.fromServerJson(sampleJson)!!
        // 19:45 on Dec 10: dinner skipped, so bedtime is next.
        assertEquals(
            Firing(RoutineKind.BEDTIME, LocalDateTime.of(2026, 12, 10, 22, 30)),
            schedule.nextFiring(LocalDateTime.of(2026, 12, 10, 19, 45))
        )
        // After bedtime: tomorrow's overridden 05:00 wake, not 06:30.
        assertEquals(
            Firing(RoutineKind.WAKE, LocalDateTime.of(2026, 12, 11, 5, 0)),
            schedule.nextFiring(LocalDateTime.of(2026, 12, 10, 23, 0))
        )
        // Override is one-day only: Dec 12 wake is back to 06:30.
        assertEquals(
            Firing(RoutineKind.WAKE, LocalDateTime.of(2026, 12, 12, 6, 30)),
            schedule.nextFiring(LocalDateTime.of(2026, 12, 11, 23, 0))
        )
    }

    @Test
    fun `next firing is strictly after now`() {
        val schedule = RoutineSchedule.DEFAULTS
        assertEquals(
            RoutineKind.BREAKFAST,
            schedule.nextFiring(LocalDateTime.of(2026, 12, 10, 6, 30))?.kind
        )
    }

    @Test
    fun `defaults match owner-approved times`() {
        val s = RoutineSchedule.DEFAULTS
        assertEquals(LocalTime.of(6, 30), s.standing[RoutineKind.WAKE])
        assertEquals(LocalTime.of(7, 30), s.standing[RoutineKind.BREAKFAST])
        assertEquals(LocalTime.of(12, 0), s.standing[RoutineKind.LUNCH])
        assertEquals(LocalTime.of(18, 30), s.standing[RoutineKind.DINNER])
        assertEquals(LocalTime.of(22, 30), s.standing[RoutineKind.BEDTIME])
        assertEquals(5, RoutineKind.entries.size)
    }

    @Test
    fun `malformed payloads return null instead of guessing`() {
        assertNull(RoutineSchedule.fromServerJson(""))
        assertNull(RoutineSchedule.fromServerJson("not json"))
        assertNull(RoutineSchedule.fromServerJson("{}"))
        assertNull(RoutineSchedule.fromServerJson("""{"standing":{}}"""))
        assertNull(RoutineSchedule.fromServerJson("""{"standing":{"wake":"25:99"}}"""))
    }

    @Test
    fun `unknown kinds are ignored, known ones kept`() {
        val schedule = RoutineSchedule.fromServerJson(
            """{"standing":{"wake":"06:30","siesta":"15:00"}}"""
        )!!
        assertEquals(1, schedule.standing.size)
        assertEquals(LocalTime.of(6, 30), schedule.standing[RoutineKind.WAKE])
    }

    @Test
    fun `mini json handles escapes and nested null`() {
        val parsed = MiniJson.parse("""{"a":"x\n\"y\"","b":[1,null,true],"c":null}""")
            as Map<*, *>
        assertEquals("x\n\"y\"", parsed["a"])
        assertEquals(listOf(1.0, null, true), parsed["b"])
        assertTrue(parsed.containsKey("c"))
        assertNull(MiniJson.parse("""{"a":}"""))
        assertNull(MiniJson.parse("""{"a":1} trailing"""))
    }

    @Test
    fun `wake repeats up to three plays unless dismissed`() {
        assertTrue(RepeatPolicy.shouldRepeat(RoutineKind.WAKE, playsDone = 1, dismissed = false))
        assertTrue(RepeatPolicy.shouldRepeat(RoutineKind.WAKE, playsDone = 2, dismissed = false))
        assertFalse(RepeatPolicy.shouldRepeat(RoutineKind.WAKE, playsDone = 3, dismissed = false))
        assertFalse(RepeatPolicy.shouldRepeat(RoutineKind.WAKE, playsDone = 1, dismissed = true))
        assertFalse(RepeatPolicy.shouldRepeat(RoutineKind.LUNCH, playsDone = 1, dismissed = false))
        assertEquals(3, RepeatPolicy.WAKE_MAX_PLAYS)
        assertEquals(5L, RepeatPolicy.WAKE_REPEAT_MINUTES)
    }
}
