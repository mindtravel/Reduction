package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.PreparedChat

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.ReplyObserver
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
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
    private val fence = 96.toChar().toString().repeat(3)
    private val body = "正文专属内容。\n公式 " + 36.toChar() + "x^2 + y^2" + 36.toChar() +
        "\n" + fence + "kotlin\nprintln(\"CODE_ONLY\")\n" + fence +
        "\n[LINK_ONLY](https://example.test/body-only)"

    private inner class Harness(
        autoSpeak: Boolean = true,
        orchestrator: Boolean = false,
        private val transport: ((ChatRequest, (ChatStreamEvent) -> Unit) -> Unit)? = null,
        private val model: (ChatCallbacks, Harness) -> Unit
    ) : AutoCloseable {
        val synthesized = CopyOnWriteArrayList<String>()
        val records = CopyOnWriteArrayList<Pair<String, String>>()
        val events = CopyOnWriteArrayList<NativeEvent>()
        val completed = CopyOnWriteArrayList<String>()
        val speechValues = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<Boolean>()
        val requests = CopyOnWriteArrayList<ChatRequest>()
        val synthesisEntered = CountDownLatch(1)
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
                synthesisEntered.countDown()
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
                if (transport != null) {
                    ChatSession(object : ChatGateway {
                        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = transport.invoke(request, onEvent)
                    }, networkAttempts = 1, pause = {}).run(request, tools, callbacks)
                } else {
                    callbacks.beforeModelRequest()
                    callbacks.onInitialInputAccepted()
                    model(callbacks, this@Harness)
                }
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
                onCompleted = { completed.add(it); true }, onSpeech = { _, text -> speechValues.add(text) }))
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

    private fun stream(callbacks: ChatCallbacks, raw: String) {
        raw.forEach { callbacks.onToken(it.toString()) }
        callbacks.onCompleted(raw)
    }

    @Test fun onlyTheSpeechFieldReachesRealTtsAndBodyFormulaCodeLinksStayVisible() {
        Harness { callbacks, _ -> stream(callbacks, "【口播】" + spoken + "\n【正文】" + body) }.use { h ->
            h.run()
            assertEquals(spoken, h.tts())
            assertEquals(listOf(body), h.completed.toList())
            assertEquals(body, h.visibleTokens())
            assertEquals(listOf(spoken + "\n"), h.speechValues.toList())
            for (secret in listOf("正文专属", "x^2", "CODE_ONLY", "LINK_ONLY", "example.test", "【口播】", "【正文】"))
                assertFalse("body/format leaked into TTS: " + secret, h.tts().contains(secret))
        }
    }

    @Test fun streamingLegacyReplyIsVisibleButNeverAutomaticallySpoken() {
        Harness { callbacks, _ -> stream(callbacks, "旧式回复必须显示。正文不等于口播。") }.use { h ->
            h.run()
            assertEquals(listOf("旧式回复必须显示。正文不等于口播。"), h.completed.toList())
            assertEquals(listOf(""), h.speechValues.toList())
            assertTrue("strict contract: unmarked newly generated text must never reach TTS; got " + h.synthesized,
                h.synthesized.isEmpty())
        }
    }

    @Test fun actualChatSessionWithAFakeTransportKeepsTheSameSpeechBoundary() {
        val raw = "【口播】" + spoken + "【正文】" + body
        Harness(transport = { _, emit ->
            raw.forEach { emit(ChatStreamEvent.Content(it.toString())) }
            emit(ChatStreamEvent.Finished("stop"))
            emit(ChatStreamEvent.Done)
        }) { _, _ -> error("The real ChatSession must own callbacks in this test") }.use { h ->
            h.run()
            assertEquals(spoken, h.tts())
            assertEquals(listOf(body), h.completed.toList())
            assertEquals(listOf(spoken), h.speechValues.toList())
        }
    }

    @Test fun actualChatSessionWithUnmarkedOutputCannotBypassStrictSpeech() {
        val raw = "实际模型会话收到的无标记正文。"
        Harness(transport = { _, emit ->
            raw.forEach { emit(ChatStreamEvent.Content(it.toString())) }
            emit(ChatStreamEvent.Finished("stop"))
            emit(ChatStreamEvent.Done)
        }) { _, _ -> error("The real ChatSession must own callbacks in this test") }.use { h ->
            h.run()
            assertEquals(listOf(raw), h.completed.toList())
            assertTrue("unmarked content reached TTS through the real ChatSession: " + h.synthesized, h.synthesized.isEmpty())
        }
    }

    @Test fun streamingMissingSpeechMarkerProducesAnObservableContractFailure() {
            Harness { callbacks, _ ->
                val legacy = "【正文】仅有正文，仍需保留。"
                legacy.forEach { callbacks.onToken(it.toString()) }
                callbacks.onCompleted(legacy)
            }.use { h ->
                h.run()
                assertEquals("strict speech failure must be recorded once for a streamed reply",
                    1, h.records.count { it == ("chat.speech.contract_failed" to "missing_speech_marker") })
            }
    }

    @Test fun nonStreamingCompletionSplitsSpeechAndPreservesTheFullBody() {
        Harness { callbacks, _ -> callbacks.onCompleted("【口播】" + spoken + "【正文】" + body) }.use { h ->
            h.run()
            assertEquals(spoken, h.tts())
            assertEquals(listOf(spoken), h.speechValues.toList())
            assertEquals(listOf(body), h.completed.toList())
        }
    }

    @Test fun nonStreamingLegacyCompletionStaysSilentAndRetainsItsContent() {
        Harness { callbacks, _ -> callbacks.onCompleted("旧正文手动朗读由历史入口决定。") }.use { h ->
            h.run()
            assertTrue(h.synthesized.isEmpty())
            assertEquals(listOf("旧正文手动朗读由历史入口决定。"), h.completed.toList())
            assertEquals(listOf(""), h.speechValues.toList())
        }
    }

    @Test fun nonStreamingLegacyCompletionAlsoRecordsTheContractFailure() {
        Harness { callbacks, _ -> callbacks.onCompleted("没有口播标记的完整回复。") }.use { h ->
            h.run()
            assertEquals(1, h.records.count { it == ("chat.speech.contract_failed" to "missing_speech_marker") })
        }
    }

    @Test fun aMissingBodyKeepsTheSpeechAsTheVisibleResponseWithoutDoubleSpeaking() {
        Harness { callbacks, _ -> stream(callbacks, "【口播】" + spoken) }.use { h ->
            h.run()
            assertEquals(listOf(spoken), h.completed.toList())
            assertEquals(spoken, h.tts())
            assertEquals(listOf(spoken), h.speechValues.toList())
        }
    }

    @Test fun autoSpeakOffRetainsBothFieldsWithoutStartingSynthesis() {
        Harness(autoSpeak = false) { callbacks, _ -> stream(callbacks, "【口播】" + spoken + "【正文】" + body) }.use { h ->
            h.run()
            assertTrue(h.synthesized.isEmpty())
            assertEquals(listOf(spoken), h.speechValues.toList())
            assertEquals(listOf(body), h.completed.toList())
        }
    }

    @Test fun emptyOrWhitespaceSpeechSettlesWithoutReadingTheBody() {
        for (emptySpeech in listOf("", " \t\n")) {
            Harness { callbacks, _ -> stream(callbacks, "【口播】" + emptySpeech + "【正文】" + body) }.use { h ->
                h.run()
                assertTrue("empty speech must not fall back to the body", h.synthesized.isEmpty())
                assertEquals(listOf(emptySpeech), h.speechValues.toList())
                assertEquals(listOf(body), h.completed.toList())
            }
        }
    }

    @Test fun orchestratorConsultationKeepsItsExistingUnsplitReplyRoute() {
        val orchestratorReply = "主管原样回答：【口播】是被引用的字样，【正文】也应保留。"
        Harness(orchestrator = true) { callbacks, _ -> stream(callbacks, orchestratorReply) }.use { h ->
            h.run()
            assertEquals(listOf(orchestratorReply), h.completed.toList())
            assertEquals(orchestratorReply, h.visibleTokens())
            assertEquals(orchestratorReply, h.tts())
            assertFalse(h.records.any { it.first == "chat.speech.contract_failed" })
        }
    }

    /** LC10: a turn that is not answered at once says so, once; the words are heard, never saved. */
    @Test fun lc10ATurnThatCallsToolsSaysItIsLookingOnceAndOnlyAloud() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted("fixture_tool", "正在核对资料", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            callbacks.onToolStarted("fixture_tool", "再核对一次", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            stream(callbacks, "【口播】" + spoken + "【正文】" + body)
        }.use { h ->
            h.run()
            assertEquals("said once before the first tool, then the answer", ChatController.WAITING + spoken, h.tts())
            assertEquals("the tool's own summary is shown, not spoken", 0, Regex("核对").findAll(h.tts()).count())
            assertEquals(listOf(body), h.completed.toList())
            assertEquals("it is not the reply's speech", listOf(spoken), h.speechValues.toList())
            assertFalse(h.visibleTokens().contains(ChatController.WAITING.trimEnd('。')))
        }
    }

    /** LC04/LC09: handing work over is spoken of once the workspace has taken it, by its name. */
    @Test fun lc04AHandOverIsSpokenOfByTheWorkspaceNameOnceItIsTaken() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted("send_request", "交给工作区", "{}")
            callbacks.onToolFinished("send_request", 1L, true, "receipt", "实验室")
            stream(callbacks, "【口播】" + spoken + "【正文】" + body)
        }.use { h ->
            h.run()
            assertEquals(ChatController.handedOver("实验室") + spoken, h.tts())
            assertFalse("a hand-over is not a look-up", h.tts().contains(ChatController.WAITING.trimEnd('。')))
            assertEquals(listOf(body), h.completed.toList())
        }
    }

    /** LC13: a refused hand-over is not announced as handed over. */
    @Test fun lc13ARefusedHandOverIsNotSpokenOfAsDone() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted("send_request", "交给工作区", "{}")
            callbacks.onToolFinished("send_request", 1L, false, "brief 太短", null)
            stream(callbacks, "【口播】" + spoken + "【正文】" + body)
        }.use { h ->
            h.run()
            assertEquals(spoken, h.tts())
        }
    }

    /** LC07: reading first, then handing over, says each once in that order. */
    @Test fun lc07ReadingThenHandingOverSaysBothOnceInOrder() {
        Harness { callbacks, _ ->
            callbacks.onToolStarted("read_card", "读卡", "{}")
            callbacks.onToolFinished("read_card", 1L, true, "card", null)
            callbacks.onToolStarted("read_card", "读卡", "{}")
            callbacks.onToolFinished("read_card", 1L, true, "card", null)
            callbacks.onToolStarted("send_request", "交给工作区", "{}")
            callbacks.onToolFinished("send_request", 1L, true, "receipt", "personal")
            stream(callbacks, "【口播】" + spoken + "【正文】" + body)
        }.use { h ->
            h.run()
            assertEquals(ChatController.WAITING + ChatController.handedOver("personal") + spoken, h.tts())
        }
    }

    /** A preamble the model writes between two tools still never reaches speech once the host has spoken. */
    @Test fun lc10APreambleBetweenToolsIsNotSpokenAfterTheHostSaidItIsLooking() {
        Harness { callbacks, h ->
            callbacks.onToolStarted("fixture_tool", "正在核对资料", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            callbacks.onToken("【口播】第二段工具前言绝不能念出来。")
            h.synthesisEntered.await(300, TimeUnit.MILLISECONDS)
            callbacks.onToolStarted("fixture_tool", "再核对一次", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            stream(callbacks, "【口播】" + spoken + "【正文】" + body)
        }.use { h ->
            h.run()
            assertFalse("a preamble between tools reached TTS: " + h.synthesized, h.tts().contains("工具前言"))
            assertTrue(h.tts(), h.tts().startsWith(ChatController.WAITING))
            assertTrue(h.tts(), h.tts().endsWith(spoken))
            assertEquals(listOf(body), h.completed.toList())
        }
    }

    /** LC01: an immediate answer is not preceded by anything. */
    @Test fun lc01AnImmediateAnswerSaysNothingFirst() {
        Harness { callbacks, _ -> stream(callbacks, "【口播】" + spoken + "【正文】" + body) }.use { h ->
            h.run()
            assertEquals(spoken, h.tts())
        }
    }

    @Test fun partialFormatPrefixBeforeAToolCannotContaminateTheFinalReply() {
        Harness { callbacks, _ ->
            callbacks.onToken("【口")
            callbacks.onToolStarted("fixture_tool", "正在核对资料", "{}")
            callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
            stream(callbacks, "【口播】" + spoken + "【正文】" + body)
        }.use { h ->
            h.run()
            assertEquals(ChatController.WAITING + spoken, h.tts())
            assertEquals(listOf(body), h.completed.toList())
            assertEquals(listOf(spoken), h.speechValues.toList())
        }
    }

    @Test fun toolPreambleCannotReachTtsBeforeItIsDiscarded() {
        assertPreambleSuppressed("工具前言绝不能泄漏到口播。这只是模型准备调用工具的草稿。")
    }

    @Test fun aSpeechMarkerDoesNotAuthorizeReadingAToolRoundPreamble() {
        assertPreambleSuppressed("【口播】工具前言绝不能泄漏到口播。这只是模型准备调用工具的草稿。")
    }

    private fun assertPreambleSuppressed(preamble: String) {
            Harness { callbacks, h ->
                // Leave enough time for an eagerly forwarded preamble to hit the real TTS boundary.
                // A correct buffered/silent route need not synthesize before the tool is known.
                callbacks.onToken(preamble)
                h.synthesisEntered.await(500, TimeUnit.MILLISECONDS)
                callbacks.onToolStarted("fixture_tool", "正在核对资料", "{}")
                callbacks.onToolFinished("fixture_tool", 1L, true, "fixture result")
                stream(callbacks, "【口播】" + spoken + "【正文】" + body)
            }.use { h ->
                h.run()
                assertFalse("discarded tool preamble reached TTS: " + h.synthesized, h.tts().contains("工具前言"))
                assertEquals(ChatController.WAITING + spoken, h.tts())
                assertEquals(listOf(body), h.completed.toList())
                assertEquals(listOf(spoken), h.speechValues.toList())
                assertEquals(1, h.events.filterIsInstance<NativeEvent.ToolStarted>().size)
                assertEquals(1, h.events.filterIsInstance<NativeEvent.ToolFinished>().size)
            }
    }
}
