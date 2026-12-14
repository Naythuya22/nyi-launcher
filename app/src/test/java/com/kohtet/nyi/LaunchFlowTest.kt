package com.kohtet.nyi

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LaunchFlowTest {

    private val flow = LaunchFlow(maxPollAttempts = 45)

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
    }

    @Test
    fun `poll loads UI as soon as server answers`() {
        assertEquals(LaunchDecision.LoadUi, flow.onPoll(ProbeResult.UP, attempt = 3))
        // Even on the very last allowed attempt, up means up.
        assertEquals(LaunchDecision.LoadUi, flow.onPoll(ProbeResult.UP, attempt = 45))
    }

    @Test
    fun `poll gives up with timeout failure after max attempts`() {
        assertEquals(
            LaunchDecision.ShowFailure(LaunchFailure.WAKE_TIMEOUT),
            flow.onPoll(ProbeResult.DOWN, attempt = 45)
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
    fun `server URL is localhost port 8080`() {
        assertEquals("http://127.0.0.1:8080/", NyiServer.URL)
    }
}
