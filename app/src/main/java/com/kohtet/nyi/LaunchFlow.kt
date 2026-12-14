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
 * v0.8 (R53 reliability): lock + log. The old command was a bare
 * `nohup python server.py >/dev/null 2>&1 &` — the 30 s re-send could
 * start a second server racing for port 8080, and every failure
 * (port taken, import error) vanished into /dev/null, so a failed
 * 07:32 breakfast reminder left no evidence at all.
 *
 * Now: an atomic mkdir lock (~/.nyi/server.lock) admits exactly one
 * starter; a stale lock whose pid is dead is reclaimed once; the
 * server runs under a wrapper that removes the lock when it exits
 * (idle shutdown included); stdout/stderr append to ~/.nyi/server.log
 * with a timestamped start line, so the next failure is diagnosable
 * from Termux with `tail ~/.nyi/server.log`.
 */
object TermuxWakeCommand {
    const val BASH_PATH = "/data/data/com.termux/files/usr/bin/bash"
    const val WORKDIR = "/data/data/com.termux/files/home/ai-agent"
    const val LOCK_DIR = "~/.nyi/server.lock"
    const val LOG_FILE = "~/.nyi/server.log"
    val ARGUMENTS: Array<String> = arrayOf(
        "-lc",
        "cd ~/ai-agent && mkdir -p ~/.nyi && " +
            "if ! mkdir ~/.nyi/server.lock 2>/dev/null; then " +
            "pid=\$(cat ~/.nyi/server.pid 2>/dev/null); " +
            "if [ -n \"\$pid\" ] && kill -0 \$pid 2>/dev/null; then " +
            "echo \"\$(date '+%F %T') wake: server already starting/running pid=\$pid\" >> ~/.nyi/server.log; exit 0; fi; " +
            "rm -rf ~/.nyi/server.lock; mkdir ~/.nyi/server.lock 2>/dev/null || exit 0; fi; " +
            "echo \"\$(date '+%F %T') wake: starting server\" >> ~/.nyi/server.log; " +
            "nohup bash -c 'python server.py >> ~/.nyi/server.log 2>&1; rm -rf ~/.nyi/server.lock' >/dev/null 2>&1 & " +
            "echo \$! > ~/.nyi/server.pid"
    )
}

/**
 * Pre-wake policy (v0.8), pure so it is unit-tested: wake the server
 * [PREWAKE_MINUTES] before a firing so cold start + compose happen
 * before the bell, not after it. A firing closer than that needs no
 * pre-wake — the firing path wakes the server itself.
 */
object PreWakePolicy {
    const val PREWAKE_MINUTES = 5L

    /** When to pre-wake for [firing], or null if too close / past. */
    fun preWakeAt(firing: Firing, now: java.time.LocalDateTime): java.time.LocalDateTime? {
        val at = firing.at.minusMinutes(PREWAKE_MINUTES)
        return if (at.isAfter(now)) at else null
    }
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
