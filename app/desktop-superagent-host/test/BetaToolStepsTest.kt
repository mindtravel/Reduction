package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Steps shown and read during a beta turn, observed through the real relay, controller and history. */
class BetaToolStepsTest {
    @get:Rule val folder = TemporaryFolder()

    private enum class Mode { READ_ROUTE_SUBMIT, ONLY_SUBMIT, FAIL_READ, STOP, IGNORE }

    private class Gateway : ChatGateway {
        val workerToolCalls = AtomicInteger()
        @Volatile var mode = Mode.READ_ROUTE_SUBMIT
        @Volatile var failAfterTimeout = false
        private val rounds = ConcurrentHashMap<String, AtomicInteger>()

        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            val system = request.messages.firstOrNull { it.role == Role.SYSTEM }?.content.orEmpty()
            val lastUser = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
            if (system == betaMasterPrompt()) {
                val prompt = runCatching { JSONObject(lastUser) }.getOrDefault(JSONObject())
                val key = prompt.optString("trigger_id", lastUser.take(80))
                val round = rounds.computeIfAbsent(key) { AtomicInteger() }.incrementAndGet()
                if (failAfterTimeout && round > 1) throw IllegalStateException("round after timeout")
                val actionable = prompt.optString("kind") == "message" && prompt.optString("trigger_id").isNotEmpty()
                when (if (actionable) mode else Mode.ONLY_SUBMIT) {
                    Mode.READ_ROUTE_SUBMIT -> when (round) {
                        1 -> tool(onEvent, "search_cards", JSONObject().put("query", "整理"))
                        2 -> routeAccept(onEvent, prompt)
                        else -> submit(onEvent)
                    }
                    Mode.ONLY_SUBMIT -> submit(onEvent)
                    Mode.FAIL_READ -> when (round) {
                        1 -> tool(onEvent, "orchestrator_ticket_note",
                            JSONObject().put("ticket_id", "不存在的工单").put("text", "补充"))
                        else -> submit(onEvent)
                    }
                    Mode.STOP -> when (round) {
                        1 -> routeStop(onEvent, prompt)
                        else -> submit(onEvent)
                    }
                    Mode.IGNORE -> when (round) {
                        1 -> routeIgnore(onEvent, prompt)
                        else -> submit(onEvent)
                    }
                }
            } else {
                workerToolCalls.incrementAndGet()
                onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_report",
                    JSONObject().put("state", "ready").put("summary", "卡片已经整理好。")
                        .put("deliverables", JSONArray()).toString()))
            }
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }

        private fun tool(onEvent: (ChatStreamEvent) -> Unit, name: String, arguments: JSONObject) {
            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), name, arguments.toString()))
        }

        private fun routeAccept(onEvent: (ChatStreamEvent) -> Unit, prompt: JSONObject) {
            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_route", JSONObject()
                .put("decisions", JSONArray().put(JSONObject()
                    .put("kind", "accept").put("trigger_id", prompt.optString("trigger_id"))
                    .put("title", "整理卡片").put("worktree_name", "organize-cards")
                    .put("acknowledgement", "先给你一份整理清单。"))).toString()))
        }

        private fun routeStop(onEvent: (ChatStreamEvent) -> Unit, prompt: JSONObject) {
            val ticketId = prompt.optJSONArray("delivered_to")?.optJSONObject(0)?.optString("ticket_id").orEmpty()
            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_route", JSONObject()
                .put("decisions", JSONArray().put(JSONObject()
                    .put("kind", "stop").put("trigger_id", prompt.optString("trigger_id"))
                    .put("ticket_id", ticketId).put("reason", "用户要求停止"))).toString()))
        }

        private fun routeIgnore(onEvent: (ChatStreamEvent) -> Unit, prompt: JSONObject) {
            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_route", JSONObject()
                .put("decisions", JSONArray().put(JSONObject()
                    .put("kind", "ignore").put("trigger_id", prompt.optString("trigger_id"))
                    .put("reason", "不需要工单"))).toString()))
        }

        private fun submit(onEvent: (ChatStreamEvent) -> Unit) {
            onEvent(ChatStreamEvent.ToolCallDelta(1, UUID.randomUUID().toString(), "submit_reply",
                StructuredReply("已派工。", "整理完成。", "整理完成：已派工。").toJson().toString()))
        }
    }

    private fun platform(root: File): CompanyPlatform = object : CompanyPlatform {
        override val windows = false
        override val configDir = File(root, "config").apply { mkdirs() }
        override fun localPath(path: String) = File(path)
        override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
        override val cardProgramDirectory: File get() = File(root, "program")
        override val cardPageSlicer = object : CardPageSlicer {
            override fun pageCount(file: File) = 1
            override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = if (page == 1) file.readBytes() else null
        }
        override fun python(script: String, useConfiguredReader: Boolean): Process = error("no python in this test")
        override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
        override fun openFolder(folder: File) = Unit
        override fun workspaceSupervisor(): WorkspaceCommandSupervisor = WorkspaceCommandSupervisor {
            ProcessBuilder("/bin/sh", "-c", "read line; printf '%s' '" +
                "{\"treeExited\":true,\"exitCode\":1,\"stdout\":\"\",\"stderr\":\"\"," +
                "\"stdoutTruncated\":false,\"stderrTruncated\":false,\"cancelled\":false,\"pid\":0,\"pids\":[]}'").start()
        }
    }

    private inner class Fixture(
        name: String,
        turnTimeoutMs: Long = BetaConversationEngine.DEFAULT_TURN_TIMEOUT_MS,
        private val toolWrap: ((SessionInfo, HarnessTools) -> HarnessTools)? = null,
    ) : AutoCloseable {
        val data = folder.newFolder(name)
        val config = File(data, "config").apply { mkdirs() }
        val user = File(data, "user").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val history = HistoryRepository(store, File(data, "context")) { null }
        val cards = CardRepository(store, File(data, "card-cache"))
        val gateway = Gateway()
        val events = CopyOnWriteArrayList<NativeEvent>()
        val speechPushes = CopyOnWriteArrayList<Pair<String, String>>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        @Volatile var currentSettings: AppSettings
        private val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        private val settingsGateway: SettingsGateway
        private val emitter = object : EventSink {
            override fun emit(event: NativeEvent) { events += event }
        }
        private val ended = ConcurrentHashMap<String, () -> Unit>()
        private val speech = object : SpeechController {
            override fun open(id: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, onEnd: () -> Unit) {
                ended[id] = onEnd
            }
            override fun push(id: String, text: String) {
                if (currentSettings.autoSpeak) speechPushes += id to text
            }
            override fun restart(id: String) = Unit
            override fun close(id: String) { ended.remove(id)?.invoke() }
            override fun stop(notify: Boolean) = Unit
        }
        private val beta = DesktopBetaWorkspace(data)
        private val workerGate = CountDownLatch(1)
        lateinit var conversation: Conversation
        private lateinit var host: BetaConversationHost
        private lateinit var owner: DesktopSuperAgent

        init {
            currentSettings = AppSettings(
                agentDirectories = listOf(AgentDirectory(user.path, writable = true, projectId = "demo")),
                roleModels = RoleModels(profile, profile, profile))
            settingsGateway = object : SettingsGateway { override fun load() = currentSettings }
            host = BetaConversationHost({ conversation })
            owner = DesktopSuperAgent(
                data, config, { currentSettings }, Any(), store, cards, desktopPublicPrivacy(), gateway,
                CardSources(File(config, "mounts.json")),
                DiagnosticLog(File(data, "diagnostics"), "beta-tool-steps", freeSpace = { Long.MAX_VALUE }),
                { conversation }, { history },
                object : DesktopPeerAuthority {
                    override fun current(): String? = null
                    override fun <T> withCurrent(action: (String?) -> T): T = action(null)
                }, {}, platform(user), builtinWorkspace = beta,
                stateDirectories = { beta.stateDirectory },
                wrapTools = { info, tools ->
                    val base = betaHarnessTools(info, tools)
                    toolWrap?.invoke(info, base) ?: base
                },
                masterPrompt = host::prompt,
                workerPromptSuffix = ModelText.text("harness/superagent-beta/worker/delivery"),
                standing = host.relay,
            )
            val harness = host.harness(desktopSuperAgentHarness(
                File(beta.stateDirectory, "assistant-questions.sqlite3"),
                activePhone = { null }, receiveAnswer = { _, _, _, _ -> false },
            ) { owner })
            val engine = host.engine(turnTimeoutMs) {
                val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
                host.relay.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime)
                BetaConversationRuntime(runtime.masterId, runtime.sessions, runtime)
            }
            val chat = ChatController(
                settingsGateway, engine,
                capabilities = { _, turn, _, origin, _ ->
                    val binding = harness.bindAssistant(origin, turn, owner.assistantAccess(currentSettings),
                        ConversationDeliveryProtocol.DESKTOP)
                    AssistantTurnCapabilities(workspaceTools = binding.tools,
                        completeWorkspaceReply = binding.completeReply, cardsThroughWorkspace = true)
                },
                consultation = { _, _, _ -> error("No consultation") },
                onWorkspaceQuestion = { _, _, _, _, _, _ -> error("No workspace question") },
                speech = speech, say = {}, emitter = emitter, scope = scope)
            conversation = Conversation(settingsGateway, history, cards,
                com.mindtravel.reduction.plugin.skill.PromptPack, chat, emitter, { "2026-12-10" })
        }

        fun runtime(): WorkspaceRuntime = owner.runtimeFor(DesktopBetaWorkspace.ID)

        fun submit(text: String) { assertTrue("message was not accepted", conversation.submit(text)) }

        fun reset() { events.clear(); speechPushes.clear() }

        fun await(what: String, timeoutMs: Long = 20_000, check: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (System.nanoTime() < deadline) {
                if (check()) return
                Thread.sleep(20)
            }
            throw AssertionError("Timed out waiting for $what")
        }

        fun submitAndAwait(text: String) {
            val before = events.size
            submit(text)
            await("terminal event for $text") {
                events.subList(before, events.size).any { it is NativeEvent.ChatDone || it is NativeEvent.ChatError || it is NativeEvent.ChatAborted }
            }
        }

        fun starts() = events.filterIsInstance<NativeEvent.ToolStarted>()
        fun finishes() = events.filterIsInstance<NativeEvent.ToolFinished>()
        fun spoken(id: String) = speechPushes.filter { it.first == id }.map { it.second }
        fun lastDoneId() = events.filterIsInstance<NativeEvent.ChatDone>().lastOrNull()?.id
        fun firstDoneId() = events.filterIsInstance<NativeEvent.ChatDone>().firstOrNull()?.id
        fun tickets() = runtime().store.tickets.list()
        fun assistantRows() = JSONArray(conversation.historyJson()).let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.getString("role") == "assistant" }
        }

        override fun close() {
            runCatching { workerGate.countDown() }
            runCatching { owner.close() }
            runCatching { scope.cancel() }
        }
    }

    private fun step(event: String, state: String) = JSONObject().put("event", event).put("state", state)

    private fun recordTrace(traces: MutableList<JSONArray>, vararg steps: JSONObject) {
        traces += JSONArray().apply { steps.forEach(::put) }
    }

    private fun verifyWithDocumentedMachine(traces: List<JSONArray>) {
        val observations = folder.newFile("tool-step-traces.json").apply {
            writeText(JSONArray(traces).toString())
        }
        val root = generateSequence(File(".").absoluteFile) { it.parentFile }.first {
            File(it, "dev/checks/integration/application/tool-steps.mjs").isFile
        }
        val output = folder.newFile("tool-step-check.txt")
        val process = ProcessBuilder("node",
            File(root, "dev/checks/integration/application/tool-steps.mjs").path, observations.path)
            .directory(root).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("Tool step state verification timed out", process.waitFor(30, TimeUnit.SECONDS))
            assertEquals(output.readText(), 0, process.exitValue())
            print(output.readText())
        } finally { process.destroyForcibly() }
    }

    @Test(timeout = 120_000)
    fun shownAndSpokenStepsFollowTheDocumentedMachine() {
        val traces = mutableListOf<JSONArray>()

        Fixture("speech-on").use { f ->
            f.gateway.mode = Mode.READ_ROUTE_SUBMIT
            f.submitAndAwait("帮我整理卡片")
            val turn = f.starts().first().id
            assertEquals(listOf("我查一下。", "我去分配任务。"), f.starts().map { it.summary })
            assertEquals(listOf(true, true), f.finishes().map { it.success })
            assertEquals(listOf("我查一下。", "整理完成。"), f.spoken(turn))
            val answers = f.assistantRows()
            assertEquals(1, answers.size)
            assertEquals("整理完成：已派工。", answers.single().getString("content"))
            assertFalse("a step sentence must not be saved as a conversation line",
                answers.single().getString("content").contains("我查一下。"))
            recordTrace(traces, step("TS01", "Run"), step("TS02", "Run"), step("TS03", "Run"), step("TS04", "Quiet"))
        }

        Fixture("speech-off").use { f ->
            f.currentSettings = f.currentSettings.copy(autoSpeak = false)
            f.gateway.mode = Mode.READ_ROUTE_SUBMIT
            f.submitAndAwait("帮我整理卡片")
            val turn = f.starts().first().id
            assertEquals(listOf("我查一下。", "我去分配任务。"), f.starts().map { it.summary })
            assertEquals(listOf(true, true), f.finishes().map { it.success })
            assertEquals(emptyList<String>(), f.spoken(turn))
            assertEquals(1, f.assistantRows().size)
            recordTrace(traces, step("TS06", "Quiet"), step("TS06", "Quiet"))
        }

        Fixture("submit-only").use { f ->
            f.gateway.mode = Mode.ONLY_SUBMIT
            f.submitAndAwait("只回答")
            assertEquals(emptyList<String>(), f.starts().map { it.name })
            assertEquals(emptyList<String>(), f.finishes().map { it.name })
            assertEquals(listOf("整理完成。"), f.spoken(requireNotNull(f.lastDoneId())))
            assertEquals(1, f.assistantRows().size)
            recordTrace(traces, step("TS05", "Quiet"))
        }

        Fixture("tool-failure").use { f ->
            f.gateway.mode = Mode.FAIL_READ
            f.submitAndAwait("给工单补充")
            val turn = f.starts().first().id
            assertEquals(listOf("我补充给执行者。"), f.starts().map { it.summary })
            val failed = f.finishes().single()
            assertEquals("orchestrator_ticket_note", failed.name)
            assertFalse("a failed tool must mark its line failed", failed.success)
            assertEquals(listOf("我补充给执行者。", "整理完成。"), f.spoken(turn))
            recordTrace(traces, step("TS01", "Run"), step("TS03", "Run"), step("TS04", "Quiet"))
        }

        Fixture("stop").use { f ->
            f.gateway.mode = Mode.READ_ROUTE_SUBMIT
            f.submitAndAwait("帮我整理卡片")
            assertEquals(1, f.tickets().size)
            f.reset()
            f.gateway.mode = Mode.STOP
            f.submitAndAwait("停掉它")
            val turn = requireNotNull(f.firstDoneId())
            val steps = f.starts().filter { it.id == turn }
            assertEquals(listOf("我去停掉它。"), steps.map { it.summary })
            assertTrue(f.finishes().filter { it.id == turn }.all { it.success })
            assertEquals(listOf("我去停掉它。", "整理完成。"), f.spoken(turn))
            recordTrace(traces, step("TS01", "Run"), step("TS03", "Run"), step("TS04", "Quiet"))
        }

        val blocked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockOnce = AtomicBoolean(true)
        Fixture("timeout", turnTimeoutMs = 2_000, toolWrap = { info, tools ->
            if (info.role != SessionRole.orchestrator) tools else object : HarnessTools by tools {
                override fun execute(call: com.mindtravel.reduction.runtime.api.model.ToolCall,
                                    executionId: String, requestId: String): HarnessToolResult {
                    if (call.name == "search_cards" && blockOnce.compareAndSet(true, false)) {
                        blocked.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                    return tools.execute(call, executionId, requestId)
                }
            }
        }).use { f ->
            f.gateway.mode = Mode.READ_ROUTE_SUBMIT
            f.submit("超时的一轮")
            assertTrue("the tool must start before the turn times out", blocked.await(10, TimeUnit.SECONDS))
            f.await("turn timeout") { f.events.any { it is NativeEvent.ChatError } }
            assertEquals(listOf("我查一下。"), f.starts().map { it.summary })
            assertFalse("an interrupted step must not stay running", f.finishes().single().success)
            recordTrace(traces, step("TS01", "Run"), step("TS07", "Quiet"))

            f.gateway.failAfterTimeout = true
            release.countDown()
            f.runtime().sessions.whenIdle(f.runtime().masterId).get(15, TimeUnit.SECONDS)
            f.gateway.failAfterTimeout = false
            f.reset()
            f.gateway.mode = Mode.READ_ROUTE_SUBMIT
            f.submitAndAwait("再来一次")
            val turn = requireNotNull(f.lastDoneId())
            assertEquals("我查一下。", f.starts().filter { it.id == turn }.first().summary)
            assertEquals("the next turn starts from not-yet-spoken", listOf("我查一下。", "整理完成。"),
                f.spoken(turn))
            recordTrace(traces, step("TS01", "Run"), step("TS02", "Run"), step("TS03", "Run"), step("TS04", "Quiet"))
        }

        verifyWithDocumentedMachine(traces)
    }

    @Test(timeout = 60_000)
    fun workerToolCallsStayOutOfTheConversation() {
        Fixture("worker-tools").use { f ->
            f.gateway.mode = Mode.READ_ROUTE_SUBMIT
            f.submitAndAwait("帮我整理卡片")
            f.await("worker tool call", timeoutMs = 20_000) { f.gateway.workerToolCalls.get() > 0 }
            assertTrue("the master's own steps still show", f.starts().any { it.name == "orchestrator_route" })
            assertFalse("a worker tool must never become a conversation step",
                f.starts().any { it.name == "orchestrator_report" })
        }
    }

    @Test(timeout = 60_000)
    fun aRouteThatIgnoresShowsNoStep() {
        Fixture("ignore").use { f ->
            f.gateway.mode = Mode.IGNORE
            f.submitAndAwait("不用管")
            assertTrue("a route with kind ignore must not add a line", f.starts().isEmpty())
            assertEquals(listOf("整理完成。"), f.spoken(requireNotNull(f.lastDoneId())))
            assertEquals(1, f.assistantRows().size)
        }
    }
}
