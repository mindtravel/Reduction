package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RelayStopOperationTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val running = RelayIntent(desired = RelayIntent.Desired.Running)
    private val stopped = RelayIntent(desired = RelayIntent.Desired.Stopped)

    private fun writeConfig(install: Path, stopTimeoutMillis: Long) {
        Files.writeString(
            install.resolve("public-sync.json"),
            """{"stopTimeoutMillis":$stopTimeoutMillis,"signalPollMillis":10}""",
            StandardCharsets.UTF_8,
        )
    }

    @Test
    fun `operation Stop stops a running supervisor within a second and waits for it`() {
        val install = temporary.newFolder("stop-prompt").toPath()
        writeConfig(install, stopTimeoutMillis = 5_000)
        val source = FileIntentSource(install)
        source.write(running)
        val launcher = FakeLauncher()
        val settings = RelaySettings(
            pollMillis = 1_000,
            restartBackoffMillis = 1_000,
            stopTimeoutMillis = 5_000,
            drainTimeoutMillis = 1_000,
            signalPollMillis = 10,
        )
        val supervisor = RelaySupervisor(
            source,
            launcher,
            SystemRelayClock,
            settings,
            localPort = 18_781,
            listenerProbe = ListenerProbe { _, _ -> true },
            sourceAddressLookup = SourceAddressLookup { LoopbackHosts.ipv4 },
            stopSignal = FileStopSignal(install),
        )
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit<SupervisorOutcome> { supervisor.run() }

        try {
            awaitUntil("the supervisor never launched a listener") {
                launcher.listenerHandles.isNotEmpty()
            }

            val before = System.nanoTime()
            val exitCode = runMain(arrayOf("--install-dir", install.toString(), "--operation", "Stop"))
            val elapsedMillis = (System.nanoTime() - before) / 1_000_000

            assertEquals(0, exitCode)
            assertTrue("Stop took ${elapsedMillis}ms", elapsedMillis < 1_000)
            assertEquals(SupervisorOutcome.STOPPED, future.get(1, TimeUnit.SECONDS))
            assertTrue(launcher.listenerHandles.all { it.terminated })
        } finally {
            source.write(stopped)
            if (!future.isDone) {
                supervisor.requestStop()
                future.cancel(true)
            }
            executor.shutdownNow()
        }
    }

    @Test
    fun `operation Stop reports unconfirmed when a stuck holder keeps the lock`() {
        val install = temporary.newFolder("stop-stuck").toPath()
        writeConfig(install, stopTimeoutMillis = 50)
        FileIntentSource(install).write(running)

        val directory = install.resolve("public-sync")
        Files.createDirectories(directory)
        val channel = FileChannel.open(
            directory.resolve("supervisor.lock"),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        )
        val lock = channel.lock()
        val stderr = ByteArrayOutputStream()
        val original = System.err
        val exitCode: Int
        try {
            System.setErr(PrintStream(stderr, true, StandardCharsets.UTF_8.name()))
            exitCode = runMain(arrayOf("--install-dir", install.toString(), "--operation", "Stop"))
        } finally {
            System.setErr(original)
            lock.release()
            channel.close()
        }

        assertEquals(1, exitCode)
        assertTrue(
            "stderr did not report the unconfirmed exit: ${stderr.toString(StandardCharsets.UTF_8)}",
            stderr.toString(StandardCharsets.UTF_8).contains("Relay supervisor exit is unconfirmed"),
        )
    }
}
