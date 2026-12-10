package com.kohtet.nyi

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent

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
     * Block until the server answers or [timeoutMs] passes, waking
     * Termux first if needed. Call off the main thread.
     */
    fun ensureServerUp(context: Context, timeoutMs: Long = 60_000): Boolean {
        if (ServerHealth.probe() == ProbeResult.UP) return true
        if (sendWakeCommand(context) != Result.SENT) return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            Thread.sleep(1_000)
            if (ServerHealth.probe() == ProbeResult.UP) return true
        }
        return false
    }
}
