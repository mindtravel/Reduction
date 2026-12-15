package com.mindtravel.reduction.platform.android.voice

import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.platform.android.model.voice.VoiceDetector
import com.mindtravel.reduction.platform.android.model.wake.KeywordSpotterModel
import com.mindtravel.reduction.runtime.api.audio.MicrophoneAccess
import com.mindtravel.reduction.runtime.api.audio.PcmInput
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class TurnRecorderCaptureTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Capture : PcmInput {
        var running = false
        var released = true
        var onFrame: ((ShortArray) -> Unit)? = null
        var onFailure: ((String) -> Unit)? = null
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
            this.onFailure = onFailure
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
        fun fail(message: String) {
            running = false
            release()
            checkNotNull(onFailure)(message)
        }
    }

    private class Speech : VoiceDetector {
        var speech = true
        var resets = 0
        override fun reset() { resets++ }
        override fun isSpeech(frame: ShortArray) = speech
        override fun release() = Unit
    }

    private fun spotter(): KeywordSpotterModel {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return type.getMethod("allocateInstance", Class::class.java)
            .invoke(unsafe, KeywordSpotterModel::class.java) as KeywordSpotterModel
    }

    private fun recorder(capture: Capture, voice: VoiceDetector, log: DiagnosticLog? = null): TurnRecorder =
        if (log == null) TurnRecorder(capture, voice, spotter())
        else TurnRecorder(capture, voice, spotter()) { log }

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

    @Test fun captionSnapshotReadsOnlyTailFromTheRecordingBuffer() {
        val rows = JSONArray()
        val failures = mutableListOf<String>()
        for (seconds in listOf(15, 60, 600, 720)) {
            val capture = Capture()
            val voice = Speech()
            val recorder = recorder(capture, voice)
            val started = AtomicInteger()
            assertTrue(recorder.start({ started.incrementAndGet() }, {}, {}, {}, {}))
            val frames = seconds * 10
            feed(capture, frames)
            var wav: ByteArray? = null
            val tailSamples = minOf(frames * 1600, 15 * WavEncoder.SAMPLE_RATE)
            val before = System.nanoTime()
            val allocated = allocated { wav = recorder.snapshotWav() }
            val elapsed = System.nanoTime() - before
            val expected = WavEncoder.pcm16ToWav(pcm((frames * 1600 - tailSamples), tailSamples))
            assertArrayEquals("tail WAV for ${seconds}s", expected, wav)
            val limit = expected.size + 16 * 1024L
            rows.put(JSONObject().put("seconds", seconds).put("frames", frames)
                .put("tailBytes", expected.size).put("allocatedBytes", allocated)
                .put("limitBytes", limit).put("elapsedNs", elapsed).put("speechStarts", started.get()))
            if (allocated > limit) failures += "${seconds}s allocated $allocated > $limit for ${expected.size}-byte WAV"
            // A later frame must not alter an already returned caption WAV.
            val returned = checkNotNull(wav)
            capture.feed(ShortArray(1600) { i -> sample(frames * 1600 + i) })
            assertArrayEquals("snapshot must own its bytes", expected, returned)
            val next = recorder.snapshotWav()
            val nextExpected = WavEncoder.pcm16ToWav(pcm((frames * 1600 + 1600 - tailSamples), tailSamples))
            assertArrayEquals("moving tail for ${seconds}s", nextExpected, next)
            recorder.cancel()
        }
        record("item8-turn-recorder-snapshot", JSONObject().put("rows", rows))
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    @Test fun stopReusesOneFullWavForDiagnosticsAndTranscript() {
        val rows = JSONArray()
        val failures = mutableListOf<String>()
        for (seconds in listOf(15, 60, 600)) {
            val capture = Capture()
            val voice = Speech()
            val recorder = recorder(capture, voice)
            assertTrue(recorder.start({}, {}, {}, {}, {}))
            val frames = seconds * 10
            feed(capture, frames)
            val expected = WavEncoder.pcm16ToWav(pcm(0, frames * 1600))
            var wav: ByteArray? = null
            val start = System.nanoTime()
            val allocated = allocated {
                val stopped = recorder.stop()
                wav = if (stopped.speech) stopped.wav else null
                stopped.persistEvidence()
            }
            val elapsed = System.nanoTime() - start
            assertArrayEquals("full recording for ${seconds}s", expected, wav)
            val limit = expected.size + 16 * 1024L
            rows.put(JSONObject().put("seconds", seconds).put("wavBytes", expected.size)
                .put("allocatedBytes", allocated).put("limitBytes", limit).put("elapsedNs", elapsed))
            if (allocated > limit) failures += "${seconds}s allocated $allocated > $limit for ${expected.size}-byte WAV"
        }
        record("item8-turn-recorder-stop", JSONObject().put("rows", rows))
        assertTrue(failures.joinToString("; "), failures.isEmpty())
    }

    @Test fun cancelImmediatelyAllowsACleanNextTakeAndSilenceReturnsNoSound() {
        val capture = Capture()
        val voice = Speech()
        val recorder = recorder(capture, voice)
        assertTrue(recorder.start({}, {}, {}, {}, {}))
        feed(capture, 10)
        recorder.cancel()
        assertTrue(capture.resourceReleased())
        assertTrue(recorder.start({}, {}, {}, {}, {}))
        feed(capture, 5, offsetSamples = 50_000)
        val stopped = recorder.stop()
        val wav = if (stopped.speech) stopped.wav else null
        assertArrayEquals(WavEncoder.pcm16ToWav(pcm(50_000, 5 * 1600)), wav)
        voice.speech = false
        assertTrue(recorder.start({}, {}, {}, {}, {}))
        feed(capture, 2)
        val silent = recorder.stop()
        assertNull(if (silent.speech) silent.wav else null)
        assertTrue(silent.wav != null && !silent.speech)
        val failed = recorder(capture, voice)
        var error = ""
        assertTrue(failed.start({}, {}, {}, {}, { error = it }))
        capture.fail("microphone lost")
        assertEquals("microphone lost", error)
        assertTrue(capture.resourceReleased())
        val failedStop = failed.stop()
        assertNull(if (failedStop.speech) failedStop.wav else null)
    }

    @Test fun stopDefersAudioEvidencePersistenceUntilTheExplicitOffThreadStep() {
        val log = DiagnosticLog(temporary.newFolder())
        val capture = Capture()
        val voice = Speech()
        val recorder = recorder(capture, voice, log)
        try {
            assertTrue(recorder.start({}, {}, {}, {}, {}))
            feed(capture, 10)
            val stopped = recorder.stop()
            val wav = checkNotNull(stopped.wav)
            fun events() = log.traceIds().flatMap { id ->
                val rows = log.readTrace(id)
                (0 until rows.length()).map { rows.getJSONObject(it) }
            }
            assertTrue("audio evidence must wait for explicit persistence", events().none {
                it.getString("eventType") == "capture.audio.persisted"
            })
            val before = System.nanoTime()
            stopped.persistEvidence()
            val elapsed = System.nanoTime() - before
            val rows = events()
            val data = JSONObject(log.readEvidence(rows.single { it.getString("eventType") == "capture.audio.persisted" }
                .getJSONObject("dataRef")).toString(Charsets.UTF_8))
            val evidence = data.getJSONObject("evidence")
            assertArrayEquals(wav, log.readEvidence(evidence))
            assertTrue(rows.any { it.getString("eventType") == "device.released" })
            java.io.File("build/reports/phone-performance/item8-turn-recorder-evidence.json").apply {
                parentFile?.mkdirs()
                writeText(JSONObject().put("wavBytes", wav.size).put("persistedNs", elapsed)
                    .put("audioEvents", rows.count { it.getString("eventType") == "capture.audio.persisted" })
                    .put("releaseEvents", rows.count { it.getString("eventType") == "device.released" }).toString(2))
            }
        } finally { log.close() }
    }
}
