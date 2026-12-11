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
    fun `status reflects tunnel running exit with code and restart`() {
        val install = temporary.newFolder("status-lifecycle").toPath()
        val source = MutableIntentSource(RelayIntent(desired = RelayIntent.Desired.Running), install)
        val launcher = FakeLauncher()
        val store = RelayStatusStore(install)
        val supervisor = RelaySupervisor(source, launcher, FakeClock(), fakeSettings(), statusStore = store)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        try {
            awaitUntil("the tunnel was not launched") { launcher.tunnelHandles.size == 1 }
            awaitUntil("status never showed the tunnel running") {
                val status = store.read()
                status.supervisor != null &&
                    status.tunnel.state == ChildStatus.STATE_RUNNING &&
                    status.tunnel.starts == 1 &&
                    status.tunnel.pid == launcher.tunnelHandles.single().pid
            }

            val before = store.read()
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
        } finally {
            source.intent = stopped
            assertEquals(SupervisorOutcome.STOPPED, future.get(5, TimeUnit.SECONDS))
            executor.shutdownNow()
        }
    }

    @Test
    fun `stale status with no supervisor reports null and an absent tunnel`() {
        val install = temporary.newFolder("status-stale").toPath()
        RelayStatusStore(install).write(
            RelayStatus(
                desired = RelayIntent.Desired.Running,
                supervisor = SupervisorStatus(4_242, Instant.parse("2026-01-01T00:00:00Z")),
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
        assertEquals(ChildStatus.STATE_ABSENT, status.tunnel.state)
        assertNull(status.tunnel.pid)
        assertEquals(RelayIntent.Desired.Running, status.desired)
    }

    @Test
    fun `operation Status prints one JSON line with null supervisor and an absent tunnel`() {
        val install = temporary.newFolder("status-cli").toPath()
        RelayStatusStore(install).write(
            RelayStatus(
                desired = RelayIntent.Desired.Running,
                supervisor = SupervisorStatus(99, Instant.parse("2026-01-01T00:00:00Z")),
                tunnel = ChildStatus(ChildStatus.STATE_RUNNING, 123, Instant.parse("2026-01-01T00:00:01Z"), 2),
            ),
        )
        val stdout = ByteArrayOutputStream()
        val original = System.out
        val exitCode: Int
        try {
            System.setOut(PrintStream(stdout, true, StandardCharsets.UTF_8.name()))
            exitCode = runMain(arrayOf("--install-dir", install.toString(), "--operation", "Status"))
        } finally {
            System.setOut(original)
        }

        assertEquals(0, exitCode)
        val lines = stdout.toString(StandardCharsets.UTF_8.name()).trim().lines()
        assertEquals(1, lines.size)
        val json = JSONObject(lines.single())
        assertEquals(1, json.getInt("schema"))
        assertTrue(json.isNull("supervisor"))
        assertEquals(ChildStatus.STATE_ABSENT, json.getJSONObject("tunnel").getString("state"))
        assertTrue(json.getJSONObject("tunnel").isNull("pid"))
    }

    @Test
    fun `a real tunnel that exits non-zero leaves its last stderr line`() {
        val status = runRealChild(
            temporary.newFolder("status-real-line").toPath(),
            exitCode = 7,
            lastLine = "ssh: connect to host relay port 22: Connection refused",
        )
        assertEquals(7, status.tunnel.lastExit?.code)
        assertEquals("ssh: connect to host relay port 22: Connection refused", status.tunnel.lastExit?.error)
        assertTrue(status.tunnel.starts >= 1)
    }

    @Test
    fun `bearer credentials in a tunnel stderr are redacted`() {
        val status = runRealChild(
            temporary.newFolder("status-real-bearer").toPath(),
            exitCode = 3,
            lastLine = "Authorization: Bearer xyz",
        )
        assertEquals(3, status.tunnel.lastExit?.code)
        assertEquals("Authorization: Bearer ***", status.tunnel.lastExit?.error)
    }

    private fun runRealChild(install: Path, exitCode: Int, lastLine: String): RelayStatus {
        val java = Paths.get(System.getProperty("java.home"), "bin", "java").toString()
        val classPath = System.getProperty("java.class.path")
        val tunnel = listOf(java, "-cp", classPath, StderrMain::class.java.name, exitCode.toString(), lastLine)
        val log = install.resolve("public-sync").resolve(ChildErrorLog.TUNNEL_FILE_NAME)
        val launcher = RecordingLauncher(ProcessRelayLauncher(tunnel, log))
        val source = MutableIntentSource(RelayIntent(desired = RelayIntent.Desired.Running), install)
        val settings = RelaySettings(
            pollMillis = 25,
            restartBackoffMillis = 100,
            stopTimeoutMillis = 2_000,
            signalPollMillis = 25,
        )
        val store = RelayStatusStore(install)
        val supervisor = RelaySupervisor(source, launcher, SystemRelayClock, settings, statusStore = store)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }
        return try {
            awaitUntil("the child exit was not recorded", timeoutMillis = 10_000) {
                store.read().tunnel.lastExit != null
            }
            store.read()
        } finally {
            source.intent = RelayIntent(desired = RelayIntent.Desired.Stopped)
            future.get(8, TimeUnit.SECONDS)
            for (handle in launcher.tunnelHandles) {
                ProcessHandle.of(handle.pid).ifPresent { if (it.isAlive) it.destroyForcibly() }
            }
            executor.shutdownNow()
        }
    }

    private class RecordingLauncher(
        private val delegate: RelayLauncher,
    ) : RelayLauncher {
        val tunnelHandles = CopyOnWriteArrayList<ChildHandle>()

        override fun start(child: Child, sourceAddress: String?): ChildHandle {
            val handle = delegate.start(child, sourceAddress)
            tunnelHandles += handle
            return handle
        }
    }
}
