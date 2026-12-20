package com.kohtet.nyi

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings

/**
 * v0.10.0 wake hardening (KoHtet approved option 1: Launcher = waker,
 * Termux = worker). Pure policies live here so they are unit-tested;
 * Android intent builders stay thin.
 */
object BackoffPolicy {
    /** Health-probe sleep: 1s doubling to an 8s cap. */
    fun delayMs(attempt: Int): Long {
        if (attempt <= 0) return 1_000L
        return minOf(1_000L shl minOf(attempt, 3), 8_000L)
    }
}

object WatchdogPolicy {
    const val DAY_START_HOUR = 6
    const val DAY_END_HOUR = 22
    const val PERIOD_MINUTES = 15L

    /** Watchdog only revives the server in daytime; night stays quiet. */
    fun shouldCheck(hourOfDay: Int): Boolean =
        hourOfDay in DAY_START_HOUR until DAY_END_HOUR
}

object WakeSetup {
    fun isIgnoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /** System dialog asking to exempt this app from battery optimization. */
    fun batteryExemptionIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:" + context.packageName)
        }

    fun batterySettingsIntent(): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /**
     * HyperOS/MIUI autostart screen. Component names vary by ROM, so
     * try the known ones; caller falls back to app-details settings.
     */
    fun autostartIntents(): List<Intent> = listOf(
        Intent().setComponent(
            ComponentName(
                "com.miui.securitycenter",
                "com.miui.permcenter.autostart.AutoStartManagementActivity"
            )
        ),
        Intent("miui.intent.action.OP_AUTO_START").addCategory(Intent.CATEGORY_DEFAULT)
    )

    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:" + context.packageName)
        }

    fun exactAlarmIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply {
            data = Uri.parse("package:" + context.packageName)
        }
}
