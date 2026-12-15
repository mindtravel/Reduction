package com.mindtravel.reduction.plugin.standard.voice

import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class TaskResultSpeechTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Output : SpeechOutput {
        private var next = 0L
        private val done = java.util.concurrent.ConcurrentHashMap<Long, () -> Unit>()
        val finishes = LinkedBlockingQueue<Long>()
        @Volatile var sessions = 0
        override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
            val token = ++next
            sessions++
            done[token] = onDone
            onStart()
            return token
        }
        override suspend fun send(pcm: ByteArray, token: Long) = true
        override fun finish(token: Long) { finishes.put(token) }
        override fun stop() { done.clear() }
        fun complete(token: Long) { done.remove(token)?.invoke() }
    }

    private class Fixture(root: File) : AutoCloseable {
        val synthesized = CopyOnWriteArrayList<String>()
        val output = Output()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val cache = TtsCache(File(root, "tts"))
        private val gateway = object : AudioGateway {
            override fun transcribe(apiKey: String, wav: ByteArray) = ""
            override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
                synthesized += text
                return ByteArray(2400) { (it % 17).toByte() }
            }
        }
        private val settings = object : SettingsGateway {
            override fun load() = AppSettings(apiKey = "fixture", autoSpeak = true, voice = "stella")
        }
        val controller = SpeechController(settings,
            ReplyStreamer(TtsSynthesizer(gateway, cache), output, scope, diagnosticLog = { null }), cache,
            object : EventSink { override fun emit(event: NativeEvent) = Unit })
        fun awaitFinish(): Long = requireNotNull(output.finishes.poll(5, TimeUnit.SECONDS)) { "speech did not finish" }
        override fun close() { controller.dispose(); scope.cancel() }
    }

    private fun step(event: String, state: String) = JSONObject().put("event", event).put("state", state)

    @Test fun taskResultsWaitForSpeechRecordingOrVoiceThenSpeakOnceInArrivalOrder() {
        val traces = JSONArray()

        Fixture(temporary.newFolder()).use { f ->
            val trace = JSONArray()
            f.controller.autoReadIfIdle("idle-result", "空闲结果")
            val token = f.awaitFinish()
            assertEquals("idle-result", f.controller.playingId)
            trace.put(step("CX12", "Busy"))
            f.output.complete(token)
            assertNull(f.controller.playingId)
            trace.put(step("CX13", "Idle"))
            assertEquals("空闲结果", f.synthesized.joinToString(""))
            assertEquals(1, f.output.sessions)
            traces.put(trace)
        }

        Fixture(temporary.newFolder()).use { f ->
            val trace = JSONArray()
            f.controller.speak("current", "正在说话")
            val current = f.awaitFinish()
            assertEquals("current", f.controller.playingId)
            trace.put(step("CX12", "Busy"))
            val before = f.synthesized.size
            f.controller.autoReadIfIdle("first-result", "第一条结果")
            f.controller.autoReadIfIdle("second-result", "第二条结果")
            assertEquals(1, f.output.sessions)
            assertEquals(before, f.synthesized.size)
            trace.put(step("CX08", "Pending"))
            trace.put(step("CX11", "Pending"))
            f.output.complete(current)
            val pending = f.awaitFinish()
            assertEquals("first-result", f.controller.playingId)
            assertEquals(2, f.output.sessions)
            trace.put(step("CX09", "Busy"))
            f.output.complete(pending)
            assertNull(f.controller.playingId)
            trace.put(step("CX13", "Idle"))
            val spoken = f.synthesized.drop(before).joinToString("")
            assertTrue(spoken.contains("第一条结果"))
            assertTrue(spoken.contains("第二条结果"))
            assertTrue(spoken.indexOf("第一条结果") < spoken.indexOf("第二条结果"))
            assertEquals(2, f.output.sessions)
            traces.put(trace)
        }

        Fixture(temporary.newFolder()).use { f ->
            val trace = JSONArray()
            f.controller.hold("push-to-talk", true)
            trace.put(step("CX12", "Busy"))
            f.controller.autoReadIfIdle("recorded-result", "录完再播")
            assertEquals(0, f.output.sessions)
            trace.put(step("CX08", "Pending"))
            f.controller.autoReadIfIdle("second-result", "第二条")
            assertEquals(0, f.output.sessions)
            trace.put(step("CX11", "Pending"))
            f.controller.hold("push-to-talk", false)
            val token = f.awaitFinish()
            assertEquals("recorded-result", f.controller.playingId)
            assertEquals(1, f.output.sessions)
            trace.put(step("CX09", "Busy"))
            f.output.complete(token)
            assertNull(f.controller.playingId)
            trace.put(step("CX13", "Idle"))
            val spoken = f.synthesized.joinToString("")
            assertTrue(spoken.indexOf("录完再播") < spoken.indexOf("第二条"))
            traces.put(trace)
        }

        Fixture(temporary.newFolder()).use { f ->
            val trace = JSONArray()
            f.controller.speak("current", "正在说话")
            val token = f.awaitFinish()
            trace.put(step("CX12", "Busy"))
            f.controller.autoReadIfIdle("cancelled-result", "不该播")
            trace.put(step("CX08", "Pending"))
            f.controller.stop(notify = true)
            assertNull(f.controller.playingId)
            trace.put(step("CX10", "Dropped"))
            f.output.complete(token)
            f.controller.hold("probe", true)
            f.controller.hold("probe", false)
            assertEquals(1, f.output.sessions)
            assertFalse(f.synthesized.joinToString("").contains("不该播"))
            traces.put(trace)
        }

        Fixture(temporary.newFolder()).use { f ->
            val trace = JSONArray()
            f.controller.speak("current", "正在说话")
            val token = f.awaitFinish()
            trace.put(step("CX12", "Busy"))
            f.controller.autoReadIfIdle("cleared-result", "历史删了也不播")
            trace.put(step("CX08", "Pending"))
            f.controller.stop(notify = false)
            f.controller.discardPending()
            assertNull(f.controller.playingId)
            trace.put(step("CX10", "Dropped"))
            f.output.complete(token)
            f.controller.hold("probe", true)
            f.controller.hold("probe", false)
            assertEquals(1, f.output.sessions)
            assertFalse(f.synthesized.joinToString("").contains("历史删了也不播"))
            traces.put(trace)
        }

        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val process = ProcessBuilder("node",
            File(root, "dev/checks/plugin/standard/voice/task-result-speech.mjs").path, traces.toString())
            .directory(root).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        assertTrue("Task result speech state machine failed:\n$output", process.waitFor(30, TimeUnit.SECONDS))
        assertEquals(output, 0, process.exitValue())
    }
}
