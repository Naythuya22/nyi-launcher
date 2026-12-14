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

    /**
     * v0.8.1 hardening over the v0.8 lock:
     *  - the wrapper writes its own pid into server.lock/pid (and
     *    server.pid) before running python, closing the pid-write race;
     *  - a lock is reclaimed only when its pid is dead OR the pid was
     *    reused by a process whose cmdline is not server.py;
     *  - a fresh lock (<60 s) with no pid yet means "starting", never
     *    deleted out from under the starter;
     *  - setsid detach (nohup fallback) + a bounded termux-wake-lock
     *    (pid-checked unlock after 240 s, and on server exit) so
     *    HyperOS sleep/freeze cannot strangle the ~90 s cold load;
     *  - the wrapper only removes the lock / wake-lock if it still
     *    owns them (pid match), so a late exit cannot steal a newer
     *    server's lock.
     */
    val ARGUMENTS: Array<String> = arrayOf(
        "-lc",
        "cd ~/ai-agent && mkdir -p ~/.nyi && " +
            "if ! mkdir ~/.nyi/server.lock 2>/dev/null; then " +
            "pid=\$(cat ~/.nyi/server.lock/pid 2>/dev/null); " +
            "[ -n \"\$pid\" ] || pid=\$(cat ~/.nyi/server.pid 2>/dev/null); " +
            "if [ -n \"\$pid\" ] && kill -0 \$pid 2>/dev/null && " +
            "tr '\\0' ' ' < /proc/\$pid/cmdline 2>/dev/null | grep -q server.py; then " +
            "echo \"\$(date '+%F %T') wake: server already starting/running pid=\$pid\" >> ~/.nyi/server.log; exit 0; fi; " +
            "now=\$(date +%s); mt=\$(stat -c %Y ~/.nyi/server.lock 2>/dev/null || echo 0); " +
            "if [ -z \"\$pid\" ] && [ \$((now-mt)) -lt 60 ]; then " +
            "echo \"\$(date '+%F %T') wake: server starting (fresh lock)\" >> ~/.nyi/server.log; exit 0; fi; " +
            "rm -rf ~/.nyi/server.lock; mkdir ~/.nyi/server.lock 2>/dev/null || exit 0; fi; " +
            "echo \"\$(date '+%F %T') wake: starting server\" >> ~/.nyi/server.log; " +
            "command -v termux-wake-lock >/dev/null 2>&1 && termux-wake-lock 2>/dev/null; " +
            "wrapper='echo \$\$ > ~/.nyi/server.lock/pid; echo \$\$ > ~/.nyi/server.pid; " +
            "(sleep 240; if [ \"\$(cat ~/.nyi/server.lock/pid 2>/dev/null)\" = \"\$\$\" ]; then " +
            "command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock 2>/dev/null; fi) & " +
            "python server.py >> ~/.nyi/server.log 2>&1; " +
            "if [ \"\$(cat ~/.nyi/server.lock/pid 2>/dev/null)\" = \"\$\$\" ]; then " +
            "command -v termux-wake-unlock >/dev/null 2>&1 && termux-wake-unlock 2>/dev/null; " +
            "rm -rf ~/.nyi/server.lock; fi'; " +
            "if command -v setsid >/dev/null 2>&1; then " +
            "setsid bash -c \"\$wrapper\" >/dev/null 2>&1 < /dev/null & " +
            "else nohup bash -c \"\$wrapper\" >/dev/null 2>&1 < /dev/null & fi"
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
class LaunchFlow(private val maxPollAttempts: Int = MAX_POLL_ATTEMPTS) {

    companion object {
        /**
         * v0.8.1: 180 s. Device-proven 2026-12-14: cold engine load
         * alone took 88.23 s, so the old 45 s budget showed the
         * failure screen while the server was still starting and
         * pushed the owner to open Termux by hand.
         */
        const val MAX_POLL_ATTEMPTS = 180

        /** Poll attempts at which the wake command is re-sent. */
        val RESEND_AT_ATTEMPTS = setOf(30, 90)
    } {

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
