package com.mindtravel.reduction.plugin.device.desktopcapture

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.Timeout
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

object BlockedPlaybackFixture {
    @JvmStatic fun main(args: Array<String>) {
        CountDownLatch(1).await()
    }
}

class SystemAudioTest {
    @get:Rule val timeout: Timeout = Timeout.seconds(20)

    private fun javaExecutable() = File(System.getProperty("java.home"),
        "bin/" + if (System.getProperty("os.name").startsWith("Windows")) "java.exe" else "java")

    private fun startBlockedPlayback(): Process = ProcessBuilder(
        javaExecutable().path, "-cp", System.getProperty("java.class.path"), BlockedPlaybackFixture::class.java.name)
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()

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

    @Test fun forceSilenceReportsFailureWhenTheOwnedProcessDoesNotExit() {
        val process = StubbornProcess()
        val audio = SystemAudio(playback = { process }, recording = { error("recording is not used") })
        assertTrue(audio.play(ByteArray(2)) { true })
        assertFalse("a process that ignores termination is not reported as stopped", audio.forceSilence(50))
        assertTrue(process.isAlive)
        process.alive = false
        assertTrue("confirmed exit is reported as stopped", audio.forceSilence(50))
    }

    @Test fun silenceReturnsAfterBoundedWaitWhenProcessIgnoresTermination() {
        val process = StubbornProcess()
        val audio = SystemAudio(playback = { process }, recording = { error("recording is not used") })
        assertTrue(audio.play(ByteArray(2)) { true })
        val stopper = CompletableFuture.runAsync { audio.silence() }
        try {
            try {
                stopper.get(2, TimeUnit.SECONDS)
            } catch (_: java.util.concurrent.TimeoutException) {
                fail("silence waited without a deadline")
            }
            assertTrue(process.isAlive)
        } finally {
            process.alive = false
        }
        assertTrue("confirmed exit is reported after the stubborn process ends", audio.forceSilence(50))
    }

    @Test fun forceSilenceEndsTheRecordedProcessHandle() {
        val spawned = CopyOnWriteArrayList<Process>()
        val audio = SystemAudio(playback = { startBlockedPlayback().also { spawned += it } },
            recording = { error("recording is not used") })
        val writer = thread(isDaemon = true, name = "fixture-forced-playback-writer") {
            audio.play(ByteArray(1024 * 1024))
        }
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (spawned.isEmpty() && System.nanoTime() < until) Thread.sleep(10)
            val process = spawned.firstOrNull()
            assertTrue("playback process did not start", process != null && process.isAlive)
            Thread.sleep(100)
            assertTrue("forced silence did not confirm exit", audio.forceSilence(1000))
            assertFalse("playback process is alive after forced silence", process!!.isAlive)
            writer.join(2000)
            assertFalse("playback write remained blocked after forced silence", writer.isAlive)
        } finally {
            spawned.forEach { if (it.isAlive) { it.destroyForcibly(); it.waitFor(3, TimeUnit.SECONDS) } }
            writer.join(1000)
        }
    }

    @Test fun stopEndsPlaybackWhosePipeWriteIsBlocked() {
        val spawned = CopyOnWriteArrayList<Process>()
        val audio = SystemAudio(playback = { startBlockedPlayback().also { spawned += it } },
            recording = { error("recording is not used") })
        var writeFailure: Throwable? = null
        val writer = thread(isDaemon = true, name = "fixture-playback-writer") {
            try { audio.play(ByteArray(1024 * 1024)) } catch (error: Throwable) { writeFailure = error }
        }
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (spawned.isEmpty() && System.nanoTime() < until) Thread.sleep(10)
            val process = spawned.firstOrNull()
            assertTrue("playback process did not start: $writeFailure", process != null && process.isAlive)
            Thread.sleep(100)
            assertTrue("fixture playback write should be blocked on the child pipe", writer.isAlive)
            val speaker = audio.Speech { it() }
            val stopper = CompletableFuture.runAsync { speaker.stop() }
            try {
                stopper.get(2, TimeUnit.SECONDS)
            } catch (error: java.util.concurrent.TimeoutException) {
                fail("speaker.stop did not return while playback was blocked")
            }
            assertFalse("playback process is still alive after stop returned", process!!.isAlive)
            writer.join(2000)
            assertFalse("playback write remained blocked after stop", writer.isAlive)
        } finally {
            spawned.forEach { if (it.isAlive) { it.destroyForcibly(); it.waitFor(3, TimeUnit.SECONDS) } }
            writer.join(1000)
        }
    }
}
