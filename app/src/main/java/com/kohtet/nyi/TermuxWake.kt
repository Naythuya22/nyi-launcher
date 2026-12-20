package com.kohtet.nyi

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat

/**
 * Asking Termux to start the ညီ server — shared by MainActivity (owner
 * tapped the icon) and RoutineService (alarm fired, screen off).
 *
 * RUN_COMMAND is Termux's official "run this for me" intent. It only
 * works when the owner has set allow-external-apps=true in
 * ~/.termux/termux.properties and granted this app the RUN_COMMAND
 * runtime permission. BACKGROUND=true: no Termux window pops up.
 */
object TermuxWake {

    const val PACKAGE = "com.termux"
    const val PERMISSION = "com.termux.permission.RUN_COMMAND"

    private const val ACTION = "com.termux.RUN_COMMAND"
    private const val SERVICE = "com.termux.app.RunCommandService"
    private const val EXTRA_PATH = "com.termux.RUN_COMMAND_PATH"
    private const val EXTRA_ARGUMENTS = "com.termux.RUN_COMMAND_ARGUMENTS"
    private const val EXTRA_WORKDIR = "com.termux.RUN_COMMAND_WORKDIR"
    private const val EXTRA_BACKGROUND = "com.termux.RUN_COMMAND_BACKGROUND"
    private const val EXTRA_SESSION_ACTION = "com.termux.RUN_COMMAND_SESSION_ACTION"

    enum class Result { SENT, PERMISSION_DENIED, TERMUX_MISSING, REFUSED }

    /** Outcome of [ensureServerUpDetailed] — diagnosable, not boolean. */
    enum class WakeOutcome {
        ALREADY_UP, WOKE, PERMISSION_DENIED, TERMUX_MISSING, REFUSED, TIMED_OUT
    }

    fun hasPermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, PERMISSION) ==
            PackageManager.PERMISSION_GRANTED

    fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(PACKAGE, 0)
        true
    } catch (_: Exception) {
        false
    }

    fun sendWakeCommand(context: Context): Result {
        val intent = Intent(ACTION).apply {
            setClassName(PACKAGE, SERVICE)
            putExtra(EXTRA_PATH, TermuxWakeCommand.BASH_PATH)
            putExtra(EXTRA_ARGUMENTS, TermuxWakeCommand.ARGUMENTS)
            putExtra(EXTRA_WORKDIR, TermuxWakeCommand.WORKDIR)
            putExtra(EXTRA_BACKGROUND, true)
            // "2" = new session, do not open the Termux window.
            putExtra(EXTRA_SESSION_ACTION, "2")
        }
        return try {
            context.startService(intent)
            Result.SENT
        } catch (_: SecurityException) {
            Result.PERMISSION_DENIED
        } catch (_: ActivityNotFoundException) {
            Result.TERMUX_MISSING
        } catch (_: IllegalStateException) {
            // Android refused a background start (HyperOS does this).
            Result.REFUSED
        }
    }

    /**
     * Block until the server answers, waking Termux if needed, and
     * say exactly what happened (v0.3). Device lesson 2026-12-10:
     * the 20:54 alarm fired screen-off but the failure notification
     * only said "server unreachable" — permission, refusal and
     * timeout were indistinguishable. Now each step is logged with
     * elapsed time and the outcome drives a specific Burmese
     * failure message. Poll is patient (WakePolicy: 180 s, wake
     * re-sends at 30 s and 90 s). Call off the main thread.
     */
    fun ensureServerUpDetailed(context: Context): WakeOutcome {
        val started = System.currentTimeMillis()
        fun elapsed() = System.currentTimeMillis() - started
        if (ServerHealth.probe() == ProbeResult.UP) {
            RoutineStore.log(context, "wake: server already up")
            return WakeOutcome.ALREADY_UP
        }
        if (!isInstalled(context)) {
            RoutineStore.log(context, "wake: Termux not installed")
            return WakeOutcome.TERMUX_MISSING
        }
        if (!hasPermission(context)) {
            RoutineStore.log(
                context,
                "wake: RUN_COMMAND permission NOT granted " +
                    "(fresh install needs one app open + Allow)"
            )
            return WakeOutcome.PERMISSION_DENIED
        }
        when (val sent = sendWakeCommand(context)) {
            Result.SENT ->
                RoutineStore.log(context, "wake: command sent at ${elapsed()}ms")
            Result.PERMISSION_DENIED -> {
                RoutineStore.log(context, "wake: send refused, permission")
                return WakeOutcome.PERMISSION_DENIED
            }
            Result.TERMUX_MISSING -> return WakeOutcome.TERMUX_MISSING
            Result.REFUSED -> {
                RoutineStore.log(
                    context, "wake: background start refused by system")
                return WakeOutcome.REFUSED
            }
        }
        var resendsDone = 0
        var attempt = 0
        while (!WakePolicy.timedOut(elapsed())) {
            // v0.10.0: backoff probe sleep (1s -> 8s cap), resend
            // schedule and 180s timeout unchanged.
            Thread.sleep(BackoffPolicy.delayMs(attempt++))
            if (ServerHealth.probe() == ProbeResult.UP) {
                RoutineStore.log(
                    context, "wake: server up after ${elapsed()}ms")
                return WakeOutcome.WOKE
            }
            if (WakePolicy.shouldResend(elapsed(), resendsDone)) {
                resendsDone++
                val again = sendWakeCommand(context)
                RoutineStore.log(
                    context,
                    "wake: re-sent command at ${elapsed()}ms -> $again")
            }
        }
        RoutineStore.log(
            context,
            "wake: timed out after ${elapsed()}ms " +
                "(Termux may be battery-restricted or killed)"
        )
        return WakeOutcome.TIMED_OUT
    }

    /** Boolean convenience for the launcher-tap path. */
    fun ensureServerUp(context: Context): Boolean =
        when (ensureServerUpDetailed(context)) {
            WakeOutcome.ALREADY_UP, WakeOutcome.WOKE -> true
            else -> false
        }
}
