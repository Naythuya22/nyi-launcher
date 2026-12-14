package com.kohtet.nyi

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Owns the clock. HyperOS suspends Termux with the screen off, so this
 * app — not Termux — holds the alarms and plays the audio.
 *
 * Strategy: always keep exactly one routine alarm armed (the next
 * firing) plus one refresh alarm every 2 minutes (v0.4; v0.3 was
 * 15 minutes, before that 6 hours — device-proven 2026-12-10 twice
 * over: a chat edit at 20:56 for 20:58 never fired on open-only
 * fetching, and dinner set 21:40 for 21:44 never fired because the
 * 15-minute chain had not caught it). The refresh is one localhost
 * GET + re-arm, inexact so doze can batch it; battery cost is
 * negligible and the server piggybacks pre-composition of a near
 * firing on the same poll. Foreground (30 s throttle) and pause
 * refreshes cover the edit-then-screen-off path immediately. If
 * the server is unreachable the cached schedule keeps alarms right.
 *
 * The wake firing uses setAlarmClock (the strongest guarantee Android
 * gives, exempt from doze and exact-alarm quotas). Other routines use
 * setExactAndAllowWhileIdle, falling back to inexact if the owner has
 * not granted SCHEDULE_EXACT_ALARM yet — a slightly late meal reminder
 * beats a crashed scheduler, and the log says which path was taken.
 */
object AlarmScheduler {

    const val ACTION_FIRE = "com.kohtet.nyi.ACTION_ROUTINE_FIRE"
    const val ACTION_REFRESH = "com.kohtet.nyi.ACTION_ROUTINE_REFRESH"
    const val ACTION_DISMISS = "com.kohtet.nyi.ACTION_ROUTINE_DISMISS"
    const val ACTION_PREWAKE = "com.kohtet.nyi.ACTION_ROUTINE_PREWAKE"
    const val EXTRA_KIND = "kind"
    const val EXTRA_IS_REPEAT = "is_repeat"

    private const val REQ_FIRE = 1001
    private const val REQ_REFRESH = 1002
    private const val REQ_PREWAKE = 1003
    const val REFRESH_MINUTES = 2L

    /**
     * Fetch the freshest schedule we can (server first, cache fallback),
     * arm the next firing + the 2-minute refresh. Blocking network
     * call — call off the main thread. Returns the armed firing.
     */
    fun refreshAndArm(context: Context): Firing? {
        val token = RoutineStore.token(context)
        val json = RoutineApi.fetchScheduleJson(token)
        val fetched = json?.let { RoutineSchedule.fromServerJson(it) }
        if (json != null && fetched != null) {
            val cachedRev = RoutineStore.schedule(context).revision
            if (RefreshPolicy.isNewer(fetched.revision, cachedRev)) {
                RoutineStore.log(
                    context,
                    "schedule updated: revision $cachedRev -> ${fetched.revision}"
                )
            }
            RoutineStore.saveScheduleJson(context, json)
            RoutineStore.recordRefresh(context)
        } else {
            RoutineStore.log(context, "schedule fetch failed; using cached schedule")
        }
        return armNext(context)
    }

    /** Arm the next firing from the cached schedule. No network. */
    fun armNext(context: Context): Firing? {
        val firing = RoutineStore.schedule(context).nextFiring(LocalDateTime.now())
        if (firing == null) {
            RoutineStore.log(context, "no upcoming firing in schedule; nothing armed")
            armRefresh(context)
            return null
        }
        armFiring(context, firing, isRepeat = false)
        armPreWake(context, firing)
        armRefresh(context)
        RoutineStore.log(context, "armed ${firing.kind.wire} at ${firing.at}")
        return firing
    }

    /** Arm a wake repeat [RepeatPolicy.WAKE_REPEAT_MINUTES] from now. */
    fun armWakeRepeat(context: Context) {
        val at = LocalDateTime.now().plusMinutes(RepeatPolicy.WAKE_REPEAT_MINUTES)
        armFiring(context, Firing(RoutineKind.WAKE, at), isRepeat = true)
        RoutineStore.log(context, "armed wake repeat at $at")
    }

    /**
     * Arm the T-5min pre-wake for [firing] (v0.8). Separate request
     * code from the firing alarm, so re-arming one never replaces the
     * other. Exact when permitted (it must land before the bell);
     * inexact fallback mirrors armFiring. No pre-wake when the firing
     * is already within the window — the firing path wakes itself.
     */
    fun armPreWake(context: Context, firing: Firing) {
        val at = PreWakePolicy.preWakeAt(firing, LocalDateTime.now()) ?: return
        val am = alarmManager(context)
        val triggerMs = at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val intent = Intent(context, RoutineReceiver::class.java).apply {
            action = ACTION_PREWAKE
            putExtra(EXTRA_KIND, firing.kind.wire)
        }
        val pending = PendingIntent.getBroadcast(
            context, REQ_PREWAKE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        try {
            if (canScheduleExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            }
        } catch (e: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            RoutineStore.log(context, "prewake exact refused (${e.message}); armed inexact")
        }
        RoutineStore.log(context, "armed prewake for ${firing.kind.wire} at $at")
    }

    fun cancelPendingFire(context: Context) {
        alarmManager(context).cancel(firePendingIntent(context, RoutineKind.WAKE, false))
    }

    fun canScheduleExact(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || alarmManager(context).canScheduleExactAlarms()

    private fun armFiring(context: Context, firing: Firing, isRepeat: Boolean) {
        val am = alarmManager(context)
        val triggerMs = firing.at.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val pending = firePendingIntent(context, firing.kind, isRepeat)
        try {
            if (firing.kind == RoutineKind.WAKE) {
                val showIntent = PendingIntent.getActivity(
                    context, 0,
                    Intent(context, MainActivity::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerMs, showIntent), pending)
            } else if (canScheduleExact(context)) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
                RoutineStore.log(
                    context,
                    "exact-alarm permission missing; ${firing.kind.wire} armed inexact"
                )
            }
        } catch (e: SecurityException) {
            // Permission revoked between check and arm: degrade, don't die.
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerMs, pending)
            RoutineStore.log(context, "exact alarm refused (${e.message}); armed inexact")
        }
    }

    private fun armRefresh(context: Context) {
        val triggerMs = System.currentTimeMillis() + REFRESH_MINUTES * 60 * 1000
        val pending = PendingIntent.getBroadcast(
            context, REQ_REFRESH,
            Intent(context, RoutineReceiver::class.java).setAction(ACTION_REFRESH),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        alarmManager(context).setAndAllowWhileIdle(
            AlarmManager.RTC_WAKEUP, triggerMs, pending
        )
    }

    private fun firePendingIntent(
        context: Context, kind: RoutineKind, isRepeat: Boolean
    ): PendingIntent {
        val intent = Intent(context, RoutineReceiver::class.java).apply {
            action = ACTION_FIRE
            putExtra(EXTRA_KIND, kind.wire)
            putExtra(EXTRA_IS_REPEAT, isRepeat)
        }
        // Same request code for every firing: arming the next one replaces
        // the previous, which is exactly the one-alarm strategy.
        return PendingIntent.getBroadcast(
            context, REQ_FIRE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun alarmManager(context: Context): AlarmManager =
        context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
}
