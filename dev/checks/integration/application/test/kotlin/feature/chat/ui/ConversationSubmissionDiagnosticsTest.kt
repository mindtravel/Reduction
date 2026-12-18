package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation

import com.mindtravel.reduction.checks.application.blockPersonalWrites
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.checks.application.testLibrary
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class ConversationSubmissionDiagnosticsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun malformedAttachmentsAndInvalidVoiceIdentityAreRecordedBeforeAnyInputOrModel() {
        fixture().use { f ->
            assertFalse(f.conversation.submitWithPictures("original text remains", "[{ malformed"))
            assertFalse(f.conversation.submitVoice("bad\u0000id", "original voice text", "[]"))
            assertEquals(0, f.calls.get())
            assertEquals(2, f.log.traceIds().size)
            val rows = f.rows()
            assertEquals(setOf("attachment_invalid", "voice_identity_invalid"), rows.filter { it.first.getString("eventType") == "conversation.submission.finished" }
                .map { it.second.getString("reason") }.toSet())
            assertFalse(rows.any { it.first.getString("eventType").startsWith("model.") || it.first.getString("eventType") == "conversation.input.submitted" })
            val raw = rows.single { it.first.getString("eventType") == "conversation.submission.started" && it.second.getString("source") == "pictures" }.second
            // The rejected submission is identified by its sizes; its text is not copied into diagnostics.
            assertEquals("original text remains".length, raw.getInt("length"))
            assertEquals("[{ malformed".length, raw.getInt("attachmentRequestLength"))
            assertFalse(raw.has("raw"))
            assertEquals(0, JSONArray(f.conversation.historyJson()).length())
        }
    }

    @Test fun parsedImageIdentitySurvivesAnAttachmentStorageFailure() {
        val root = temporary.newFolder()
        File(root, "card-cache").mkdirs()
        File(root, "card-cache/draft-media").writeText("block the real media directory")
        fixture(root).use { f ->
            val bytes = byteArrayOf(1, 2, 3, 4)
            val request = JSONArray().put(JSONObject().put("name", "fixture.png").put("mediaType", "image/png")
                .put("base64", java.util.Base64.getEncoder().encodeToString(bytes))).toString()
            assertFalse(f.conversation.submitWithPictures("keep my text", request))
            assertEquals(0, f.calls.get())
            val rows = f.rows()
            val parsed = rows.single { it.first.getString("eventType") == "conversation.submission.parsed" }.second
            assertEquals(1, parsed.getInt("attachmentCount"))
            val identity = parsed.getJSONArray("attachments").getJSONObject(0)
            assertEquals(java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) },
                identity.getString("sha256"))
            assertEquals(bytes.size, identity.getInt("bytes"))
            assertEquals("image/png", identity.getString("mimeType"))
            assertFalse("attachment bytes stay out of diagnostics", identity.has("complete"))
            val rejected = rows.single { it.first.getString("eventType") == "conversation.submission.finished" }.second
            assertEquals("attachment_save", rejected.getString("reason"))
            assertTrue(rejected.getJSONArray("exception").length() > 0)
            assertEquals(0, JSONArray(f.conversation.historyJson()).length())
        }
    }

    @Test fun unreadableHistoryAndVoiceReceiptFailuresStillCloseTheirSubmissionAttempt() {
        val root = temporary.newFolder()
        val store = testLibrary(root)
        store.transaction { setMeta("history.header", "[{") }
        fixture(root, store).use { f ->
            assertFalse(f.conversation.submitVoice("unreadable-history", "keep input", "[]"))
            val terminal = f.rows().single { it.first.getString("eventType") == "conversation.submission.finished" }.second
            assertEquals("history_read", terminal.getString("reason"))
            assertEquals(0, f.calls.get())
        }
        fixture().use { f ->
            val id = "broken-receipt"
            val receipt = HistoryRepository.VoiceSubmission(id, "0".repeat(64))
            f.store.transaction { setMeta(receipt.receiptKey, "malformed receipt") }
            assertFalse(f.conversation.submitVoice(id, "keep this input too", "[]"))
            val terminal = f.rows().single { it.first.getString("eventType") == "conversation.submission.finished" }.second
            assertEquals("voice_receipt_read", terminal.getString("reason"))
            assertTrue(terminal.getJSONArray("exception").length() > 0)
            assertEquals(0, f.calls.get())
        }
    }

    @Test fun duplicateConflictAndClearedReceiptsDoNotReopenTheAcceptedInputLifecycle() {
        fixture().use { f ->
            val id = "same-recording"
            assertTrue(f.conversation.submitVoice(id, "original recording", "[]"))
            assertNotNull(f.replies.poll(5, TimeUnit.SECONDS))
            assertTrue(f.conversation.submitVoice(id, "original recording", "[]"))
            assertFalse(f.conversation.submitVoice(id, "changed recording", "[]"))
            assertTrue(f.conversation.clear())
            assertFalse(f.conversation.submitVoice(id, "original recording", "[]"))
            assertEquals(1, f.calls.get())
            assertEquals(1, f.log.traceIds().size)
            val rows = f.rows()
            val types = rows.map { it.first.getString("eventType") }
            assertEquals(1, types.count { it == "trace.started" })
            assertEquals(1, types.count { it == "conversation.input.submitted" })
            assertEquals(1, types.count { it == "conversation.input.persisted" })
            val starts = rows.filter { it.first.getString("eventType") == "conversation.submission.started" }
            val ends = rows.filter { it.first.getString("eventType") == "conversation.submission.finished" }
            assertEquals(4, starts.size)
            assertEquals(starts.map { it.first.getString("spanId") }.toSet(), ends.map { it.first.getString("spanId") }.toSet())
            assertEquals(setOf("input_accepted", "already_saved", "voice_conflict", "voice_cleared"), ends.map { it.second.getString("reason") }.toSet())
        }
    }

    @Test fun failedPersistenceThenSameVoiceRetryHasSeparateInputAttemptsAndKeepsOriginalSubmissionText() {
        fixture().use { f ->
            f.history.diagnosticConversationId()
            val id = "retry-after-save-failure"
            blockPersonalWrites(f.root, "content_parts").use {
                assertFalse(f.conversation.submitVoice(id, " original raw input ", "[]"))
            }
            assertEquals(0, f.calls.get())
            assertTrue(f.conversation.submitVoice(id, " original raw input ", "[]"))
            assertNotNull(f.replies.poll(5, TimeUnit.SECONDS))
            val rows = f.rows()
            val starts = rows.filter { it.first.getString("eventType") == "conversation.input.submitted" }
            val refused = rows.single { it.first.getString("eventType") == "conversation.input.rejected" }
            val stored = rows.single { it.first.getString("eventType") == "conversation.input.persisted" }
            assertEquals(2, starts.size)
            assertNotEquals(starts[0].first.getString("spanId"), starts[1].first.getString("spanId"))
            assertEquals(starts[0].first.getString("spanId"), refused.first.getString("spanId"))
            assertEquals(starts[1].first.getString("spanId"), stored.first.getString("spanId"))
            assertEquals(com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest("original raw input"),
                stored.second.getString("contentDigest"))
            assertEquals("original raw input".length, stored.second.getInt("length"))
            assertFalse(stored.second.has("text"))
            assertTrue(rows.filter { it.first.getString("eventType") == "conversation.submission.started" }
                .all { it.second.getInt("length") == " original raw input ".length })
            assertEquals(1, f.calls.get())
        }
    }

    @Test fun voiceSubmissionUsesHostCaptureLinkWithoutCorrelationScan() {
        fixture().use { f ->
            f.log.ioStats.reset()
            val id = "voice-link-1"
            assertTrue(f.conversation.submitVoice(id, "语音原话", "[]", null, "capture-fixture-trace"))
            val messageId = HistoryRepository.VoiceSubmission(id, "0".repeat(64)).messageId
            assertEquals(0, f.log.ioStats.findTracesCalls)
            assertEquals(0, f.log.ioStats.traceRootListings)
            assertEquals(setOf(messageId), f.log.ioStats.listedTraceIds)
            assertEquals(0, f.log.ioStats.filesInspected)
            val events = f.log.readTrace(f.log.traceIds().first())
            val start = (0 until events.length()).map(events::getJSONObject)
                .single { it.getString("eventType") == "trace.started" }
            val links = start.getJSONArray("links")
            val voice = (0 until links.length()).map(links::getJSONObject)
                .single { it.getString("relation") == "voice_input" }
            assertEquals("capture-fixture-trace", voice.getString("traceId"))
            assertEquals(id, voice.getString("submissionId"))
            val accepted = f.events.filterIsInstance<NativeEvent.UserMessageAccepted>()
            assertEquals(1, accepted.size)
            assertEquals(id, accepted.single().submissionId)
            assertEquals(HistoryRepository.VoiceSubmission(id, "0".repeat(64)).messageId, accepted.single().messageId)

            f.log.ioStats.reset()
            assertTrue(f.conversation.submit("普通文字消息"))
            assertEquals(0, f.log.ioStats.findTracesCalls)
            assertEquals(0, f.log.ioStats.traceRootListings)
            assertEquals(1, f.log.ioStats.listedTraceIds.size)
            assertTrue(f.log.ioStats.listedTraceIds.single() != messageId)
            assertEquals(0, f.log.ioStats.filesInspected)
        }
    }

    private class Fixture(val root: File, val store: PersonalStore, val log: DiagnosticLog, val history: HistoryRepository,
                          val conversation: Conversation, val calls: AtomicInteger, val replies: LinkedBlockingQueue<String>,
                          val events: MutableList<NativeEvent>) : AutoCloseable {
        fun rows(): List<Pair<JSONObject, JSONObject>> = log.traceIds().flatMap { trace ->
            val events = log.readTrace(trace)
            (0 until events.length()).map { index -> val event = events.getJSONObject(index)
                event to JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8)) }
        }
        override fun close() = log.close()
    }

    private fun fixture(root: File = temporary.newFolder(), store: PersonalStore = testLibrary(root)): Fixture {
        val log = DiagnosticLog(File(root, "diagnostics"), build = "submission-fixture")
        val history = HistoryRepository(store, File(root, "conversation.context")) { log }
        val settings = TestSettingsGateway(AppSettings(autoSpeak = false).let { value ->
            value.copy(roleModels = value.roleModels.copy(assistant = value.roleModels.assistant.copy(plugin = "deepseek",
                apis = value.roleModels.assistant.apis + ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi(
                    "https://fixture.invalid/v1", "fixture-model", "fixture-key"))))) })
        val events = mutableListOf<NativeEvent>()
        val emitter = TestEventSink(events)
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
        val calls = AtomicInteger()
        val replies = LinkedBlockingQueue<String>()
        val engine = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                calls.incrementAndGet(); callbacks.onCompleted("fixture reply"); replies.put(request.turnId)
            }
        }
        val controller = ChatController(settings, engine, speech = speech, say = {}, emitter = emitter, scope = scope)
        val conversation = Conversation(settings, history, CardRepository(store, File(root, "card-cache")), com.mindtravel.reduction.plugin.skill.PromptPack, controller, emitter, { "2026-11-28" })
        return Fixture(root, store, log, history, conversation, calls, replies, events)
    }
}
