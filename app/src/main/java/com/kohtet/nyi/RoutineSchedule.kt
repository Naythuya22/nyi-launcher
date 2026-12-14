package com.kohtet.nyi

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.format.DateTimeFormatter

/** The five daily routine moments, in day order. Wire format shared with ညီ. */
enum class RoutineKind(val wire: String, val labelMy: String) {
    WAKE("wake", "မနက်နှိုးချိန်"),
    BREAKFAST("breakfast", "မနက်စာ"),
    LUNCH("lunch", "နေ့လယ်စာ"),
    DINNER("dinner", "ညစာ"),
    BEDTIME("bedtime", "အိပ်ချိန်");

    companion object {
        fun fromWire(wire: String?): RoutineKind? =
            entries.firstOrNull { it.wire == wire }
    }
}

/** One scheduled firing. */
data class Firing(val kind: RoutineKind, val at: LocalDateTime)

/**
 * The schedule as last fetched from ညီ (GET /api/routines), cached on
 * the phone so alarms survive the server being down at refresh time.
 *
 * [standing]    kind -> "HH:MM" every day
 * [overrides]   "YYYY-MM-DD" -> (kind -> "HH:MM") one-day changes
 * [skips]       "YYYY-MM-DD" -> kinds skipped that day
 */
data class RoutineSchedule(
    val standing: Map<RoutineKind, LocalTime>,
    val overrides: Map<LocalDate, Map<RoutineKind, LocalTime>> = emptyMap(),
    val skips: Map<LocalDate, Set<RoutineKind>> = emptyMap(),
    /** Server edit counter (R37); -1 when the payload predates it. */
    val revision: Long = -1
) {
    /** Effective firings on [day], skipped kinds removed, time order. */
    fun firingsOn(day: LocalDate): List<Firing> {
        val skipped = skips[day].orEmpty()
        val dayOverrides = overrides[day].orEmpty()
        return RoutineKind.entries
            .filter { it !in skipped }
            .mapNotNull { kind ->
                val time = dayOverrides[kind] ?: standing[kind] ?: return@mapNotNull null
                Firing(kind, LocalDateTime.of(day, time))
            }
            .sortedBy { it.at }
    }

    /** Next firing strictly after [now]; searches a week ahead. */
    fun nextFiring(now: LocalDateTime): Firing? {
        for (offset in 0..7) {
            for (firing in firingsOn(now.toLocalDate().plusDays(offset.toLong()))) {
                if (firing.at.isAfter(now)) return firing
            }
        }
        return null
    }

    companion object {
        /** Owner-approved defaults; used only before the first fetch. */
        val DEFAULTS = RoutineSchedule(
            standing = mapOf(
                RoutineKind.WAKE to LocalTime.of(6, 30),
                RoutineKind.BREAKFAST to LocalTime.of(7, 30),
                RoutineKind.LUNCH to LocalTime.of(12, 0),
                RoutineKind.DINNER to LocalTime.of(18, 30),
                RoutineKind.BEDTIME to LocalTime.of(22, 30)
            )
        )

        private val TIME_FMT: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

        fun parseTime(value: String?): LocalTime? = try {
            value?.trim()?.let { LocalTime.parse(it, TIME_FMT) }
        } catch (_: Exception) {
            null
        }

        /**
         * Parse the GET /api/routines payload. Returns null on anything
         * unexpected — the caller keeps the cached schedule instead of
         * guessing. Unknown kinds/keys are ignored, mirroring the server.
         */
        fun fromServerJson(json: String): RoutineSchedule? {
            val root = MiniJson.parse(json) as? Map<*, *> ?: return null
            val standingRaw = root["standing"] as? Map<*, *> ?: return null
            val standing = mutableMapOf<RoutineKind, LocalTime>()
            for ((key, value) in standingRaw) {
                val kind = RoutineKind.fromWire(key as? String) ?: continue
                val time = parseTime(value as? String) ?: continue
                standing[kind] = time
            }
            if (standing.isEmpty()) return null

            val overrides = mutableMapOf<LocalDate, Map<RoutineKind, LocalTime>>()
            (root["overrides"] as? Map<*, *>)?.forEach { (dayKey, dayValue) ->
                val day = parseDate(dayKey as? String) ?: return@forEach
                val kinds = mutableMapOf<RoutineKind, LocalTime>()
                (dayValue as? Map<*, *>)?.forEach { (k, v) ->
                    val kind = RoutineKind.fromWire(k as? String) ?: return@forEach
                    val time = parseTime(v as? String) ?: return@forEach
                    kinds[kind] = time
                }
                if (kinds.isNotEmpty()) overrides[day] = kinds
            }

            val skips = mutableMapOf<LocalDate, Set<RoutineKind>>()
            (root["skips"] as? Map<*, *>)?.forEach { (dayKey, dayValue) ->
                val day = parseDate(dayKey as? String) ?: return@forEach
                val kinds = (dayValue as? List<*>)
                    ?.mapNotNull { RoutineKind.fromWire(it as? String) }
                    ?.toSet().orEmpty()
                if (kinds.isNotEmpty()) skips[day] = kinds
            }

            val revision = (root["revision"] as? Number)?.toLong() ?: -1
            return RoutineSchedule(standing, overrides, skips, revision)
        }

        private fun parseDate(value: String?): LocalDate? = try {
            value?.trim()?.let { LocalDate.parse(it) }
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * Repeat policy, pure so it is unit-tested: the wake line repeats every
 * 5 minutes up to 3 plays total unless the owner opens the app or taps
 * dismiss. Other routines play once; a failed playback gets one retry
 * play of the same audio, never a substitute line.
 */
object RepeatPolicy {
    const val WAKE_MAX_PLAYS = 3
    const val WAKE_REPEAT_MINUTES = 5L

    /** Should another play be scheduled after [playsDone] successful plays? */
    fun shouldRepeat(kind: RoutineKind, playsDone: Int, dismissed: Boolean): Boolean =
        !dismissed && kind == RoutineKind.WAKE && playsDone in 1 until WAKE_MAX_PLAYS
}

/**
 * Schedule-refresh policy, pure so it is unit-tested (v0.3, tuned
 * v0.4). The refresh alarm chains every
 * [AlarmScheduler.REFRESH_MINUTES] (2 minutes); foregrounding the
 * app also refreshes, throttled to 30 s so flipping in and out of
 * the app does not hammer the server, and pausing refreshes
 * immediately (edit-then-screen-off must re-arm before the bell).
 */
object RefreshPolicy {
    const val FOREGROUND_THROTTLE_MS = 30_000L

    fun shouldRefreshOnForeground(lastRefreshMs: Long, nowMs: Long): Boolean =
        lastRefreshMs <= 0 || nowMs - lastRefreshMs >= FOREGROUND_THROTTLE_MS

    /** True when a fetched schedule is newer than the cached one. */
    fun isNewer(fetchedRevision: Long, cachedRevision: Long): Boolean =
        fetchedRevision > cachedRevision
}

/**
 * Server-wake policy, pure so it is unit-tested (v0.3, widened
 * v0.8.1). Screen-off wake gets a patient 180 s poll — device
 * evidence 2026-12-14: cold engine load alone took 88.23 s, so
 * the old 90 s budget timed out mid-start. The wake command is
 * re-sent at 30 s and 90 s in case an intent was dropped while
 * Termux was still frozen; the lock makes re-sends safe no-ops
 * once a starter is running.
 */
object WakePolicy {
    const val POLL_TIMEOUT_MS = 180_000L
    val RESEND_AFTER_MS = listOf(30_000L, 90_000L)
    const val POLL_INTERVAL_MS = 1_000L

    /** True when the [resendsDone]-th re-send (0-based count) is due. */
    fun shouldResend(elapsedMs: Long, resendsDone: Int): Boolean =
        resendsDone in RESEND_AFTER_MS.indices &&
            elapsedMs >= RESEND_AFTER_MS[resendsDone]

    fun timedOut(elapsedMs: Long): Boolean = elapsedMs >= POLL_TIMEOUT_MS
}
