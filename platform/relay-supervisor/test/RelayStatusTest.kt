package com.mindtravel.reduction.platform.relaysupervisor

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RelayStatusTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val stopped = RelayIntent(desired = RelayIntent.Desired.Stopped)

    private fun fakeSettings() = RelaySettings(
        pollMillis = 10,
        restartBackoffMillis = 100,
        stopTimeoutMillis = 100,
    )

    @Test
    fun `status reflects start ready exit with code and restart`() {
        val install = temporary.newFolder("status-lifecycle").toPath()
        val source = MutableIntentSource(
            RelayIntent(desired = RelayIntent.Desired.Running),
            install,
        )
        val launcher = FakeLauncher()
        val probe = MutableListenerProbe(listening = false)
        val store = RelayStatusStore(install)
        val supervisor = RelaySupervisor(
            source,
            launcher,
            FakeClock(),
            fakeSettings(),
            localPort = 18_781,
            listenerProbe = probe,
            statusStore = store,
        )
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("the listener was not launched") {
                launcher.listenerHandles.size == 1
            }
            awaitUntil("status never showed the listener running") {
                val status = store.read()
                status.supervisor != null &&
                    status.listener.state == ChildStatus.STATE_RUNNING &&
                    status.listener.starts == 1 &&
                    status.listener.pid == launcher.listenerHandles.single().pid &&
                    status.tunnel.state == ChildStatus.STATE_ABSENT
            }

            probe.listening = true

            awaitUntil("status never showed the listener ready and the tunnel running") {
                val status = store.read()
                status.listener.state == ChildStatus.STATE_READY &&
                    status.tunnel.state == ChildStatus.STATE_RUNNING &&
                    status.tunnel.starts == 1
            }

            val before = store.read()
            val listener = launcher.listenerHandles.single()
            launcher.tunnelHandles.single()
                .killExternally(code = 255, error = "banner exchange: Connection refused")

            awaitUntil("status never recorded the exit and its replacement") {
                val status = store.read()
                status.tunnel.starts == before.tunnel.starts + 1 &&
                    status.tunnel.pid != before.tunnel.pid &&
                    status.tunnel.state == ChildStatus.STATE_RUNNING &&
                    status.tunnel.lastExit?.code == 255 &&
                    status.tunnel.lastExit?.error == "banner exchange: Connection refused"
            }
            assertEquals(listener.pid, launcher.listenerHandles.single().pid)
        } finally {
            source.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }

    @Test
    fun `stale status with no supervisor reports null and absent children`() {
        val install = temporary.newFolder("status-stale").toPath()
        RelayStatusStore(install).write(
            RelayStatus(
                desired = RelayIntent.Desired.Running,
                paused = true,
                supervisor = SupervisorStatus(4_242, Instant.parse("2026-01-01T00:00:00Z")),
                listener = ChildStatus(
                    ChildStatus.STATE_READY,
                    111,
                    Instant.parse("2026-01-01T00:00:01Z"),
                    3,
                ),
                tunnel = ChildStatus(
                    ChildStatus.STATE_RUNNING,
                    222,
                    Instant.parse("2026-01-01T00:00:02Z"),
                    7,
                ),
                sourceAddress = "127.0.0.1",
            ),
        )

        val status = readStatus(install)

        assertNull(status.supervisor)
        assertEquals(ChildStatus.STATE_ABSENT, status.listener.state)
        assertNull(status.listener.pid)
        assertEquals(ChildStatus.STATE_ABSENT, status.tunnel.state)
        assertNull(status.tunnel.pid)
        assertEquals(RelayIntent.Desired.Running, status.desired)
        assertTrue(status.paused)
    }

    @Test
    fun `operation Status prints one JSON line with null supervisor and absent children`() {
        val install = temporary.newFolder("status-cli").toPath()
        RelayStatusStore(install).write(
            RelayStatus(
                desired = RelayIntent.Desired.Running,
                supervisor = SupervisorStatus(99, Instant.parse("2026-01-01T00:00:00Z")),
                listener = ChildStatus(
                    ChildStatus.STATE_READY,
                    123,
                    Instant.parse("2026-01-01T00:00:01Z"),
                    2,
                ),
            ),
        )
        val stdout = ByteArrayOutputStream()
        val original = System.out
        val exitCode: Int
        try {
            System.setOut(PrintStream(stdout, true, StandardCharsets.UTF_8.name()))
            exitCode = runMain(
                arrayOf("--install-dir", install.toString(), "--operation", "Status"),
            )
        } finally {
            System.setOut(original)
        }

        assertEquals(0, exitCode)
        val lines = stdout.toString(StandardCharsets.UTF_8.name()).trim().lines()
        assertEquals(1, lines.size)
        val json = JSONObject(lines.single())
        assertEquals(1, json.getInt("schema"))
        assertTrue(json.isNull("supervisor"))
        assertEquals(
            ChildStatus.STATE_ABSENT,
            json.getJSONObject("listener").getString("state"),
        )
        assertTrue(json.getJSONObject("listener").isNull("pid"))
    }

    @Test
    fun `a real child that exits non-zero leaves its last stderr line`() {
        val status = runRealChild(
            temporary.newFolder("status-real-line").toPath(),
            exitCode = 7,
            lastLine = "serve.py: error: Invalid relay token",
        )

        assertEquals(7, status.listener.lastExit?.code)
        assertEquals("serve.py: error: Invalid relay token", status.listener.lastExit?.error)
        assertTrue(status.listener.starts >= 1)
    }

    @Test
    fun `bearer credentials in a child stderr are redacted`() {
        val status = runRealChild(
            temporary.newFolder("status-real-bearer").toPath(),
            exitCode = 3,
            lastLine = "Authorization: Bearer xyz",
        )

        assertEquals(3, status.listener.lastExit?.code)
        assertEquals("Authorization: Bearer ***", status.listener.lastExit?.error)
    }

    private fun runRealChild(install: Path, exitCode: Int, lastLine: String): RelayStatus {
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val classPath = System.getProperty("java.class.path")
        val listener = listOf(
            java,
            "-cp",
            classPath,
            StderrMain::class.java.name,
            exitCode.toString(),
            lastLine,
        )
        val tunnel = listOf(
            java,
            "-cp",
            classPath,
            SleepMain::class.java.name,
            "60_000",
        )
        val log = install.resolve("public-sync").resolve(ChildErrorLog.LISTENER_FILE_NAME)
        val launcher = RecordingLauncher(
            ProcessRelayLauncher(listener, tunnel, log, null),
        )
        val source = MutableIntentSource(
            RelayIntent(desired = RelayIntent.Desired.Running),
            install,
        )
        val settings = RelaySettings(
            pollMillis = 25,
            restartBackoffMillis = 100,
            stopTimeoutMillis = 2_000,
            drainTimeoutMillis = 2_000,
            signalPollMillis = 25,
        )
        val store = RelayStatusStore(install)
        val supervisor = RelaySupervisor(
            source,
            launcher,
            SystemRelayClock,
            settings,
            localPort = 18_781,
            listenerProbe = ListenerProbe { _, _ -> false },
            statusStore = store,
        )
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        return try {
            awaitUntil("the child exit was not recorded", timeoutMillis = 10_000) {
                store.read().listener.lastExit != null
            }
            store.read()
        } finally {
            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)
            future.get(8, TimeUnit.SECONDS)
            for (handle in launcher.listenerHandles) {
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

        override fun start(child: Child, sourceAddress: String?): ChildHandle {
            val handle = delegate.start(child, sourceAddress)
            if (child == Child.Listener) listenerHandles += handle
            return handle
        }
    }
}
