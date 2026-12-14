package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RelaySupervisorFakeTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val running = RelayIntent(desired = RelayIntent.Desired.Running)
    private val stopped = RelayIntent(desired = RelayIntent.Desired.Stopped)

    private fun settings(backoff: Long = 100, stopTimeout: Long = 100) = RelaySettings(
        pollMillis = 10,
        restartBackoffMillis = backoff,
        stopTimeoutMillis = stopTimeout,
    )

    @Test
    fun `RL03 a killed child is replaced by a different handle while the other handle stays`() {
        val source = MutableIntentSource(running, temporary.newFolder("rl03").toPath())
        val launcher = FakeLauncher()
        val supervisor = RelaySupervisor(source, launcher, FakeClock(), settings())
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("both children never started") {
                launcher.listenerHandles.size == 1 && launcher.tunnelHandles.size == 1
            }
            val listener = launcher.listenerHandles.single()
            val tunnel = launcher.tunnelHandles.single()

            tunnel.killExternally()

            awaitUntil("the killed tunnel was not replaced") {
                launcher.tunnelHandles.size >= 2
            }
            assertSame(listener, launcher.listenerHandles.single())
            assertNotSame(tunnel, launcher.tunnelHandles.last())
        } finally {
            source.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }

    @Test
    fun `RL05 stop waits for exit`() {
        val source = MutableIntentSource(running, temporary.newFolder("rl05-wait").toPath())
        val launcher = FakeLauncher()
        val supervisor = RelaySupervisor(source, launcher, FakeClock(), settings(stopTimeout = 42))
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("both children never started") {
                launcher.listenerHandles.size == 1 && launcher.tunnelHandles.size == 1
            }
            val handles = launcher.listenerHandles + launcher.tunnelHandles
            handles.forEach { handle ->
                handle.beforeAwait = {
                    assertTrue("relay-supervisor.md RL05: waited before signaling every child", handles.all { it.terminated })
                }
            }

            source.intent = stopped

            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            for (handle in handles) {
                assertTrue("child ${handle.pid} was not terminated", handle.terminated)
                assertEquals(listOf(42L), handle.awaitTimeouts)
            }
        } finally {
            source.intent = stopped
            executor.shutdownNow()
        }
    }

    @Test
    fun `RL05 a child that never exits yields Unconfirmed`() {
        val source = MutableIntentSource(running, temporary.newFolder("rl05-unconfirmed").toPath())
        val launcher = FakeLauncher()
        val supervisor = RelaySupervisor(source, launcher, FakeClock(), settings(stopTimeout = 43))
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("both children never started") {
                launcher.listenerHandles.size == 1 && launcher.tunnelHandles.size == 1
            }
            val handles = launcher.listenerHandles + launcher.tunnelHandles
            for (handle in handles) handle.exitOnTerminate = false

            source.intent = stopped

            assertEquals(SupervisorOutcome.STOP_UNCONFIRMED, future.get(5, TimeUnit.SECONDS))
            for (handle in handles) {
                assertTrue("child ${handle.pid} was not terminated", handle.terminated)
                assertEquals(listOf(43L), handle.awaitTimeouts)
            }
        } finally {
            source.intent = stopped
            executor.shutdownNow()
        }
    }

    @Test
    fun `the tunnel is not started while the listener is alive but not listening`() {
        val source = MutableIntentSource(running, temporary.newFolder("not-ready").toPath())
        val launcher = FakeLauncher()
        val probe = MutableListenerProbe(listening = false)
        val supervisor = RelaySupervisor(
            source,
            launcher,
            FakeClock(),
            settings(),
            localPort = 18_781,
            listenerProbe = probe,
        )
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("the listener never started") { launcher.listenerHandles.size == 1 }
            awaitUntil("the readiness probe was not polled") { probe.calls.get() > 20 }
            assertTrue("tunnel started before the listener was ready", launcher.tunnelHandles.isEmpty())

            probe.listening = true

            awaitUntil("the tunnel did not start when the probe turned ready") {
                launcher.tunnelHandles.size == 1
            }
        } finally {
            source.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }

    @Test
    fun `a foreign listener bound to the port does not count as ready when our handle is dead`() {
        val source = MutableIntentSource(running, temporary.newFolder("foreign-ready").toPath())
        val launcher = FakeLauncher()
        val probe = MutableListenerProbe(listening = true)
        val supervisor = RelaySupervisor(
            source,
            launcher,
            FakeClock(),
            settings(),
            localPort = 18_781,
            listenerProbe = probe,
        )
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("both children never started") {
                launcher.listenerHandles.size == 1 && launcher.tunnelHandles.size == 1
            }
            val deadListener = launcher.listenerHandles.single()

            deadListener.killExternally()

            awaitUntil("the dead listener was not restarted even though the port probe says listening") {
                launcher.listenerHandles.size >= 2
            }
            assertNotSame(deadListener, launcher.listenerHandles.last())
        } finally {
            source.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }

    @Test
    fun `a disappearing source address withholds the tunnel and its return starts one`() {
        val source = MutableIntentSource(running, temporary.newFolder("source-address").toPath())
        val launcher = FakeLauncher()
        val probe = MutableListenerProbe(listening = true)
        val address = MutableSourceAddress("192.0.2.10")
        val supervisor = RelaySupervisor(
            source,
            launcher,
            FakeClock(),
            settings(),
            localPort = 18_781,
            listenerProbe = probe,
            sourceAddressLookup = address,
        )
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("the tunnel never started with a source address") {
                launcher.tunnelHandles.size == 1
            }
            val tunnel = launcher.tunnelHandles.single()

            address.address = null
            tunnel.killExternally()
            val callsAfterRemoval = address.calls.get()
            awaitUntil("the source address was not read again") {
                address.calls.get() > callsAfterRemoval + 20
            }
            assertTrue(
                "tunnel started while the interface had no source address",
                launcher.tunnelHandles.size == 1,
            )

            address.address = "192.0.2.11"

            awaitUntil("the tunnel did not start when the source address returned") {
                launcher.tunnelHandles.size >= 2
            }
        } finally {
            source.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }

    @Test
    fun `RL04 a second supervisor on the same install dir launches nothing`() {
        val install = temporary.newFolder("rl04").toPath()
        val firstSource = MutableIntentSource(running, install)
        val firstLauncher = FakeLauncher()
        val first = RelaySupervisor(firstSource, firstLauncher, FakeClock(), settings())
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { first.run() }
        try {
            awaitUntil("the first supervisor never launched a child") {
                firstLauncher.listenerHandles.isNotEmpty()
            }

            val secondLauncher = FakeLauncher()
            val second = RelaySupervisor(
                MutableIntentSource(running, install),
                secondLauncher,
                FakeClock(),
                settings(),
            )
            assertEquals(SupervisorOutcome.ALREADY_RUNNING, second.run())
            assertTrue(secondLauncher.listenerHandles.isEmpty())
            assertTrue(secondLauncher.tunnelHandles.isEmpty())
        } finally {
            firstSource.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }
}
