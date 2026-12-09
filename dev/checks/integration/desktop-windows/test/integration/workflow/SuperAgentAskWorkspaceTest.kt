package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopSuperAgent
import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopTaskHarness
import com.mindtravel.reduction.app.desktopsuperagent.host.desktopSuperAgentHarness
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentConversationDelivery
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceQuestions

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog

import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.path
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.DriverManager
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * docs/plugin/harness/assistant-live-conversation.md: the assistant asks a running workspace a
 * question (AW01-AW06, LC11-LC12) and a workspace result waits for the assistant's turn (rule 3).
 * Real DesktopSuperAgent runtime, real SQLite store and real Conversation; only the model and the
 * audio device are scripted.
 */
class SuperAgentAskWorkspaceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val policyField = WorkflowPolicy::class.java.getDeclaredField("installed").apply { isAccessible = true }
    private var originalPolicy: Any? = null

    @Before fun installIsolatedPolicy() {
        originalPolicy = policyField.get(null)
        WorkflowPolicy.useConfig(temporary.newFolder("policy"))
    }

    @After fun restorePolicy() { policyField.set(null, originalPolicy) }

    /** AW03/LC11: the question waits for the tool call in hand and reaches the asking assistant. */
    @Test fun aw03AQuestionWaitsForTheToolCallInHandAndTheAnswerReachesTheAssistant() {
        Fixture(temporary.newFolder(), answersQuestions = true).use { h ->
            assertTrue(h.conversation.submit(Fixture.SEED))
            h.await(60) { File(h.workspace, "gate-started").isFile }
            val before = h.demoState()

            assertTrue(h.conversation.submit(Fixture.ASK))
            h.awaitQuestionEnqueued(20)
            // The shell held the orchestrator's tool call; the question is already queued behind it.
            h.releaseGate()

            val answer = h.awaitFrontToolResult("front-ask", 30)
            val result = JSONObject(answer)
            assertTrue("answered=" + answer, result.getBoolean("answered"))
            assertEquals(Fixture.ANSWER_TEXT, result.getString("answer"))

            val after = h.demoState()
            assertEquals("LC11: asking creates no trigger", before.triggers, after.triggers)
            assertEquals("LC11: asking changes no ticket", before.tickets, after.tickets)

            assertTrue("the orchestrator may answer the assistant", "answer_assistant" in h.mainToolNames)
        }
    }

    /** LC12: a workspace that never answers gives the assistant answered=false and changes nothing. */
    @Test fun lc12AWorkspaceThatDoesNotAnswerReturnsAnsweredFalseAndChangesNothing() {
        Fixture(temporary.newFolder(), answersQuestions = false, questionLimitMillis = 400).use { h ->
            assertTrue(h.conversation.submit(Fixture.SEED))
            h.await(60) { File(h.workspace, "gate-started").isFile }
            val before = h.demoState()

            assertTrue(h.conversation.submit(Fixture.ASK))
            h.awaitQuestionEnqueued(20)

            val answer = h.awaitFrontToolResult("front-ask", 15)
            val result = JSONObject(answer)
            assertFalse("answered=" + answer, result.getBoolean("answered"))
            assertTrue("the assistant is told the workspace is busy", result.getString("answer").contains("busy"))

            val after = h.demoState()
            assertEquals("LC12: a question that timed out creates no trigger", before.triggers, after.triggers)
            assertEquals("LC12: a question that timed out changes no ticket", before.tickets, after.tickets)
            h.releaseGate()
        }
    }

    /** Rule 3, reverse: a workspace result waits until the assistant's reply has ended. */
    @Test fun aWorkspaceResultWaitsForTheAssistantReplyToEnd() {
        Fixture(temporary.newFolder()).use { h ->
            val before = h.savedConversation().size
            assertTrue(h.conversation.submit(Fixture.HOLD))
            h.await(10) { h.holdEntered.await(0, TimeUnit.MILLISECONDS) }
            val origin = h.store.messages().single { it.role == "user" && it.content == Fixture.HOLD }
            val event = JSONObject().put("id", "late-workspace-result")
                .put("originMessageId", origin.id.value).put("originAt", origin.at)
                .put("summary", Fixture.RESULT).put("kind", "delivery")

            assertFalse("a workspace result must not enter an active assistant turn",
                h.conversation.deliverWorkspaceReply(event))
            assertFalse("nothing is saved while the turn runs",
                h.savedConversation().drop(before).any { it.content.contains(Fixture.RESULT) })

            h.frontRelease.countDown()
            h.await(15) { !h.conversation.isBusy() &&
                h.savedConversation().drop(before).any { it.role == "assistant" && it.content.contains(Fixture.HELD_REPLY) } }

            assertTrue("after the turn the same result is accepted", h.conversation.deliverWorkspaceReply(event))
            h.await(10) { h.savedDeliveries().any { it.content.contains(Fixture.RESULT) } }
        }
    }

    /** Only the orchestrator declares the answer tool; a worker cannot answer for it. */
    @Test fun onlyTheOrchestratorDeclaresAnswerAssistant() {
        Fixture(temporary.newFolder(), routeEnabled = true, gateEnabled = false).use { h ->
            assertTrue(h.conversation.submit(Fixture.SEED))
            assertTrue("a worker turn must run", h.workerEntered.await(60, TimeUnit.SECONDS))
            assertTrue("the orchestrator declares answer_assistant", "answer_assistant" in h.mainToolNames)
            assertFalse("a worker does not declare answer_assistant", "answer_assistant" in h.workerToolNames)
        }
    }

    private data class DemoState(val triggers: Int, val tickets: String)

    private class Fixture(
        val root: File,
        val answersQuestions: Boolean = true,
        val questionLimitMillis: Long = 5_000,
        val routeEnabled: Boolean = false,
        val gateEnabled: Boolean = true,
    ) : AutoCloseable {
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val workspace = File(root, "workspace").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val log = DiagnosticLog(File(data, "diagnostics"), "ask-workspace-test", freeSpace = { Long.MAX_VALUE })
        val cards = CardRepository(store, File(data, "cards"))
        val history = HistoryRepository(store, File(data, "context")) { log }
        private fun profile(model: String) = RoleModelProfile("deepseek",
            mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", model, "fixture-key")))
        @Volatile var settings = AppSettings(autoSpeak = false,
            agentDirectories = listOf(AgentDirectory(workspace.path, writable = true, projectId = "demo")),
            roleModels = RoleModels(profile("front"), profile("main"), profile("worker")))

        val requests = CopyOnWriteArrayList<ChatRequest>()
        val mainToolNames = CopyOnWriteArrayList<String>()
        val workerToolNames = CopyOnWriteArrayList<String>()
        val workerEntered = CountDownLatch(1)
        val holdEntered = CountDownLatch(1)
        val frontRelease = CountDownLatch(1)
        private val lock = Any()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        @Volatile private var answeredQuestionId: String? = null
        lateinit var conversation: Conversation
        lateinit var owner: DesktopSuperAgent
        lateinit var taskHarness: DesktopTaskHarness

        private val scripted = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                requests.add(request)
                when (request.model) {
                    "front" -> front(request, onEvent)
                    "main" -> orchestrator(request, onEvent)
                    "worker" -> {
                        workerToolNames.addAll(request.tools.map { it.name })
                        workerEntered.countDown()
                        text(onEvent, "worker finished")
                    }
                    else -> error("Unexpected model: " + request.model)
                }
            }
        }

        private val structuredFront = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                if (request.model != "front" || request.tools.none { it.name == "submit_reply" }) {
                    scripted.stream(request, onEvent)
                    return
                }
                val events = mutableListOf<ChatStreamEvent>()
                scripted.stream(request) { events += it }
                val text = events.filterIsInstance<ChatStreamEvent.Content>().joinToString("") { it.text }
                if (events.any { it is ChatStreamEvent.ToolCallDelta } || text.isBlank()) {
                    events.forEach(onEvent)
                } else {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, "submit-" + java.util.UUID.randomUUID(),
                        "submit_reply", JSONObject().put("speech_summary", text).put("full_reply", text).toString()))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                }
            }
        }

        private fun front(request: ChatRequest, emit: (ChatStreamEvent) -> Unit) {
            val user = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
            val answered = request.messages.any { it.role == Role.TOOL }
            when {
                HOLD in user -> {
                    holdEntered.countDown()
                    runCatching { frontRelease.await(20, TimeUnit.SECONDS) }
                    text(emit, HELD_REPLY)
                }
                ASK in user -> if (!answered) tool(emit, "front-ask", "ask_workspace",
                    JSONObject().put("project", "demo").put("question", QUESTION))
                else text(emit, "问到了。")
                SEED in user -> if (!answered) tool(emit, "front-seed", "send_request",
                    JSONObject().put("project", "demo").put("brief", SEED_BRIEF))
                else text(emit, "已交给 demo。")
                else -> text(emit, "收到。")
            }
        }

        private fun orchestrator(request: ChatRequest, emit: (ChatStreamEvent) -> Unit) {
            mainToolNames.addAll(request.tools.map { it.name })
            val calls = request.messages.flatMap { it.toolCalls }
            val candidate = request.messages.filter { it.role == Role.USER }.mapNotNull { message ->
                runCatching { JSONObject(message.content.orEmpty()) }.getOrNull()
            }.lastOrNull { it.optString("kind") == "candidate" }
            val question = request.messages.lastOrNull {
                it.role == Role.USER && it.content.orEmpty().contains("The assistant asks")
            }?.content.orEmpty()
            val questionId = Regex("\\(question ([^)]+)\\)").find(question)?.groupValues?.get(1)
            val gateCalled = calls.any { it.name == "shell" }
            when {
                questionId != null && answersQuestions && answeredQuestionId == null -> {
                    answeredQuestionId = questionId
                    tool(emit, "main-answer", "answer_assistant",
                        JSONObject().put("question", questionId).put("answer", ANSWER_TEXT))
                }
                candidate != null && gateEnabled && !gateCalled -> tool(emit, "main-gate", "shell", JSONObject()
                    .put("command", "echo started > /workspace/gate-started; while [ ! -f /workspace/gate-release ]; do :; done")
                    .put("timeoutSeconds", 30))
                candidate != null && routeEnabled && calls.none { it.name == "orchestrator_route" } ->
                    tool(emit, "main-route", "orchestrator_route", JSONObject().put("decisions", JSONArray().put(JSONObject()
                        .put("kind", "accept").put("trigger_id", candidate.getString("trigger_id")).put("title", "问一问")
                        .put("worktree_name", "ask-workspace").put("acknowledgement", "已收到原始需求。"))))
                else -> text(emit, "先等一等。")
            }
        }

        init {
            File(workspace, "input.txt").writeText("第一行内容\n")
            val settingsGateway = object : SettingsGateway { override fun load() = settings }
            val events = object : EventSink { override fun emit(event: NativeEvent) = Unit }
            val cache = TtsCache(File(data, "tts"))
            val audio = object : AudioGateway {
                override fun transcribe(apiKey: String, wav: ByteArray): String = error("No ASR fixture")
                override fun synthesize(apiKey: String, text: String, voice: String): ByteArray = error("Auto speech is off")
            }
            val output = object : SpeechOutput {
                override fun start(onStart: () -> Unit, onDone: () -> Unit): Long = error("Auto speech is off")
                override suspend fun send(pcm: ByteArray, token: Long): Boolean = error("Auto speech is off")
                override fun finish(token: Long) = Unit
                override fun stop() = Unit
            }
            val speech = SpeechController(settingsGateway, ReplyStreamer(TtsSynthesizer(audio, cache), output, scope), cache, events)
            val chat = ChatController(settingsGateway, ChatSession(structuredFront),
                capabilities = { current, turn, _, origin, _ ->
                    taskHarness.bindAssistant(origin, turn, owner.assistantAccess(current),
                        SuperAgentConversationDelivery.DESKTOP).let {
                        AssistantTurnCapabilities(workspaceTools = it.tools, completeWorkspaceReply = it.completeReply)
                    }
                }, nativeWorkspaces = true, speech = speech, say = {}, emitter = events, scope = scope)
            conversation = Conversation(settingsGateway, history, cards,
                com.mindtravel.reduction.plugin.skill.PromptPack, chat, events, { "2026-12-01" })
            conversation.onWorkspaceDeliveryReady = { owner.wake() }
            val peer = object : DesktopPeerAuthority {
                override fun current(): String? = null
                override fun <T> withCurrent(action: (String?) -> T): T = action(null)
            }
            owner = DesktopSuperAgent(data, config, { settings }, lock, store, cards, desktopPublicPrivacy(), structuredFront,
                CardSources(File(config, "mounts.json")), log, { conversation }, { history }, peer, {},
                platform = DesktopRuntime.company, questions = WorkspaceQuestions(questionLimitMillis))
            taskHarness = desktopSuperAgentHarness(
                File(data, "native-runtime/assistant-questions.sqlite3"),
                activePhone = { null },
                receiveAnswer = { message, note, deliveryId, session ->
                    conversation.submit(message, note, emptyList(), trace = session, deliveryId = deliveryId, privateRouting = true)
                },
            ) { owner }
            owner.refresh()
        }

        fun await(seconds: Long, condition: () -> Boolean) {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds)
            while (System.nanoTime() < until) {
                if (condition()) return
                Thread.sleep(20)
            }
            fail("Desktop did not settle: " + runCatching { owner.read("demo") }.getOrElse { it.toString() })
        }

        fun awaitQuestionEnqueued(seconds: Long) {
            try { await(seconds) { questionPendingInInbox() } }
            catch (failure: AssertionError) {
                throw AssertionError(failure.message + "\nrequests:\n" +
                    requests.groupBy { it.model }.map { (model, rows) ->
                        model + " x" + rows.size + ": " + rows.joinToString(" | ") { request ->
                            "tools=" + request.messages.flatMap { it.toolCalls }.map { it.name } + " users=" +
                                request.messages.filter { it.role == Role.USER }.map { it.content.orEmpty().take(120) } + " frontTool=" +
                                request.messages.filter { it.role == Role.TOOL }.map { it.toolCallId + "=" + it.content.orEmpty().take(80) }
                        }
                    }.joinToString("\n") + "\nsessions:\n" + sessionRows(), failure)
            }
        }

        private fun sessionRows(): String = File(data, "native-runtime").walkTopDown()
            .filter { it.isFile && it.name == "sessions.sqlite" }.joinToString("\n") { database ->
                runCatching {
                    DriverManager.getConnection("jdbc:sqlite:" + database.absolutePath).use { connection ->
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT box, substr(value,1,160) FROM session_message ORDER BY seq").use { rows ->
                                buildString {
                                    append(database.absolutePath).append(": ")
                                    while (rows.next()) append(rows.getString(1)).append("=").append(rows.getString(2)).append(" ; ")
                                }
                            }
                        }
                    }
                }.getOrElse { "unreadable " + it }
            }

        private fun questionPendingInInbox(): Boolean {
            val databases = File(data, "native-runtime").walkTopDown()
                .filter { it.isFile && it.name == "sessions.sqlite" }.toList()
            return databases.any { database ->
                runCatching {
                    DriverManager.getConnection("jdbc:sqlite:" + database.absolutePath).use { connection ->
                        connection.createStatement().use { statement ->
                            statement.executeQuery("SELECT COUNT(*) FROM session_message WHERE box='nextStep' " +
                                "AND instr(value,'The assistant asks')>0").use { rows -> rows.next() && rows.getInt(1) > 0 }
                        }
                    }
                }.getOrDefault(false)
            }
        }

        fun releaseGate() {
            try { File(workspace, "gate-release").writeText("go\n") } catch (_: Exception) { }
        }

        fun awaitFrontToolResult(callId: String, seconds: Long): String {
            var result: String? = null
            await(seconds) {
                result = requests.filter { it.model == "front" }.flatMap { it.messages }
                    .lastOrNull { it.role == Role.TOOL && it.toolCallId == callId }?.content
                result != null
            }
            return requireNotNull(result)
        }

        fun demoState(): DemoState {
            val view = owner.read("demo")
            val tickets = view.getJSONArray("tickets")
            return DemoState(view.getJSONArray("triggers").length(), (0 until tickets.length()).joinToString("|") {
                val ticket = tickets.getJSONObject(it)
                ticket.optString("ticket_id") + ":" + ticket.optString("state")
            })
        }

        fun savedConversation(): List<HistoryRepository.Entry> {
            var saved: HistoryRepository.Snapshot? = null
            HistoryRepository(PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))), File(data, "independent-context")) { null }.load { saved = it }
            return requireNotNull(saved).entries
        }

        fun savedDeliveries(): List<HistoryRepository.Entry> =
            savedConversation().filter { it.id.startsWith("workspace-result-") }

        override fun close() {
            frontRelease.countDown()
            releaseGate()
            try { owner.close() } finally { scope.cancel() ; log.close() }
        }

        companion object {
            const val SEED = "demo 先把手上这件事做起来，等我问你再答。"
            const val SEED_BRIEF = "请核对 demo 工作区的 input.txt，把第一行内容整理成一份简短报告，并说明你核对到了什么。"
            const val ASK = "问一下 demo 现在核对到哪一步了。"
            const val QUESTION = "你现在核对到哪一步了？"
            const val ANSWER_TEXT = "正在核对 input.txt 的第一行，马上就好。"
            const val HOLD = "这一轮先别结束，我还在想。"
            const val HELD_REPLY = "这一轮结束了。"
            const val RESULT = "工作区交回的结果：第一行内容是「第一行内容」。"

            fun tool(emit: (ChatStreamEvent) -> Unit, id: String, name: String, args: JSONObject) {
                emit(ChatStreamEvent.ToolCallDelta(0, id, name, args.toString()))
                emit(ChatStreamEvent.Finished("tool_calls"))
                emit(ChatStreamEvent.Done)
            }

            fun text(emit: (ChatStreamEvent) -> Unit, value: String) {
                emit(ChatStreamEvent.Content(value))
                emit(ChatStreamEvent.Finished("stop"))
                emit(ChatStreamEvent.Done)
            }
        }
    }
}
