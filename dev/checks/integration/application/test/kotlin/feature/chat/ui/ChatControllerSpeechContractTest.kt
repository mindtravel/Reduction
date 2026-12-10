package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.PreparedChat
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.ReplyObserver
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import kotlinx.coroutines.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** Real controller -> SpeechController -> ReplyStreamer -> TTS, with a deterministic model and audio device. */
class ChatControllerSpeechContractTest {
    @get:Rule val temporary = TemporaryFolder()
    private val spoken = "只朗读这句话。"
    private val body = "正文专属内容。\n公式 " + 36.toChar() + "x^2 + y^2" + 36.toChar() +
        "\n" + 96.toChar().toString().repeat(3) + "kotlin\nprintln(\"CODE_ONLY\")\n" +
        96.toChar().toString().repeat(3) + "\n[LINK_ONLY](https://example.test/body-only)"

    private inner class Harness(
        autoSpeak: Boolean = true,
        orchestrator: Boolean = false,
        private val model: (ChatCallbacks, Harness) -> Unit
    ) : AutoCloseable {
        val synthesized = CopyOnWriteArrayList<String>()
        val records = CopyOnWriteArrayList<Pair<String, String>>()
        val events = CopyOnWriteArrayList<NativeEvent>()
        val completed = CopyOnWriteArrayList<String>()
        val speechValues = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<Boolean>()
        val requests = CopyOnWriteArrayList<ChatRequest>()
        private val modelFinished = CountDownLatch(1)
        private val settled = CountDownLatch(1)
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val settingsValue = AppSettings(apiKey = "speech-fixture-key", autoSpeak = autoSpeak, voice = "stella").let {
            it.copy(roleModels = it.roleModels.copy(
                assistant = it.roleModels.assistant.copy(plugin = "deepseek", apis = it.roleModels.assistant.apis +
                    ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi("https://fixture.invalid/v1", "fixture-model", "fixture-key"))),
                orchestrator = it.roleModels.orchestrator.copy(plugin = "deepseek", apis = it.roleModels.orchestrator.apis +
                    ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi("https://fixture.invalid/v1", "fixture-model", "fixture-key")))))
        }
        private val settings = object : SettingsGateway { override fun load() = settingsValue }
        private val emitter = object : EventSink { override fun emit(event: NativeEvent) { events.add(event) } }
        private val audio = object : AudioGateway {
            override fun transcribe(apiKey: String, wav: ByteArray): String = error("No recording belongs to this test")
            override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
                synthesized.add(text)
                return ByteArray(2400) { (it % 17).toByte() }
            }
        }
        private val output = object : SpeechOutput {
            private val sequence = AtomicLong()
            private val completions = java.util.concurrent.ConcurrentHashMap<Long, () -> Unit>()
            override fun start(onStart: () -> Unit, onDone: () -> Unit): Long {
                val token = sequence.incrementAndGet()
                completions[token] = onDone
                onStart()
                return token
            }
            override suspend fun send(pcm: ByteArray, token: Long) = token == sequence.get()
            override fun finish(token: Long) { if (token == sequence.get()) completions.remove(token)?.invoke() }
            override fun stop() { sequence.incrementAndGet(); completions.clear() }
        }
        private val cache = TtsCache(File(temporary.newFolder(), "tts"))
        private val speech = SpeechController(settings,
            ReplyStreamer(TtsSynthesizer(audio, cache), output, scope, diagnosticLog = { null }), cache, emitter)
        private val engine = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                requests.add(request)
                callbacks.beforeModelRequest()
                callbacks.onInitialInputAccepted()
                model(callbacks, this@Harness)
            }
        }
        val controller = ChatController(settings, engine,
            consultation = if (orchestrator) { _, _, _ -> JSONObject().put("scope", "fixture-orchestrator-scope").put("context", "test") } else null,
            speech = speech, say = {}, emitter = emitter, scope = scope).also {
            it.observer = object : ReplyObserver {
                override fun onReplyStarted(id: String) = Unit
                override fun onReplyEnded(id: String, ok: Boolean) { ended.add(ok); settled.countDown() }
            }
        }
        private val input = if (orchestrator) "@demo 请核对资料" else "请回答"

        fun run(): Harness {
            assertTrue(controller.send("speech-turn", settingsValue, input, DispatchOrigin("speech-origin", 1L),
                consultPrompt = { "fixture consultation prompt" },
                prepare = { _, _ -> PreparedChat(listOf(ChatMessage(Role.USER, input))) },
                onAccepted = {}, onStarted = {}, onFinished = { modelFinished.countDown() },
                record = { type, detail -> records.add(type to detail) },
                onCompleted = { completed.add(it); true }, onSpeech = { _, _, spoken -> speechValues.add(spoken) }))
            assertTrue("model callback worker did not finish", modelFinished.await(5, TimeUnit.SECONDS))
            assertTrue("reply did not settle after the actual player completion", settled.await(5, TimeUnit.SECONDS))
            runBlocking { withTimeout(5000) { scope.coroutineContext[Job]!!.children.toList().forEach { it.join() } } }
            assertEquals("reply settles exactly once", listOf(true), ended.toList())
            assertFalse("empty or skipped speech must not strand the controller", controller.isBusy())
            assertTrue("unexpected controller error: " + events.filterIsInstance<NativeEvent.ChatError>().map { it.message },
                events.none { it is NativeEvent.ChatError })
            return this
        }

        fun tts() = synthesized.joinToString("")
        fun visibleTokens() = events.filterIsInstance<NativeEvent.ChatToken>().joinToString("") { it.token }
        override fun close() { controller.cancel(); speech.dispose(); scope.cancel() }
    }

    private fun structuredReply(speech: String, full: String, spoken: String = speech) =
        JSONObject().put("summary", speech).put("spoken", spoken).put("full_reply", full).toString()

    private fun stream(callbacks: ChatCallbacks, raw: String) {
        raw.forEach { callbacks.onToken(it.toString()) }
        callbacks.onCompleted(raw)
    }

    @Test fun structuredReplyUsesOnlyTheTerminalFieldsAndHidesModelProse() {
        Harness { callbacks, _ ->
            callbacks.onToken("这段工具前言不应显示，也不应朗读。")
            callbacks.onCompleted(structuredReply(spoken, body))
        }.use { h ->
            h.run()
            assertEquals(spoken, h.tts())
            assertEquals(listOf(body), h.completed.toList())
            assertEquals(listOf(spoken), h.speechValues.toList())
            assertEquals("", h.visibleTokens())
        }
    }

    @Test fun theWrittenSummaryAndTheSpokenWordsTravelSeparately() {
        val summary = "摘要只给眼睛看。"
        val heard = "口播只给耳朵听。"
        Harness { callbacks, _ ->
            callbacks.onCompleted(structuredReply(summary, body, heard))
        }.use { h ->
            h.run()
            assertEquals(heard, h.tts())
            assertEquals(listOf(body), h.completed.toList())
            assertEquals(listOf(heard), h.speechValues.toList())
            val event = h.events.filterIsInstance<NativeEvent.ChatSpeech>().single()
            assertEquals(summary, event.summary)
            assertEquals(heard, event.spoken)
        }
    }

    @Test fun autoSpeakOffRetainsBothFieldsWithoutStartingSynthesis() {
        Harness(autoSpeak = false) { callbacks, _ -> callbacks.onCompleted(structuredReply(spoken, body)) }.use { h ->
            h.run()
            assertTrue(h.synthesized.isEmpty())
            assertEquals(listOf(spoken), h.speechValues.toList())
            assertEquals(listOf(body), h.completed.toList())
        }
    }

    @Test fun orchestratorConsultationKeepsItsPlainTextReplyRoute() {
        val orchestratorReply = "主管原样回答：这是完整正文。"
        Harness(orchestrator = true) { callbacks, _ -> stream(callbacks, orchestratorReply) }.use { h ->
            h.run()
            assertEquals(listOf(orchestratorReply), h.completed.toList())
            assertEquals(orchestratorReply, h.visibleTokens())
            assertEquals(orchestratorReply, h.tts())
        }
    }

    /** (a) A turn that calls tools says it is looking once, aloud only, even across three tools. */
    @Test fun aReadingToolSaysItIsLookingOnceAndOnlyAloud() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted("fixture_tool", "第一次核对", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            callbacks.onToolStarted("fixture_tool", "第二次核对", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            callbacks.onToolStarted("fixture_tool", "第三次核对", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            callbacks.onCompleted(structuredReply(spoken, body))
        }.use { h ->
            h.run()
            assertEquals(ChatController.WAITING + spoken, h.tts())
            assertEquals(1, Regex(Regex.escape(ChatController.WAITING)).findAll(h.tts()).count())
            assertEquals(listOf(body), h.completed.toList())
            assertFalse(h.completed.joinToString().contains(ChatController.WAITING))
            assertFalse(h.visibleTokens().contains(ChatController.WAITING.trimEnd('。')))
            assertEquals(listOf(spoken), h.speechValues.toList())
        }
    }

    /** (a) With replies not read aloud, a reading tool says nothing. */
    @Test fun aReadingToolSaysNothingWhenRepliesAreNotReadAloud() {
        Harness(autoSpeak = false) { callbacks, _ ->
            callbacks.onToolStarted("fixture_tool", "正在核对资料", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            callbacks.onCompleted(structuredReply(spoken, body))
        }.use { h ->
            h.run()
            assertTrue(h.synthesized.isEmpty())
            assertEquals(listOf(body), h.completed.toList())
            assertEquals(listOf(spoken), h.speechValues.toList())
        }
    }

    /** (b) A hand-over says the workspace name and never also says it is looking. */
    @Test fun aHandOverSaysTheWorkspaceNameAndNotThatItIsLooking() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted("send_request", "交给工作区", "{}")
            callbacks.onToolFinished("send_request", 1L, true, "receipt", "实验室")
            callbacks.onCompleted(structuredReply(spoken, body))
        }.use { h ->
            h.run()
            assertEquals(ChatController.handedOver("实验室") + spoken, h.tts())
            assertFalse(h.tts().contains(ChatController.WAITING.trimEnd('。')))
            assertEquals(listOf(body), h.completed.toList())
            assertFalse(h.completed.joinToString().contains(ChatController.handedOver("实验室")))
            assertFalse(h.visibleTokens().contains("已交给"))
        }
    }

    /** (c) Neither host sentence is saved into the conversation history, and they keep their order. */
    @Test fun hostSpokenSentencesAreNotSavedIntoTheConversationHistory() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted("read_card", "读卡", "{}")
            callbacks.onToolFinished("read_card", 1L, true, "card", null)
            callbacks.onToolStarted("send_request", "交给工作区", "{}")
            callbacks.onToolFinished("send_request", 1L, true, "receipt", "personal")
            callbacks.onCompleted(structuredReply(spoken, body))
        }.use { h ->
            h.run()
            assertEquals(ChatController.WAITING + ChatController.handedOver("personal") + spoken, h.tts())
            assertEquals(listOf(body), h.completed.toList())
            assertFalse(h.completed.joinToString().contains(ChatController.WAITING))
            assertFalse(h.completed.joinToString().contains(ChatController.handedOver("personal")))
            assertFalse(h.visibleTokens().contains(ChatController.WAITING.trimEnd('。')))
            assertFalse(h.visibleTokens().contains("已交给"))
        }
    }

    /** (d) Prose before and between tools is neither shown nor spoken; the speech is exactly the summary. */
    @Test fun proseBeforeAndBetweenToolsIsNeitherShownNorSpoken() {
        Harness { callbacks, _ ->
            callbacks.onToken("工具前的草稿绝不能显示。")
            callbacks.onToolStarted("fixture_tool", "正在核对资料", "{}")
            callbacks.onToken("工具之间的草稿也绝不能显示。")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            callbacks.onToken("最后的草稿同样不能显示。")
            callbacks.onCompleted(structuredReply(spoken, body))
        }.use { h ->
            h.run()
            assertEquals("", h.visibleTokens())
            assertEquals(ChatController.WAITING + spoken, h.tts())
            assertFalse(h.tts().contains("草稿"))
            assertEquals(listOf(body), h.completed.toList())
            assertEquals(listOf(spoken), h.speechValues.toList())
        }
    }

    /** (e) submit_reply itself is the answer, never a look-up trigger. */
    @Test fun submitReplyNeverSaysItIsLooking() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted(SubmitReplyTool.NAME, "提交答复", "{}")
            callbacks.onToolFinished(SubmitReplyTool.NAME, 1L, true, "答复已提交", null)
            callbacks.onCompleted(structuredReply(spoken, body))
        }.use { h ->
            h.run()
            assertEquals(spoken, h.tts())
            assertFalse(h.tts().contains(ChatController.WAITING.trimEnd('。')))
            assertEquals(listOf(body), h.completed.toList())
        }
    }
}
