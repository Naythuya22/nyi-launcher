package com.kohtet.nyi

import android.content.Context
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.time.LocalTime
import java.util.concurrent.TimeUnit

/**
 * v0.10.0 watchdog: every 15 minutes in daytime, if the local server
 * is down, wake Termux (same locked/logged command as alarms).
 * WorkManager survives process death; exact alarms stay the primary
 * path for routines, this is only the safety net.
 */
class WatchdogWorker(context: Context, params: WorkerParameters) :
    Worker(context, params) {

    override fun doWork(): Result {
        val hour = LocalTime.now().hour
        if (!WatchdogPolicy.shouldCheck(hour)) return Result.success()
        if (ServerHealth.probe() == ProbeResult.UP) return Result.success()
        RoutineStore.log(applicationContext, "watchdog: server down at hour $hour, waking")
        val outcome = TermuxWake.ensureServerUpDetailed(applicationContext)
        RoutineStore.log(applicationContext, "watchdog: outcome $outcome")
        return Result.success()
    }

    companion object {
        private const val NAME = "nyi-watchdog"

        fun schedule(context: Context) {
            val request = PeriodicWorkRequestBuilder<WatchdogWorker>(
                WatchdogPolicy.PERIOD_MINUTES, TimeUnit.MINUTES
            ).build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                NAME, ExistingPeriodicWorkPolicy.KEEP, request
            )
        }
    }
}
