package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.process.ChildProcesses
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LegacyRelaySupervisorTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun launchSupervisor(root: File): Process {
        val java = File(System.getProperty("java.home"), "bin/java").absolutePath
        val process = ProcessBuilder(java, "-cp", System.getProperty("java.class.path"),
            LegacyRelayFixture::class.java.name, File(root, "public-sync").absolutePath)
            .redirectErrorStream(true).start()
        val ready = File(root, "public-sync/ready")
        val deadline = System.currentTimeMillis() + 10_000
        while (!ready.isFile && System.currentTimeMillis() < deadline && process.isAlive) Thread.sleep(20)
        if (!ready.isFile) throw AssertionError("fixture supervisor did not start: " + process.inputStream.bufferedReader().readText())
        return process
    }

    @Test fun recognizedSupervisorIsAskedToStopThroughItsOwnMarker() {
        val root = temporary.newFolder("root")
        val process = launchSupervisor(root)
        try {
            val result = LegacyRelaySupervisor.retire(root, 5_000)
            assertEquals("stopped", result?.outcome)
            assertTrue("supervisor must exit after its stop marker", process.waitFor(2, TimeUnit.SECONDS))
            assertFalse("the stop marker must be consumed after a clean exit",
                File(root, "public-sync/supervisor.stop").exists())
        } finally {
            if (process.isAlive) process.destroyForcibly()
            process.waitFor()
        }
    }

    @Test fun unknownLockHolderIsReportedAndNeverKilled() {
        val root = temporary.newFolder("unknown")
        val directory = File(root, "public-sync").apply { mkdirs() }
        val lock = File(directory, "supervisor.lock")
        // The current test process holds the lock but wrote a mismatching start time: it is not ours to stop.
        FileChannel.open(lock.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use { channel ->
            val held = try { channel.tryLock() } catch (_: OverlappingFileLockException) { null }
            requireNotNull(held)
            File(directory, "status.json").writeText(JSONObject().put("supervisor",
                JSONObject().put("pid", ProcessHandle.current().pid()).put("startedAt", "2000-01-01T00:00:00Z")).toString())
            val result = LegacyRelaySupervisor.retire(root, 100)
            assertEquals("unrecognized", result?.outcome)
            assertFalse("an unknown holder must not receive a stop marker",
                File(directory, "supervisor.stop").exists())
            assertTrue("the current process must remain alive", ProcessHandle.current().isAlive)
            held.release()
        }
    }

    @Test fun freeLockMeansNoPreviousSupervisor() {
        val root = temporary.newFolder("free")
        val directory = File(root, "public-sync").apply { mkdirs() }
        File(directory, "supervisor.lock").writeText("")
        assertNull(LegacyRelaySupervisor.retire(root, 100))
    }
}
