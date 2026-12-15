package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.checks.application.testLibrary
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executor

class VoiceSubmissionLatencyTest {
    @get:Rule val temporary = TemporaryFolder()

    private data class Library(val name: String, val traces: Int, val segments: Int)
    private val libraries = listOf(Library("small", 12, 60), Library("large", 2717, 67307))

    @Test fun interactionSubmissionDoesNotTraverseUnrelatedDiagnosticLibrary() {
        val report = JSONObject().put("libraries", JSONArray()).put("samples", JSONArray())
        val samples = mutableListOf<JSONObject>()
        for (library in libraries) {
            val root = temporary.newFolder()
            val stats = writeLibrary(root, library)
            val log = DiagnosticLog.configure(root, "voice-latency-fixture", Executor { }, {})
            try {
                val fixture = fixture(root, log)
                fixture.use {
                    for (kind in listOf("voice", "text")) repeat(5) { sample ->
                        log.ioStats.reset()
                        var savedAt = 0L
                        var armed = true
                        fixture.conversation.onChange = {
                            if (armed && savedAt == 0L) savedAt = System.nanoTime()
                        }
                        val started = System.nanoTime()
                        val accepted = if (kind == "voice") {
                            fixture.conversation.submitVoice("latency-${library.name}-$sample-${UUID.randomUUID()}", "口述的一句话 $sample", "[]", null, "capture-fixture-${library.name}-$sample")
                        } else {
                            fixture.conversation.submit("键盘的一句话 $sample")
                        }
                        val returned = System.nanoTime()
                        armed = false
                        val finish = if (savedAt > 0) savedAt else returned
                        val io = log.ioStats
                        val row = JSONObject().put("library", library.name).put("kind", kind).put("sample", sample)
                            .put("accepted", accepted).put("saveMs", (finish - started) / 1_000_000.0)
                            .put("findTracesMs", io.findTracesNanos / 1_000_000.0)
                            .put("lockWaitMs", io.lockWaitNanos / 1_000_000.0)
                            .put("findTracesCalls", io.findTracesCalls)
                            .put("directoriesListed", io.directoriesListed)
                            .put("directoryEntries", io.directoryEntries)
                            .put("filesInspected", io.filesInspected)
                            .put("segmentsScanned", io.segmentsScanned)
                            .put("traceRootListings", io.traceRootListings)
                            .put("listedSyntheticTraces", io.listedTraceIds.count { it.startsWith("trace-") })
                            .put("scannedSyntheticTraces", io.scannedTraceIds.count { it.startsWith("trace-") })
                            .put("share", if (finish > started) io.findTracesNanos.toDouble() / (finish - started) else 0.0)
                        samples += row
                        report.getJSONArray("samples").put(row)
                        assertTrue(row.toString(), accepted)
                    }
                }
            } finally { log.close() }
            report.getJSONArray("libraries").put(stats)
        }
        System.getenv("REDUCTION_VOICE_LATENCY_REPORT")?.let { File(it).writeText(report.toString(2) + "\n") }
        val interaction = samples
        assertTrue("interactive submissions must not list unrelated diagnostic directories: $interaction",
            interaction.all { it.getInt("traceRootListings") == 0 && it.getInt("listedSyntheticTraces") == 0 })
        assertTrue("interactive submissions must not inspect unrelated diagnostic segments: $interaction",
            interaction.all { it.getInt("filesInspected") == 0 && it.getInt("scannedSyntheticTraces") == 0 })
        assertTrue("interactive submissions must not search diagnostic traces: $interaction",
            interaction.all { it.getInt("findTracesCalls") == 0 })
        for (kind in listOf("voice", "text")) {
            val fields = listOf("directoriesListed", "directoryEntries", "filesInspected", "segmentsScanned",
                "traceRootListings", "listedSyntheticTraces", "scannedSyntheticTraces")
            val small = samples.filter { it.getString("library") == "small" && it.getString("kind") == kind }
            val large = samples.filter { it.getString("library") == "large" && it.getString("kind") == kind }
            assertEquals(small.size, large.size)
            for (field in fields) {
                assertEquals("$kind $field must not grow with unrelated diagnostic library size",
                    small.map { it.getInt(field) }, large.map { it.getInt(field) })
            }
        }
    }

    private fun writeLibrary(root: File, library: Library): JSONObject {
        val v2 = File(root, "v2")
        val traces = File(v2, "traces").apply { mkdirs() }
        val positions = JSONObject()
        val process = "00000000-0000-0000-0000-000000000000"
        val extras = library.segments % library.traces
        for (trace in 0 until library.traces) {
            val id = "trace-" + trace.toString().padStart(5, '0')
            val folder = File(traces, id).apply { mkdirs() }
            val count = library.segments / library.traces + if (trace < extras) 1 else 0
            for (segment in 1..count) {
                val name = segment.toString().padStart(16, '0') + "-" + process + ".jsonl"
                val file = File(folder, name)
                file.writeBytes(byteArrayOf(10))
                positions.put("traces/$id/$name", 1)
            }
        }
        val index = File(v2, "index/references.json")
        index.parentFile.mkdirs()
        val body = JSONObject().put("schemaVersion", 2).put("references", JSONObject()).put("positions", positions)
        val hash = MessageDigest.getInstance("SHA-256").digest(canonical(body).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        index.writeText(JSONObject(body.toString()).put("sha256", hash).toString())
        return JSONObject().put("name", library.name).put("traces", library.traces).put("segments", library.segments)
    }

    private fun canonical(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is JSONObject -> value.keys().asSequence().toList().sorted()
            .joinToString(",", "{", "}") { JSONObject.quote(it) + ":" + canonical(value.get(it)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { canonical(value.get(it)) }
        is String -> JSONObject.quote(value)
        is Number -> JSONObject.numberToString(value)
        else -> value.toString()
    }

    private class Fixture(val log: DiagnosticLog, val conversation: Conversation, val scope: CoroutineScope) : AutoCloseable {
        override fun close() { scope.coroutineContext[kotlinx.coroutines.Job]?.cancel() }
    }

    private fun fixture(root: File, log: DiagnosticLog): Fixture {
        val store = testLibrary(root)
        val history = HistoryRepository(store, File(root, "conversation.context")) { log }
        val settings = TestSettingsGateway(AppSettings(autoSpeak = false).let { value ->
            value.copy(roleModels = value.roleModels.copy(assistant = value.roleModels.assistant.copy(plugin = "deepseek",
                apis = value.roleModels.assistant.apis + ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi(
                    "https://fixture.invalid/v1", "fixture-model", "fixture-key")))))
        })
        val emitter = TestEventSink()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val audio = object : AudioGateway {
            override fun transcribe(apiKey: String, wav: ByteArray): String = error("No transcription expected")
            override fun synthesize(apiKey: String, text: String, voice: String): ByteArray = error("No speech expected")
        }
        val output = object : SpeechOutput {
            override fun start(onStart: () -> Unit, onDone: () -> Unit): Long = error("No playback expected")
            override suspend fun send(pcm: ByteArray, token: Long): Boolean = error("No playback expected")
            override fun finish(token: Long) = Unit
            override fun stop() = Unit
        }
        val cache = TtsCache(File(root, "tts"))
        val speech = SpeechController(settings, ReplyStreamer(TtsSynthesizer(audio, cache), output, scope), cache, emitter)
        val engine = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {}
        }
        val controller = ChatController(settings, engine, speech = speech, say = {}, emitter = emitter, scope = scope)
        val conversation = Conversation(settings, history, CardRepository(store, File(root, "card-cache")),
            com.mindtravel.reduction.plugin.skill.PromptPack, controller, emitter, { "2026-12-15" })
        return Fixture(log, conversation, scope)
    }
}
