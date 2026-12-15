package com.mindtravel.reduction.platform.android.audio

import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class WavRecorderCaptureTest {
    private class Capture : PcmInput {
        var running = false
        var released = true
        var onFrame: ((ShortArray) -> Unit)? = null
        private val listeners = mutableListOf<() -> Unit>()
        override fun access(route: PcmInput.Route) = MicrophoneAccess.AVAILABLE
        override fun isRunning() = running
        override fun resourceReleased() = released
        override fun onResourceReleased(observer: () -> Unit): AutoCloseable {
            listeners += observer
            return AutoCloseable { listeners.remove(observer) }
        }
        override fun start(route: PcmInput.Route, onFrame: (ShortArray) -> Unit, onFailure: (String) -> Unit): Boolean {
            this.onFrame = onFrame
            running = true
            released = false
            return true
        }
        override fun requestStop() { running = false }
        override fun stop() { running = false; release() }
        override fun cancel() { running = false; release() }
        fun release() {
            released = true
            listeners.toList().also { listeners.clear() }.forEach { it() }
        }
        fun feed(frame: ShortArray) = checkNotNull(onFrame)(frame)
    }

    private fun sample(index: Int): Short = (((index * 37) % 65536) - 32768).toShort()

    private fun feed(capture: Capture, frames: Int, offsetSamples: Int = 0) {
        repeat(frames) { frame ->
            capture.feed(ShortArray(1600) { i -> sample(offsetSamples + frame * 1600 + i) })
        }
    }

    private fun pcm(fromSample: Int, samples: Int): ByteArray {
        val out = ByteArray(samples * 2)
        for (i in 0 until samples) {
            val value = sample(fromSample + i).toInt()
            out[i * 2] = (value and 0xff).toByte()
            out[i * 2 + 1] = ((value shr 8) and 0xff).toByte()
        }
        return out
    }

    private fun allocated(action: () -> Unit): Long {
        val bean = Class.forName("java.lang.management.ManagementFactory").getMethod("getThreadMXBean").invoke(null)
        val measure = Class.forName("com.sun.management.ThreadMXBean")
            .getMethod("getThreadAllocatedBytes", java.lang.Long.TYPE)
        val id = Thread.currentThread().id
        val before = measure.invoke(bean, id) as Long
        action()
        return (measure.invoke(bean, id) as Long) - before
    }

    private fun record(name: String, value: JSONObject) {
        File("build/reports/phone-performance").mkdirs()
        File("build/reports/phone-performance/$name.json").writeText(value.toString(2))
    }

    @Test fun stopEncodesFullWavFromTheRecordingBufferOnce() {
        val warmCapture = Capture()
        val warmRecorder = WavRecorder(warmCapture)
        assertTrue(warmRecorder.startRecording())
        feed(warmCapture, 1)
        warmRecorder.stopRecording()
        val rows = JSONArray()
        val failures = mutableListOf<String>()
        for (seconds in listOf(15, 60, 600, 720)) {
            val capture = Capture()
            val recorder = WavRecorder(capture)
            assertTrue(recorder.startRecording())
            val frames = seconds * 10
            feed(capture, frames)
            val expected = WavEncoder.pcm16ToWav(pcm(0, frames * 1600))
            var wav: ByteArray? = null
            val start = System.nanoTime()
            val allocated = allocated { wav = recorder.stopRecording() }
            val elapsed = System.nanoTime() - start
            assertArrayEquals("full recording for ${seconds}s", expected, wav)
            assertTrue(capture.resourceReleased())
            val limit = expected.size + 64 * 1024L
            rows.put(JSONObject().put("seconds", seconds).put("wavBytes", expected.size)
                .put("allocatedBytes", allocated).put("limitBytes", limit).put("elapsedNs", elapsed))
            if (allocated > limit) failures += "${seconds}s allocated $allocated > $limit for ${expected.size}-byte WAV"
        }
        record("item8-wav-recorder-stop", JSONObject().put("rows", rows))
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    @Test fun cancelAndSilentStopKeepTheirOwnershipAndResetRules() {
        val capture = Capture()
        val recorder = WavRecorder(capture)
        assertTrue(recorder.startRecording())
        feed(capture, 10)
        recorder.cancelRecording()
        val cancelled = recorder.capturedAudio()
        assertArrayEquals(WavEncoder.pcm16ToWav(pcm(0, 10 * 1600)), cancelled)
        assertTrue(capture.resourceReleased())
        assertTrue(recorder.startRecording())
        feed(capture, 5, offsetSamples = 90_000)
        val wav = recorder.stopRecording()
        assertArrayEquals(WavEncoder.pcm16ToWav(pcm(90_000, 5 * 1600)), wav)
        assertTrue(recorder.startRecording())
        capture.feed(ShortArray(1600))
        assertNull("silent takes are returned as no sound", recorder.stopRecording())
        val silent = recorder.capturedAudio()
        assertNotNull("silent input stays available as diagnostic evidence", silent)
        assertArrayEquals(WavEncoder.pcm16ToWav(ByteArray(1600 * 2)), silent)
    }
}
