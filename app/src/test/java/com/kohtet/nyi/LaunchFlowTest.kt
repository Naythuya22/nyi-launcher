package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchFlowTest {

    private val flow = LaunchFlow()

    @Test
    fun `server already up loads the UI without waking Termux`() {
        assertEquals(LaunchDecision.LoadUi, flow.onFirstProbe(ProbeResult.UP))
    }

    @Test
    fun `server down asks to wake Termux`() {
        assertEquals(LaunchDecision.WakeTermux, flow.onFirstProbe(ProbeResult.DOWN))
    }

    @Test
    fun `poll keeps waiting while server is still starting`() {
        assertEquals(LaunchDecision.KeepWaiting, flow.onPoll(ProbeResult.DOWN, attempt = 1))
        assertEquals(LaunchDecision.KeepWaiting, flow.onPoll(ProbeResult.DOWN, attempt = 44))
        // v0.8.1: still waiting at 90 s and 179 s (cold load was 88 s).
        assertEquals(LaunchDecision.KeepWaiting, flow.onPoll(ProbeResult.DOWN, attempt = 90))
        assertEquals(LaunchDecision.KeepWaiting, flow.onPoll(ProbeResult.DOWN, attempt = 179))
    }

    @Test
    fun `poll loads UI as soon as server answers`() {
        assertEquals(LaunchDecision.LoadUi, flow.onPoll(ProbeResult.UP, attempt = 3))
        // Even on the very last allowed attempt, up means up.
        assertEquals(LaunchDecision.LoadUi, flow.onPoll(ProbeResult.UP, attempt = 180))
    }

    @Test
    fun `poll gives up with timeout failure after max attempts`() {
        assertEquals(
            LaunchDecision.ShowFailure(LaunchFailure.WAKE_TIMEOUT),
            flow.onPoll(ProbeResult.DOWN, attempt = 180)
        )
    }

    @Test
    fun `wake command starts the agent server detached`() {
        val command = TermuxWakeCommand.ARGUMENTS.joinToString(" ")
        assertTrue(command.contains("cd ~/ai-agent"))
        assertTrue(command.contains("python server.py"))
        assertEquals("/data/data/com.termux/files/usr/bin/bash", TermuxWakeCommand.BASH_PATH)
    }

    @Test
    fun `wake command is lock and log guarded`() {
        // v0.8: exactly one starter (atomic mkdir lock), stale lock
        // reclaimed only when its pid is dead, output to a real log.
        val command = TermuxWakeCommand.ARGUMENTS.joinToString(" ")
        assertTrue(command.contains("mkdir ~/.nyi/server.lock"))
        assertTrue(command.contains("kill -0"))
        assertTrue(command.contains("server.pid"))
        assertTrue(command.contains(">> ~/.nyi/server.log"))
        assertTrue(!command.contains("server.py >/dev/null"))
        // Wrapper removes the lock when the server exits (idle too).
        assertTrue(command.contains("rm -rf ~/.nyi/server.lock"))
    }

    @Test
    fun `poll budget covers the measured cold start`() {
        // Device 2026-12-14: engine load alone 88.23 s; old 45 s
        // budget failed mid-start. v0.8.1 waits 180 s, re-sending
        // the wake at 30 s and 90 s.
        assertEquals(180, LaunchFlow.MAX_POLL_ATTEMPTS)
        assertEquals(setOf(30, 90), LaunchFlow.RESEND_AT_ATTEMPTS)
    }

    @Test
    fun `wake command lock is hardened`() {
        val command = TermuxWakeCommand.ARGUMENTS.joinToString(" ")
        // Wrapper writes its own pid inside the lock before python.
        assertTrue(command.contains("server.lock/pid"))
        // Pid-reuse guard: reclaim only if cmdline is not server.py.
        assertTrue(command.contains("/proc/"))
        assertTrue(command.contains("cmdline"))
        // Fresh lock with no pid yet is "starting", not reclaimed.
        assertTrue(command.contains("fresh lock"))
        assertTrue(command.contains("-lt 60"))
        // Detach + bounded wake-lock against HyperOS freeze/sleep.
        assertTrue(command.contains("setsid"))
        assertTrue(command.contains("nohup"))
        assertTrue(command.contains("termux-wake-lock"))
        assertTrue(command.contains("termux-wake-unlock"))
        assertTrue(command.contains("sleep 240"))
    }

    @Test
    fun `server URL is localhost port 8080`() {
        assertEquals("http://127.0.0.1:8080/", NyiServer.URL)
    }
}
