package com.kohtet.nyi

/** Where the ညီ web UI lives on the phone. */
object NyiServer {
    const val HOST = "127.0.0.1"
    const val PORT = 8080
    const val URL = "http://$HOST:$PORT/"
}

/**
 * The exact command Termux is asked to run when the server is down.
 *
 * `nohup ... &` detaches the server from the short-lived shell Termux
 * spawns for us, so the server keeps running after that shell exits.
 * Output goes to /dev/null: this launcher is not a log viewer, and the
 * server has its own logging inside Termux.
 */
object TermuxWakeCommand {
    const val BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
    const val WORKDIR = "/data/data/com.termux/files/home/ai-agent"
    val ARGUMENTS: Array<String> = arrayOf(
        "-lc",
        "cd ~/ai-agent && nohup python server.py >/dev/null 2>&1 &"
    )
}

/** Result of one health-check request to the local server. */
enum class ProbeResult { UP, DOWN }

/** Failure screens the owner can land on. Each maps to Burmese text + retry. */
enum class LaunchFailure {
    TERMUX_MISSING,
    PERMISSION_DENIED,
    WAKE_TIMEOUT,
    SERVER_DIED
}

/** What MainActivity should do next. */
sealed interface LaunchDecision {
    data object LoadUi : LaunchDecision
    data object WakeTermux : LaunchDecision
    data object KeepWaiting : LaunchDecision
    data class ShowFailure(val failure: LaunchFailure) : LaunchDecision
}

/**
 * Pure decision logic for the launch sequence, kept free of Android APIs
 * so it can be unit-tested on the JVM:
 *
 *   probe ──up──▶ load UI
 *     │
 *    down ──▶ wake Termux ──▶ poll once a second ──up──▶ load UI
 *                                  │
 *                                  └─ still down after maxPollAttempts ──▶ error
 */
class LaunchFlow(private val maxPollAttempts: Int = 45) {

    /** First check after the app opens (or after tapping retry). */
    fun onFirstProbe(result: ProbeResult): LaunchDecision =
        if (result == ProbeResult.UP) LaunchDecision.LoadUi
        else LaunchDecision.WakeTermux

    /**
     * One poll after the wake command was sent.
     * [attempt] is 1-based: the first poll after waking is attempt 1.
     */
    fun onPoll(result: ProbeResult, attempt: Int): LaunchDecision = when {
        result == ProbeResult.UP -> LaunchDecision.LoadUi
        attempt >= maxPollAttempts ->
            LaunchDecision.ShowFailure(LaunchFailure.WAKE_TIMEOUT)
        else -> LaunchDecision.KeepWaiting
    }
}
