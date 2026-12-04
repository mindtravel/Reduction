package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RelayDecisionTest {
    private val token = "0123456789abcdef0123456789abcdef"
    private val settings = RelaySettings(
        pollMillis = 1_000,
        restartBackoffMillis = 1_000,
        stopTimeoutMillis = 75_000,
    )

    @Test
    fun `RL09 stopped and paused intents never start a child at any time`() {
        val intents = listOf(
            RelayIntent(desired = RelayIntent.Desired.Stopped),
            RelayIntent(desired = RelayIntent.Desired.Running, pause = token),
        )
        val times = listOf(0L, 1_000L, 65_000L, 3_600_000L, 86_400_000L)
        val observed = Observed(
            ChildObservation.Running(0),
            ChildObservation.Running(0),
        )
        for (intent in intents) {
            for (now in times) {
                val actions = decide(intent, observed, now, settings)
                assertFalse(
                    "intent=$intent now=$now produced $actions",
                    actions.any { it is Action.StartListener || it is Action.StartTunnel },
                )
            }
        }
    }

    @Test
    fun `RL03 tunnel exited starts only after the configured backoff`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val observed = Observed(
            ChildObservation.Running(1_000),
            ChildObservation.Exited(5_000),
        )

        val before = decide(running, observed, 5_000, settings)
        assertTrue(before.contains(Action.WaitUntil(6_000)))
        assertFalse(before.any { it is Action.StartTunnel })

        val stillBefore = decide(running, observed, 5_999, settings)
        assertTrue(stillBefore.contains(Action.WaitUntil(6_000)))
        assertFalse(stillBefore.any { it is Action.StartTunnel })

        val after = decide(running, observed, 6_000, settings)
        assertTrue(after.contains(Action.StartTunnel))
    }

    @Test
    fun `RL03 listener exited stops the tunnel and restarts only the listener`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val actions = decide(
            running,
            Observed(
                ChildObservation.Exited(5_000),
                ChildObservation.Running(1_000),
            ),
            5_000,
            settings,
        )
        assertTrue(actions.contains(Action.Stop(Child.Tunnel)))
        assertTrue(actions.contains(Action.StartListener))
        assertFalse(actions.contains(Action.StartTunnel))
    }

    @Test
    fun `listener absent stops a stale tunnel and starts the listener`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val actions = decide(
            running,
            Observed(ChildObservation.Absent, ChildObservation.Running(1_000)),
            5_000,
            settings,
        )
        assertEquals(
            listOf(
                Action.Stop(Child.Tunnel),
                Action.StartListener,
                Action.WaitUntil(6_000),
            ),
            actions,
        )
    }

    @Test
    fun `RL01 running intent with an absent listener starts it`() {
        val running = RelayIntent(desired = RelayIntent.Desired.Running)
        val actions = decide(
            running,
            Observed(ChildObservation.Absent, ChildObservation.Absent),
            0,
            settings,
        )
        assertEquals(
            listOf(
                Action.StartListener,
                Action.WaitUntil(1_000),
            ),
            actions,
        )
    }
}
