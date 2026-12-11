package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayDecisionTest {
    private val settings = RelaySettings(
        pollMillis = 1_000,
        restartBackoffMillis = 2_000,
        stopTimeoutMillis = 5_000,
        signalPollMillis = 100,
        sourceAddressRefreshMillis = 5_000,
    )
    private val running = RelayIntent(desired = RelayIntent.Desired.Running)
    private val stopped = RelayIntent(desired = RelayIntent.Desired.Stopped)

    @Test
    fun `RL09 a stopped intent never starts a tunnel`() {
        val actions = decide(stopped, Observed(ChildObservation.Absent), 0, settings)
        assertFalse(actions.any { it == Action.StartTunnel })
        assertTrue(actions.contains(Action.WaitUntil(1_000)))
    }

    @Test
    fun `RL01 a running intent with no tunnel starts it`() {
        val actions = decide(running, Observed(ChildObservation.Absent), 0, settings)
        assertEquals(listOf(Action.StartTunnel, Action.WaitUntil(1_000)), actions)
    }

    @Test
    fun `RL03 a live tunnel is left alone`() {
        val actions = decide(running, Observed(ChildObservation.Running(0)), 1_000, settings)
        assertEquals(listOf(Action.WaitUntil(2_000)), actions)
    }

    @Test
    fun `RL03 an exited tunnel reconnects only after the backoff`() {
        val observed = Observed(ChildObservation.Exited(1_000))
        assertEquals(listOf(Action.WaitUntil(3_000)), decide(running, observed, 2_000, settings))
        assertEquals(listOf(Action.StartTunnel, Action.WaitUntil(4_000)),
            decide(running, observed, 3_000, settings))
    }

    @Test
    fun `no source address means wait and never start the tunnel`() {
        val actions = decide(running, Observed(ChildObservation.Absent, null), 0, settings)
        assertEquals(listOf(Action.WaitUntil(1_000)), actions)
        assertFalse(actions.any { it == Action.StartTunnel })
    }

    @Test
    fun `a returning source address starts the tunnel again`() {
        val actions = decide(running, Observed(ChildObservation.Absent, "192.0.2.10"), 1_000, settings)
        assertEquals(listOf(Action.StartTunnel, Action.WaitUntil(2_000)), actions)
    }

    @Test
    fun `RL05 stopping an absent tunnel still waits for the next poll`() {
        val actions = decide(stopped, Observed(ChildObservation.Absent), 500, settings)
        assertEquals(listOf(Action.WaitUntil(1_500)), actions)
    }
}
