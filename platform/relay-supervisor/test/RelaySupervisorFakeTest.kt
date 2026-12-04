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
