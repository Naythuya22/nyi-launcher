package com.kohtet.nyi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import java.util.concurrent.Executors

/**
 * Entry points that must work with the screen off and the app dead:
 * a routine alarm firing, the 6-hour schedule refresh, boot, and the
 * dismiss action on the wake notification.
 */
class RoutineReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            AlarmScheduler.ACTION_FIRE -> {
                val kind = RoutineKind.fromWire(
                    intent.getStringExtra(AlarmScheduler.EXTRA_KIND)
                ) ?: return
                val isRepeat = intent.getBooleanExtra(
                    AlarmScheduler.EXTRA_IS_REPEAT, false
                )
                RoutineStore.log(context, "alarm fired: ${kind.wire} repeat=$isRepeat")
                val service = Intent(context, RoutineService::class.java).apply {
                    putExtra(AlarmScheduler.EXTRA_KIND, kind.wire)
                    putExtra(AlarmScheduler.EXTRA_IS_REPEAT, isRepeat)
                }
                ContextCompat.startForegroundService(context, service)
                // Arm the following routine now, so a crash later in the
                // service can never lose tomorrow's alarm.
                refreshAsync(context)
            }

            AlarmScheduler.ACTION_REFRESH,
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> {
                RoutineStore.log(context, "refresh trigger: ${intent.action}")
                refreshAsync(context)
            }

            AlarmScheduler.ACTION_DISMISS -> {
                RoutineStore.dismissWake(context)
                AlarmScheduler.cancelPendingFire(context)
                RoutineStore.log(context, "wake dismissed by owner")
                // Re-arm the real next routine (the cancelled alarm may
                // have been a repeat standing in for it).
                refreshAsync(context)
            }
        }
    }

    private fun refreshAsync(context: Context) {
        val pending = goAsync()
        val appContext = context.applicationContext
        Executors.newSingleThreadExecutor().execute {
            try {
                AlarmScheduler.refreshAndArm(appContext)
            } catch (e: Exception) {
                RoutineStore.log(appContext, "refresh failed: ${e.message}")
                // Cached schedule still arms an alarm.
                try {
                    AlarmScheduler.armNext(appContext)
                } catch (_: Exception) {
                }
            } finally {
                pending.finish()
            }
        }
    }
}
