package com.kohtet.nyi

import android.content.Context
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * On-phone persistence for the routine alarm: the last schedule fetched
 * from ညီ (raw JSON, re-parsed on read), the server auth token captured
 * from the WebView login, wake-repeat bookkeeping, and a plain-text log
 * the owner can be shown when something fails. All in app-private
 * storage; the token never leaves the phone except to 127.0.0.1.
 */
object RoutineStore {

    private const val PREFS = "nyi_routines"
    private const val KEY_SCHEDULE_JSON = "schedule_json"
    private const val KEY_TOKEN = "server_token"
    private const val KEY_WAKE_PLAYS = "wake_plays_done"
    private const val KEY_WAKE_DISMISSED = "wake_dismissed"
    private const val KEY_WAKE_DAY = "wake_day"
    private const val KEY_LAST_REFRESH = "last_refresh_ms"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // ---- schedule cache ----

    fun saveScheduleJson(context: Context, json: String) {
        prefs(context).edit().putString(KEY_SCHEDULE_JSON, json).apply()
    }

    /** Cached schedule, or the owner defaults before the first fetch. */
    fun schedule(context: Context): RoutineSchedule {
        val json = prefs(context).getString(KEY_SCHEDULE_JSON, null)
        return json?.let { RoutineSchedule.fromServerJson(it) }
            ?: RoutineSchedule.DEFAULTS
    }

    fun lastRefreshMs(context: Context): Long =
        prefs(context).getLong(KEY_LAST_REFRESH, 0L)

    fun recordRefresh(context: Context) {
        prefs(context).edit()
            .putLong(KEY_LAST_REFRESH, System.currentTimeMillis()).apply()
    }

    // ---- server token (captured from the WebView after UI login) ----

    fun saveToken(context: Context, token: String) {
        val trimmed = token.trim()
        if (trimmed.isNotEmpty()) {
            prefs(context).edit().putString(KEY_TOKEN, trimmed).apply()
        }
    }

    fun token(context: Context): String? =
        prefs(context).getString(KEY_TOKEN, null)?.trim()?.takeIf { it.isNotEmpty() }

    // ---- wake repeat bookkeeping (per calendar day) ----

    fun recordWakePlay(context: Context): Int {
        val today = LocalDateTime.now().toLocalDate().toString()
        val p = prefs(context)
        val plays = if (p.getString(KEY_WAKE_DAY, null) == today) {
            p.getInt(KEY_WAKE_PLAYS, 0) + 1
        } else {
            1
        }
        p.edit()
            .putString(KEY_WAKE_DAY, today)
            .putInt(KEY_WAKE_PLAYS, plays)
            .putBoolean(KEY_WAKE_DISMISSED, false)
            .apply()
        return plays
    }

    fun dismissWake(context: Context) {
        prefs(context).edit().putBoolean(KEY_WAKE_DISMISSED, true).apply()
    }

    fun wakeDismissed(context: Context): Boolean =
        prefs(context).getBoolean(KEY_WAKE_DISMISSED, false)

    // ---- honest local log ----

    private val LOG_FMT: DateTimeFormatter =
        DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    fun log(context: Context, message: String) {
        try {
            val file = File(context.filesDir, "routine-log.txt")
            val line = "${LocalDateTime.now().format(LOG_FMT)} $message\n"
            file.appendText(line)
            // Keep the log small: last ~64 KB is plenty for diagnosis.
            if (file.length() > 128 * 1024) {
                val tail = file.readText().takeLast(64 * 1024)
                file.writeText(tail)
            }
        } catch (_: Exception) {
            // Logging must never break the alarm path.
        }
    }
}
