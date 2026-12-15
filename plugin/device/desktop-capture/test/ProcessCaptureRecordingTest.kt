package com.mindtravel.reduction.plugin.device.desktopcapture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.TimeUnit

class ProcessCaptureRecordingTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(10)

    private class StubbornProcess : Process() {
        @Volatile var alive = true
        private val sink = ByteArrayOutputStream()
        override fun getOutputStream(): OutputStream = sink
        override fun getInputStream() = ByteArrayInputStream(ByteArray(0))
        override fun getErrorStream() = ByteArrayInputStream(ByteArray(0))
        override fun waitFor(): Int { while (alive) Thread.sleep(5); return 0 }
        override fun waitFor(timeout: Long, unit: TimeUnit): Boolean {
            val until = System.nanoTime() + unit.toNanos(timeout)
            while (alive && System.nanoTime() < until) Thread.sleep(5)
            return !alive
        }
        override fun exitValue(): Int = if (alive) throw IllegalThreadStateException() else 0
        override fun destroy() = Unit
        override fun destroyForcibly(): Process = this
        override fun isAlive(): Boolean = alive
    }

    @Test fun forceReleaseReportsUnconfirmedUntilExitIsObserved() {
        val process = StubbornProcess()
        val recording = ProcessCaptureRecording(process)
        assertFalse("a process that ignores termination is not confirmed released", recording.forceRelease())
        assertTrue(process.isAlive)
        process.alive = false
        assertTrue("confirmed exit is reported as released", recording.forceRelease())
    }
}
