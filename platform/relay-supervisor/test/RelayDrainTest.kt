package com.mindtravel.reduction.platform.relaysupervisor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Paths
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RelayDrainTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
    private val classPath = System.getProperty("java.class.path")

    private fun command(main: Class<*>, argument: String): List<String> =
        listOf(java, "-cp", classPath, main.name, argument)

    @Test
    fun `stop waits for a grandchild that outlives the listener`() {
        val install = temporary.newFolder("drain-wait").toPath()
        val launcher = RecordingLauncher(
            ProcessRelayLauncher(
                command(SpawningListenerMain::class.java, "2000"),
                command(SleepMain::class.java, "60_000"),
            ),
        )
        val source = MutableIntentSource(
            RelayIntent(desired = RelayIntent.Desired.Running),
            install,
        )
        val settings = RelaySettings(
            pollMillis = 25,
            restartBackoffMillis = 200,
            stopTimeoutMillis = 3_000,
            // The grandchild is a JVM that sleeps two seconds after it has started. Under a
            // loaded release gate its start alone has taken more than three seconds, so a
            // five second budget reported the stop as unconfirmed. The budget is not what
            // this test is about; it only has to be longer than any real start.
            drainTimeoutMillis = 60_000,
            signalPollMillis = 25,
        )
        val supervisor = RelaySupervisor(source, launcher, SystemRelayClock, settings)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        var grandchildren = emptyList<ProcessHandle>()

        try {
            awaitUntil("both real children never started") {
                launcher.listenerHandles.size == 1 && launcher.tunnelHandles.size == 1
            }
            val listener = launcher.listenerHandles.single()
            awaitUntil("the listener never spawned a grandchild") {
                descendantsOf(listener.pid).any { it.isAlive }
            }
            grandchildren = descendantsOf(listener.pid)

            val before = System.nanoTime()
            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)

            assertEquals(SupervisorOutcome.STOPPED, future.get(70, TimeUnit.SECONDS))
            assertTrue("the grandchild was still running when stop returned", grandchildren.none { it.isAlive })
            val elapsedMillis = (System.nanoTime() - before) / 1_000_000
            assertTrue(
                "stop returned after ${elapsedMillis}ms without waiting for the grandchild",
                elapsedMillis >= 500,
            )
        } finally {
            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)
            if (!future.isDone) {
                supervisor.requestStop()
                future.cancel(true)
            }
            grandchildren.forEach { if (it.isAlive) it.destroyForcibly() }
            (launcher.listenerHandles + launcher.tunnelHandles).forEach { handle ->
                ProcessHandle.of(handle.pid).ifPresent {
                    if (it.isAlive) it.destroyForcibly()
                }
            }
            executor.shutdownNow()
        }
    }

    @Test
    fun `a tiny drain timeout reports Unconfirmed while the grandchild still runs`() {
        val install = temporary.newFolder("drain-timeout").toPath()
        val launcher = RecordingLauncher(
            ProcessRelayLauncher(
                command(SpawningListenerMain::class.java, "5000"),
                command(SleepMain::class.java, "60_000"),
            ),
        )
        val source = MutableIntentSource(
            RelayIntent(desired = RelayIntent.Desired.Running),
            install,
        )
        val settings = RelaySettings(
            pollMillis = 25,
            restartBackoffMillis = 200,
            stopTimeoutMillis = 3_000,
            drainTimeoutMillis = 10,
            signalPollMillis = 25,
        )
        val supervisor = RelaySupervisor(source, launcher, SystemRelayClock, settings)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        var grandchildren = emptyList<ProcessHandle>()

        try {
            awaitUntil("both real children never started") {
                launcher.listenerHandles.size == 1 && launcher.tunnelHandles.size == 1
            }
            val listener = launcher.listenerHandles.single()
            awaitUntil("the listener never spawned a grandchild") {
                descendantsOf(listener.pid).any { it.isAlive }
            }
            grandchildren = descendantsOf(listener.pid)

            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)

            assertEquals(SupervisorOutcome.STOP_UNCONFIRMED, future.get(8, TimeUnit.SECONDS))
            assertTrue(
                "the grandchild should still be running when the drain times out",
                grandchildren.any { it.isAlive },
            )
        } finally {
            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)
            if (!future.isDone) {
                supervisor.requestStop()
                future.cancel(true)
            }
            grandchildren.forEach { if (it.isAlive) it.destroyForcibly() }
            (launcher.listenerHandles + launcher.tunnelHandles).forEach { handle ->
                ProcessHandle.of(handle.pid).ifPresent {
                    if (it.isAlive) it.destroyForcibly()
                }
            }
            executor.shutdownNow()
        }
    }

    private fun descendantsOf(pid: Long): List<ProcessHandle> =
        ProcessHandle.of(pid).map { it.descendants().toList() }.orElse(emptyList())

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
