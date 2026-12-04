package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RealProcessSupervisorTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun `RL03 real child is replaced after a kill and RL05 stop leaves no child alive`() {
        val install = temporary.newFolder("real-process").toPath()
        val command = listOf(
            Paths.get(System.getProperty("java.home"), "bin", "java").toString(),
            "-cp",
            System.getProperty("java.class.path"),
            SleepMain::class.java.name,
            "60_000",
        )
        val launcher = RecordingLauncher(ProcessRelayLauncher(command, command))
        val source = MutableIntentSource(
            RelayIntent(desired = RelayIntent.Desired.Running),
            install,
        )
        val settings = RelaySettings(
            pollMillis = 25,
            restartBackoffMillis = 200,
            stopTimeoutMillis = 3_000,
        )
        val supervisor = RelaySupervisor(source, launcher, SystemRelayClock, settings)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }

        try {
            awaitUntil("both real children never started", timeoutMillis = 8_000) {
                launcher.listenerHandles.size == 1 && launcher.tunnelHandles.size == 1
            }
            val listener = launcher.listenerHandles.single()
            val tunnel = launcher.tunnelHandles.single()

            ProcessHandle.of(tunnel.pid).ifPresent { it.destroyForcibly() }
            val killedAt = System.nanoTime()

            awaitUntil("the real tunnel was not replaced", timeoutMillis = 8_000) {
                launcher.tunnelHandles.size >= 2 && launcher.tunnelHandles.last().isAlive
            }
            val elapsedMillis = (System.nanoTime() - killedAt) / 1_000_000
            assertTrue("replacement took ${elapsedMillis}ms", elapsedMillis < 5_000)
            assertSame(listener, launcher.listenerHandles.single())
            assertNotSame(tunnel, launcher.tunnelHandles.last())

            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)

            assertEquals(SupervisorOutcome.STOPPED, future.get(8, TimeUnit.SECONDS))
            val handles = launcher.listenerHandles + launcher.tunnelHandles
            for (handle in handles) {
                assertTrue("child ${handle.pid} survived stop", !handle.isAlive)
                assertTrue(
                    "process ${handle.pid} survived stop",
                    ProcessHandle.of(handle.pid).map { !it.isAlive }.orElse(true),
                )
            }
        } finally {
            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)
            if (!future.isDone) {
                supervisor.requestStop()
                future.cancel(true)
            }
            for (handle in launcher.listenerHandles + launcher.tunnelHandles) {
                ProcessHandle.of(handle.pid).ifPresent {
                    if (it.isAlive) it.destroyForcibly()
                }
            }
            executor.shutdownNow()
        }
    }

    private class RecordingLauncher(
        private val delegate: RelayLauncher,
    ) : RelayLauncher {
        val listenerHandles = CopyOnWriteArrayList<ChildHandle>()
        val tunnelHandles = CopyOnWriteArrayList<ChildHandle>()

        override fun start(child: Child, sourceAddress: String?): ChildHandle {
            val handle = delegate.start(child, sourceAddress)
            when (child) {
                Child.Listener -> listenerHandles += handle
                Child.Tunnel -> tunnelHandles += handle
            }
            return handle
        }
    }
}
