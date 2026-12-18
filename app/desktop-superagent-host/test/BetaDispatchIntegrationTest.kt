package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.TestDesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketEnd
import com.mindtravel.reduction.app.desktopsuperagent.superagent.ReportDeliverables
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.format.CardComponents
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceShellInputs
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.TestSpeechController
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.TestWorkspaceFilePolicy
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.ToolGroup
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelSessionGateway
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.TestCompanyPlatform
import com.mindtravel.reduction.runtime.tool.registry.ToolAuthorization
import com.mindtravel.reduction.runtime.tool.registry.ToolDecision
import com.mindtravel.reduction.runtime.tool.registry.ToolDenial
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** One scripted master turn: optional route decisions, then the reply it submits. */
internal data class MasterTurn(
    val decisions: String? = null,
    val summary: String,
    val spoken: String,
    val full: String? = null,
    val tool: Pair<String, JSONObject>? = null,
)

/** Dispatch, follow-ups and worker results through the real beta runtime and a fake gateway. */
class BetaDispatchIntegrationTest {
    @get:Rule val folder = TemporaryFolder()

    private fun platform(root: File, captured: MutableList<JSONObject>): CompanyPlatform =
        TestCompanyPlatform(root, sandbox = TestCompanyPlatform.processSandbox { FakeSupervisor(captured).start() })

    /**
     * A fake execution layer that records each request the host sends it. Prepare/verify calls get
     * the old "exit 1" receipt; a Shell call answers READY and a complete exit frame.
     */
    private class FakeSupervisor(private val captured: MutableList<JSONObject>) : WorkspaceCommandSupervisor {
        override fun start(): Process = FakeProcess(captured)
    }

    private class FakeProcess(private val captured: MutableList<JSONObject>) : Process() {
        private val stdinWrite = java.io.PipedOutputStream()
        private val stdinRead = java.io.PipedInputStream(stdinWrite, 1 shl 16)
        private val stdoutWrite = java.io.PipedOutputStream()
        private val stdoutRead = java.io.PipedInputStream(stdoutWrite, 1 shl 16)
        private val stderrWrite = java.io.PipedOutputStream()
        private val stderrRead = java.io.PipedInputStream(stderrWrite, 1 shl 16)
        private val done = CountDownLatch(1)
        @Volatile private var code = 1
        private val worker = kotlin.concurrent.thread(isDaemon = true, name = "fake-execution-layer") {
            val reader = stdinRead.bufferedReader()
            val line = reader.readLine()
            if (line == null) {
                done.countDown()
                return@thread
            }
            val request = JSONObject(line)
            captured += request
            // A Shell request carries the primary/work/input mounts; a prepare/verify command
            // names only its execution root and exits 1 like the old fake.
            code = if ((request.optJSONArray("mounts")?.length() ?: 0) >= 2) 0 else 1
            runCatching { stdoutWrite.close() }
            runCatching { stderrWrite.close() }
            done.countDown()
        }
        override fun getOutputStream() = stdinWrite
        override fun getInputStream() = stdoutRead
        override fun getErrorStream() = stderrRead
        override fun waitFor(timeout: Long, unit: TimeUnit) = done.await(timeout, unit)
        override fun waitFor(): Int { done.await(); return code }
        override fun exitValue(): Int {
            check(done.count == 0L) { "process has not exited" }
            return code
        }
        override fun destroy() { code = 143; done.countDown() }
        override fun destroyForcibly(): Process { destroy(); return this }
        override fun isAlive() = done.count > 0
        override fun pid() = ProcessHandle.current().pid() + 10_000
        override fun toHandle(): ProcessHandle = ProcessHandle.current()
    }

    internal open class Gateway : TestChatGateway() {
        @Volatile var routeFields = emptySet<String>()
        val masterSystemPrompts = CopyOnWriteArrayList<String>()
        val workerSystemPrompts = CopyOnWriteArrayList<String>()
        /** Every message a worker's request carried, so a test can see what the worker was told. */
        val workerRequests = CopyOnWriteArrayList<String>()
        /** User-role messages in each worker model request, in order. */
        val workerUserMessages = CopyOnWriteArrayList<List<String>>()
        /** Holds the fake worker's stream open until a test releases it. */
        @Volatile var workerBlock: CompletableFuture<Unit>? = null
        /** The names a worker was offered, and what its first read of its own ticket returned. */
        val workerTools = CopyOnWriteArrayList<List<String>>()
        val workerToolResults = CopyOnWriteArrayList<String>()
        @Volatile var workerReadsTicketFirst = false
        /** A host tool the worker calls in its first round, with these arguments. */
        @Volatile var workerCallsFirst: Pair<String, String>? = null
        /** A host tool the worker calls in another round, chosen from the round number. */
        @Volatile var workerCall: ((Int) -> Pair<String, String>?)? = null
        val masterMessages = CopyOnWriteArrayList<String>()
        val masterImages = CopyOnWriteArrayList<List<ChatImage>>()
        val masterTools = CopyOnWriteArrayList<List<String>>()
        val masterRounds = java.util.concurrent.atomic.AtomicInteger()
        /** Every model-visible user message in each master request, in order. */
        val masterUserMessages = CopyOnWriteArrayList<List<String>>()
        /** A test may script a whole master response; true means it emitted the calls itself. */
        @Volatile var masterTurn: ((ChatRequest, (ChatStreamEvent) -> Unit) -> Boolean)? = null
        /** Optional real model gateway for live master acceptance; workers keep their fake. */
        @Volatile var delegate: ChatGateway? = null
        /** A tool the master calls in its first round, with these arguments. */
        @Volatile var masterCallsFirst: Pair<String, String>? = null
        val workerGate = CountDownLatch(1)
        @Volatile var workerHoldMillis: Long = 10_000
        val workerRounds = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var workerMalformedFirst = false
        @Volatile var workerFailure: Throwable? = null
        /** The worker answers with this plain final message and calls no tool, as a whole-task program does. */
        @Volatile var workerPlainText: String? = null
        @Volatile var workerReport: JSONObject? = null
        /** A test may choose the report per worker round; null falls back to workerReport. */
        @Volatile var workerReportPlan: ((Int) -> JSONObject?)? = null
        /** A test may pause a worker round after its previous tool results were recorded. */
        @Volatile var workerBeforeRound: ((Int) -> Unit)? = null
        @Volatile var echoWorkerSummary = false
        @Volatile var stopOnFollowUp = false
        /** A scripted master decision for one turn; null keeps the default accept. */
        @Volatile var scriptedTurn: ((JSONObject) -> MasterTurn?)? = null
        /** What the master writes on an accept's workspaces field; null omits it. */
        @Volatile var acceptWorkspaces: List<String>? = null
        /** What the master declares on an accept's deliverables field; null omits it. */
        @Volatile var acceptDeliverables: List<String>? = null
        /** What the master adds to a live ticket on a follow-up note. */
        @Volatile var followUpAddsWorkspaces: List<String>? = null
        /** Who the master names on an accept, as a person who says who should do it; null names no one. */
        @Volatile var acceptExecutor: String? = null
        /** The `<provider>/<model>` each worker request went to, in order. */
        val workerModels = CopyOnWriteArrayList<String>()
        /** Worker requests that were cancelled while they waited. */
        val workerCancelled = java.util.concurrent.atomic.AtomicInteger()

        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            val system = request.messages.firstOrNull { it.role == Role.SYSTEM }?.content.orEmpty()
            val lastUser = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
            if (system == betaMasterPrompt()) {
                masterSystemPrompts += system
                masterMessages += lastUser
                masterImages += request.messages.lastOrNull { it.role == Role.USER }?.images.orEmpty()
                masterTools += request.tools.map { it.name }
                masterUserMessages += request.messages.filter { it.role == Role.USER }.map { it.content.orEmpty() }
                val live = delegate
                if (live != null) {
                    live.stream(request, onEvent)
                    return
                }
                val whole = masterTurn
                if (whole != null && whole(request, onEvent)) {
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                    return
                }
                request.tools.firstOrNull { it.name == "orchestrator_route" }?.let { tool ->
                    routeFields = tool.toJson().getJSONObject("function").getJSONObject("parameters")
                        .getJSONObject("properties").getJSONObject("decisions").getJSONObject("items")
                        .getJSONObject("properties").keySet()
                }
                val first = masterCallsFirst
                if (first != null && masterRounds.incrementAndGet() == 1) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), first.first, first.second))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                    return
                }
                val prompt = runCatching { JSONObject(lastUser) }.getOrNull() ?: JSONObject()
                val open = prompt.optJSONArray("open_tickets")
                val hasOpen = open != null && open.length() > 0
                val scripted = scriptedTurn?.invoke(prompt)
                when {
                    lastUser.contains("\"kind\":\"worker_report\"") -> {
                        if (echoWorkerSummary) {
                            val summary = prompt.optString("summary").orEmpty().ifBlank { "第一张卡可以合并。" }
                            submit(onEvent, summary, summary, summary)
                        } else submit(onEvent, "第一张卡可以合并。", "整理完成。", "整理完成：第一张卡可以合并。")
                    }
                    scripted != null -> {
                        scripted.decisions?.let {
                            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_route", it))
                        }
                        scripted.tool?.let { (name, arguments) ->
                            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), name, arguments.toString()))
                        }
                        submit(onEvent, scripted.summary, scripted.spoken, scripted.full)
                    }
                    stopOnFollowUp && hasOpen -> {
                        val ticketId = open!!.getJSONObject(0).getString("ticket_id")
                        routeStop(onEvent, prompt.getString("trigger_id"), ticketId)
                        submit(onEvent, "已停止。", "已停止。")
                    }
                    followUpAddsWorkspaces != null && hasOpen -> {
                        val ticketId = open!!.getJSONObject(0).getString("ticket_id")
                        onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_ticket_note",
                            JSONObject().put("ticket_id", ticketId).put("text", "这张工单还要用这些工作区。")
                                .put("add_workspaces", JSONArray(followUpAddsWorkspaces!!)).toString()))
                        submit(onEvent, "已补上工作区。", "已补上。")
                    }
                    else -> {
                        routeAccept(onEvent, prompt.getString("trigger_id"))
                        submit(onEvent, "已派工：先出整理清单。", "已派工。")
                    }
                }
            } else {
                workerSystemPrompts += system
                workerModels += request.modelPlugin + "/" + request.model
                workerRequests += request.messages.joinToString("\n") { it.content.orEmpty() }
                workerUserMessages += request.messages.filter { it.role == Role.USER }.map { it.content.orEmpty() }
                workerBlock?.let { runCatching { it.get(15, TimeUnit.SECONDS) } }
                workerTools += request.tools.map { it.name }
                request.messages.filter { it.role == Role.TOOL }.forEach { workerToolResults += it.content.orEmpty() }
                val holdUntil = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(workerHoldMillis)
                while (!workerGate.await(25, TimeUnit.MILLISECONDS)) {
                    if (request.cancellation.isCancelled || System.nanoTime() >= holdUntil) break
                }
                if (request.cancellation.isCancelled) workerCancelled.incrementAndGet()
                request.cancellation.ensureActive()
                workerFailure?.let { throw it }
                val round = workerRounds.incrementAndGet()
                workerBeforeRound?.invoke(round)
                workerPlainText?.let { text ->
                    onEvent(ChatStreamEvent.Content(text))
                    onEvent(ChatStreamEvent.Finished("stop"))
                    onEvent(ChatStreamEvent.Done)
                    return
                }
                val first = workerCallsFirst
                if (first != null && round == 1) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), first.first, first.second))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                    return
                }
                val scriptedCall = workerCall?.invoke(round)
                if (scriptedCall != null) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), scriptedCall.first, scriptedCall.second))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                    return
                }
                if (workerReadsTicketFirst && round == 1) {
                    val ticket = Regex("\"ticket_id\":\"([a-f0-9]{32})\"").find(workerRequests.last())?.groupValues?.get(1).orEmpty()
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_read",
                        JSONObject().put("resource", "ticket/$ticket").toString()))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                    onEvent(ChatStreamEvent.Done)
                    return
                }
                if (workerMalformedFirst && round == 1) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_report",
                        JSONObject().put("state", "ready").toString()))
                } else {
                    val report = workerReportPlan?.invoke(round) ?: workerReport
                        ?: JSONObject().put("state", "ready").put("summary", "卡片已经整理好。").put("deliverables", JSONArray())
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_report",
                        report.toString()))
                }
                onEvent(ChatStreamEvent.Finished("tool_calls"))
                onEvent(ChatStreamEvent.Done)
                return
            }
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }

        private fun routeAccept(onEvent: (ChatStreamEvent) -> Unit, triggerId: String) {
            val decision = JSONObject()
                .put("kind", "accept").put("trigger_id", triggerId)
                .put("title", "整理卡片")
                .putOpt("worktree_name", "organize-cards".takeIf { "worktree_name" in routeFields })
                .put("acknowledgement", "先给你一份整理清单。")
            acceptWorkspaces?.let { decision.put("workspaces", JSONArray(it)) }
            acceptExecutor?.let { decision.put("executor", it) }
            acceptDeliverables?.takeIf { "deliverables" in routeFields }?.let {
                decision.put("deliverables", JSONArray(it))
            }
            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_route",
                JSONObject().put("decisions", JSONArray().put(decision)).toString()))
        }

        private fun routeStop(onEvent: (ChatStreamEvent) -> Unit, triggerId: String, ticketId: String) {
            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_route", JSONObject()
                .put("decisions", JSONArray().put(JSONObject()
                    .put("kind", "stop").put("trigger_id", triggerId).put("ticket_id", ticketId)
                    .put("reason", "用户要求停止"))).toString()))
        }

        private fun submit(onEvent: (ChatStreamEvent) -> Unit, summary: String, spoken: String,
                           full: String? = null) {
            onEvent(ChatStreamEvent.ToolCallDelta(1, UUID.randomUUID().toString(), "submit_reply",
                StructuredReply(summary, spoken, full).toJson().toString()))
        }
    }

    /**
     * Every session it opens says its program runs the whole task, as a subscription plugin such as
     * one that hands the task to a coding assistant does; the worker then never calls the report tool.
     */
    internal class WholeTaskGateway : Gateway(), ModelSessionGateway {
        override fun openModelSession(request: ChatRequest): ModelSession {
            val plain = TestChatGateway { r, e -> stream(r, e) }.openModelSession(request)
            return object : ModelSession by plain { override val runsWholeTask = true }
        }
    }

    private class ScriptedSessions(private val masterId: String) : WorkerSessions {
        var listener: NativeSessionListener? = null
        val prompted = CopyOnWriteArrayList<Pair<String, String>>()
        val deliveries = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val resumes = CopyOnWriteArrayList<String>()
        @Volatile var promptFailure: Throwable? = null
        @Volatile var holdsFailure: Throwable? = null
        @Volatile var resumeFailure: Throwable? = null
        @Volatile var storeOnPrompt = true
        @Volatile var holdsCheck: ((String) -> Boolean)? = null
        @Volatile var existsResult = true
        @Volatile var runningResult = true

        override fun prompt(sessionId: String, requestId: String, text: String, mode: DeliveryMode,
                            authorize: () -> Unit, accepted: () -> Unit): java.util.concurrent.CompletionStage<Unit> {
            prompted += requestId to text
            if (storeOnPrompt) deliveries += promptedId(requestId)
            promptFailure?.let { return CompletableFuture.failedFuture(it) }
            accepted()
            return CompletableFuture.completedFuture(Unit)
        }

        override fun subscribe(listener: NativeSessionListener): AutoCloseable {
            this.listener = listener
            return AutoCloseable { if (this.listener === listener) this.listener = null }
        }

        override fun ensure(info: SessionInfo): java.util.concurrent.CompletionStage<Unit> = CompletableFuture.completedFuture(Unit)
        override fun holds(sessionId: String, requestId: String): java.util.concurrent.CompletionStage<Boolean> {
            holdsFailure?.let { return CompletableFuture.failedFuture(it) }
            val deliveryId = promptedId(requestId)
            return CompletableFuture.completedFuture(holdsCheck?.invoke(deliveryId) ?: (deliveryId in deliveries))
        }
        override fun promptedId(requestId: String): String = "dsh-superagent:test:" + requestId
        override fun removePending(sessionId: String, messageId: String): java.util.concurrent.CompletionStage<Unit> = CompletableFuture.completedFuture(Unit)
        override fun exists(sessionId: String): Boolean = existsResult
        override fun running(sessionId: String): Boolean = runningResult
        override fun cancel(sessionId: String, keepInbox: Boolean) {}
        override fun whenIdle(sessionId: String): java.util.concurrent.CompletionStage<Unit> = CompletableFuture.completedFuture(Unit)
        override fun lastAssistantText(sessionId: String): String = ""
        override fun resume(sessionId: String): java.util.concurrent.CompletionStage<Unit> {
            resumes += sessionId
            resumeFailure?.let { return CompletableFuture.failedFuture(it) }
            return CompletableFuture.completedFuture(Unit)
        }
    }

    internal inner class Fixture(val name: String, authorized: Boolean = true, writable: Boolean = true,
                                directories: List<AgentDirectory>? = null,
        private val nativeTools: (CompanyToolCatalog, CancelSignal, com.mindtravel.reduction.runtime.api.host.ToolTask?) -> Unit = { _, _, _ -> },
        val gateway: Gateway = Gateway(), conversationDiagnostics: Boolean = false) : AutoCloseable {
        val data = folder.newFolder(name)
        val config = File(data, "config").apply { mkdirs() }
        val user = File(data, "user").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val diagnosticLog = DiagnosticLog(File(data, "diagnostics"), "beta-dispatch", freeSpace = { Long.MAX_VALUE })
        val history = HistoryRepository(store, File(data, "context")) { diagnosticLog.takeIf { conversationDiagnostics } }
        val cards = CardRepository(store, File(data, "card-cache"))
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val announcements = CopyOnWriteArrayList<Pair<String, String>>()
        val beta = DesktopBetaWorkspace(data)
        /** Every request the host sent the fake execution layer. */
        val captured = CopyOnWriteArrayList<JSONObject>()
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        private val settingsGateway = TestSettingsGateway(AppSettings(
            agentDirectories = directories ?: if (authorized)
                listOf(AgentDirectory(user.path, access = if (writable) WorkspacePermission.WRITE else WorkspacePermission.READ, projectId = "demo")) else emptyList(),
            roleModels = RoleModels(profile, profile, profile)))
        var settings: AppSettings
            get() = settingsGateway.settings
            set(value) { settingsGateway.settings = value }
        private val emitter = TestEventSink()
        private val speech = TestSpeechController()
        val memos = com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore(store)
        private val memoTool = com.mindtravel.reduction.plugin.standard.tasks.tools.MemoTool(memos, TestEventSink())
        lateinit var conversation: Conversation
        private lateinit var host: BetaConversationHost
        private lateinit var owner: DesktopSuperAgent
        private lateinit var harness: DesktopTaskHarnessHolder

        init {
            host = BetaConversationHost({ conversation })
            owner = DesktopSuperAgent(
                authority = DesktopHostAuthority({ settings }, Any(), TestDesktopPeerAuthority()),
                conversations = DesktopHostConversations(gateway, host.relay),
                storage = DesktopHostStorage(data, config, store, cards, desktopPublicPrivacy(),
                    CardSources(File(config, "mounts.json"))),
                diagnostics = DesktopHostDiagnostics(diagnosticLog, {}),
                execution = DesktopHostExecution(platform(user, captured)),
                tools = DesktopHostTools(nativeTools, memoTool = memoTool),
            )
            harness = DesktopTaskHarnessHolder(owner)
            val engine = host.engine {
                val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
                host.relay.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime)
                BetaConversationRuntime(runtime.masterId, runtime.sessions, runtime,
                    workspaces = owner.masterWorkspaces())
            }
            val chat = ChatController(
                settingsGateway, engine,
                capabilities = { _, _, _, _, _ -> AssistantTurnCapabilities() },
                speech = speech, say = {}, emitter = emitter, scope = scope)
            conversation = Conversation(settingsGateway, history, cards,
                com.mindtravel.reduction.plugin.skill.PromptPack, chat, emitter, { "2026-12-10" }).also {
                it.onWorkspaceDelivery = { id, text -> announcements += id to text }
            }
        }

        fun runtime(): WorkspaceRuntime = owner.runtimeFor(DesktopBetaWorkspace.ID)

        fun awaitReady() { runtime().ready.get(10, TimeUnit.SECONDS) }

        fun origin(messageId: String) = DispatchOrigin(messageId, System.currentTimeMillis(),
            libraryId = store.libraryId.value, conversationId = ASSISTANT_MAIN_CONVERSATION)

        fun engineWith(sessions: WorkerSessions): BetaConversationEngine {
            val relay = BetaConversationRelay(conversation = { error("no conversation in this delivery test") })
            return BetaConversationEngine(relay = relay) {
                val runtime = runtime()
                relay.attach(runtime.masterId, sessions, runtime.inbox, runtime.lifetime)
                BetaConversationRuntime(runtime.masterId, sessions, runtime, workspaces = owner.masterWorkspaces())
            }
        }

        fun storedEntries(): List<HistoryRepository.Entry> {
            var entries: List<HistoryRepository.Entry> = emptyList()
            HistoryRepository(store, File(data, "context-reopen")) { null }.load { entries = it.entries }
            return entries
        }

        fun agentConfiguration() = owner.agentConfiguration()
        fun saveRoleModels(request: JSONObject) = owner.saveRoleModels(request)

        fun setPrepare(command: String) {
            val runtime = runtime()
            runtime.command {
                val settings = runtime.store.settings()
                runtime.store.saveSettings(settings.copy(executor = settings.executor.copy(prepare = command)))
            }.join()
        }

        fun submit(text: String) { assertTrue("message was not accepted", conversation.submit(text)) }

        fun submitAttachment(text: String, name: String, body: String) {
            val pictures = JSONArray().put(JSONObject().put("name", name)
                .put("mediaType", "text/markdown").put("text", body)).toString()
            assertTrue("message with attachment was not accepted", conversation.submitWithPictures(text, pictures))
        }

        fun await(what: String, timeoutMs: Long = 20_000, check: () -> Boolean) {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (System.nanoTime() < deadline) {
                if (check()) return
                Thread.sleep(25)
            }
            throw AssertionError("Timed out waiting for $what")
        }

        fun rows(): List<JSONObject> = JSONArray(conversation.historyJson()).let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it) }
        }

        fun resultRows(): List<JSONObject> = rows().filter { it.getString("id").startsWith("workspace-result-") }

        fun assistantRows(): List<JSONObject> = rows().filter { it.getString("role") == "assistant" }

        fun tickets() = runtime().store.tickets.list()
        fun taskView(action: String, args: JSONObject) = owner.taskView(action, args, false)
        fun taskRows() = owner.read(DesktopBetaWorkspace.ID, null, 0L).getJSONArray("tickets")

        fun change(id: String, action: String) =
            owner.change(DesktopBetaWorkspace.ID, id, action, null, null)

        /** Every tool result the master turn received, so a refusal reason can be read. */
        fun masterToolResults(): List<String> {
            val runtime = runtime()
            return runtime.inbox.messages(runtime.masterId, SessionBox.history).map { it.message() }
                .filter { it.optString("role") == "tool" }.map { it.optString("content") }
        }

        /** What the host recorded for this ticket; null means no row was written. */
        fun workspaceNames(ticketId: String): List<String>? = owner.ticketWorkspaceNames(ticketId)
        fun declaredFormats(ticketId: String): List<String> = runtime().store.ticketDeliverables(ticketId)

        /** A card the worker may attach to, created in the same library the worker writes. */
        fun createCard(title: String): String = cards.create(title, "<p>fixture</p>").value

        /** The attachment names on a card, so a test can see whether an attach really happened. */
        fun attachmentNames(title: String): List<String> = cards.listAttachments(title).map { it.filename }

        /** The shell command requests the host sent the fake execution layer (not authorization). */
        fun shellRequests(): List<JSONObject> = captured.filter {
            it.optString("op") == "execute" && (it.optJSONArray("mounts")?.length() ?: 0) >= 2
        }

        /** The mount for the ticket's primary workspace (its real cwd) in the unified request. */
        fun primaryMount(request: JSONObject): JSONObject {
            val mounts = request.getJSONArray("mounts")
            return (0 until mounts.length()).map { mounts.getJSONObject(it) }
                .first { File(it.getString("path")).canonicalFile == File(request.getString("cwd")).canonicalFile }
        }

        fun mountFor(request: JSONObject, folder: File): JSONObject? {
            val mounts = request.getJSONArray("mounts")
            return (0 until mounts.length()).map { mounts.getJSONObject(it) }
                .firstOrNull { File(it.getString("source")).canonicalFile == folder.canonicalFile }
        }

        fun fixtureWaitForShell(timeoutMs: Long = 20_000): JSONObject {
            await("a shell request", timeoutMs) { shellRequests().isNotEmpty() }
            return shellRequests().last()
        }

        override fun close() {
            runCatching { gateway.workerGate.countDown() }
            runCatching { owner.close() }
            runCatching { scope.cancel() }
        }
    }

    internal class DesktopTaskHarnessHolder(val value: com.mindtravel.reduction.app.desktopcommon.host.TaskHarness)

    internal fun fixture(name: String, authorized: Boolean = true, writable: Boolean = true,
                        directories: List<AgentDirectory>? = null,
                        nativeTools: (CompanyToolCatalog, CancelSignal, com.mindtravel.reduction.runtime.api.host.ToolTask?) -> Unit = { _, _, _ -> },
                        gateway: Gateway = Gateway(), conversationDiagnostics: Boolean = false): Fixture =
        Fixture(name, authorized, writable, directories, nativeTools, gateway, conversationDiagnostics)

    private val shellPolicy = TestWorkspaceFilePolicy()

    /** Materialises the ticket's frozen chat attachments through the same shell-input path the worker uses. */
    private fun materialiseWorkerInputs(h: Fixture, ticketId: String, destination: File) {
        val runtime = h.runtime()
        val ticket = requireNotNull(runtime.store.tickets.get(ticketId))
        val attachments = JSONArray()
        for (triggerId in (ticket.origin.triggerIds + ticket.inputs.mapNotNull { it.triggerId }).distinct()) {
            val frozen = runtime.store.get("native-material:$triggerId") as? JSONObject ?: continue
            val rows = frozen.optJSONArray("chatAttachments") ?: continue
            for (index in 0 until rows.length()) attachments.put(rows.getJSONObject(index))
        }
        val objects = File(runtime.config.stateDirectory, "originals")
        val material = JSONObject().put("chatAttachments", attachments)
        WorkspaceShellInputs(h.user, shellPolicy, TaskOriginals(objects, objects), material)
            .copyTo(destination.toPath(), shellPolicy::requireBinding)
    }

    private fun triggerOf(h: Fixture, messageId: String): String =
        AssistantIngress.triggerId(AssistantMessageRef(h.store.libraryId.value, ASSISTANT_MAIN_CONVERSATION, messageId))

    private fun acceptDecision(prompt: JSONObject, title: String): String =
        JSONObject().put("decisions", JSONArray().put(JSONObject().put("kind", "accept")
            .put("trigger_id", prompt.getString("trigger_id"))
            .put("title", title).put("acknowledgement", "先给你一份清单。"))).toString()

    private fun routeStopDecision(prompt: JSONObject, ticketId: String): String =
        JSONObject().put("decisions", JSONArray().put(JSONObject().put("kind", "stop")
            .put("trigger_id", prompt.getString("trigger_id")).put("ticket_id", ticketId)
            .put("reason", "用户要求停止"))).toString()

    private fun attachDecision(prompt: JSONObject, ticketId: String): String =
        JSONObject().put("decisions", JSONArray().put(JSONObject().put("kind", "attach")
            .put("trigger_id", prompt.getString("trigger_id")).put("ticket_id", ticketId))).toString()

    private fun openTicketId(prompt: JSONObject, title: String): String {
        val rows = prompt.getJSONArray("open_tickets")
        return (0 until rows.length()).map { rows.getJSONObject(it) }
            .first { it.getString("title") == title }.getString("ticket_id")
    }

    @Test fun roleModelSaveReadsBackAndRollsBackOnTheSecondRoleFailure() {
        fixture("role-models").use { h ->
            h.runtime()
            val configuration = h.agentConfiguration()
            val workspace = configuration.getJSONObject("workspace")
            fun request(roles: JSONObject, workerSelection: JSONObject?) = JSONObject()
                .put("project", workspace.getString("project"))
                .put("workspaceId", workspace.getString("workspaceId"))
                .put("workspaceBinding", workspace.getString("workspaceBinding"))
                .put("changes", JSONObject()
                    .put("assistant", JSONObject().put("revision", roles.getJSONObject("assistant").getLong("revision"))
                        .put("selection", JSONObject().put("provider", "deepseek").put("model", "main")))
                    .put("worker", JSONObject().put("revision", roles.getJSONObject("worker").getLong("revision"))
                        .put("selection", workerSelection ?: JSONObject.NULL)))
            val failure = runCatching {
                h.saveRoleModels(request(configuration.getJSONObject("roles"),
                    JSONObject().put("provider", "absent").put("model", "none")))
            }
            assertTrue(failure.isFailure)
            assertNull("first role change must roll back", h.runtime().store.settings().eval.model)
            val saved = h.saveRoleModels(request(h.agentConfiguration().getJSONObject("roles"), null))
            val assistant = saved.getJSONObject("roles").getJSONObject("assistant")
            assertTrue(saved.getJSONObject("roleSettings").getJSONObject("assistant").getBoolean("override"))
            assertEquals("deepseek", assistant.getString("provider"))
            assertEquals("main", assistant.getString("model"))
            assertTrue(assistant.getBoolean("configured"))
            assertFalse(saved.getJSONObject("roleSettings").getJSONObject("worker").getBoolean("override"))
        }
    }

    @Test fun attachmentOnBetaMessageReachesWorkerInputs() {
        fixture("attachment").use { h ->
            val body = "随消息附上的调研要求：请按本文件完成调研。"
            h.submitAttachment("按附件完成调研产生报告", "brief.md", body)
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            val messageId = h.rows().first { it.getString("role") == "user" }.getString("id")
            val triggerId = triggerOf(h, messageId)
            val trigger = requireNotNull(h.runtime().store.triggers.get(triggerId))
            val manifest = trigger.meta["attachments"] as List<*>
            assertEquals(1, manifest.size)
            assertEquals("brief.md", (manifest.single() as Map<*, *>)["name"])

            val prompt = h.gateway.masterMessages.map(::JSONObject)
                .first { it.optString("trigger_id") == triggerId }
            assertEquals("brief.md", prompt.getJSONArray("attachments").getString(0))

            h.await("frozen worker material") { h.runtime().store.get("native-material:$triggerId") != null }
            val destination = folder.newFolder("worker-input-attachment")
            materialiseWorkerInputs(h, ticket.id, destination)
            assertTrue("worker input directory did not receive the attachment",
                destination.walkTopDown().filter { it.isFile }.any { it.readBytes().contentEquals(body.toByteArray()) })
        }
    }

    @Test fun followUpAttachmentReachesTheAttachedTicketOnly() {
        fixture("followup-attachment").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }

            h.gateway.scriptedTurn = { prompt ->
                if (prompt.optString("text").startsWith("再按这个附件整理"))
                    MasterTurn(attachDecision(prompt, ticket.id), "已追加。", "已追加。")
                else null
            }
            val body = "后续补充：按这份附件继续。"
            h.submitAttachment("再按这个附件整理", "followup.md", body)
            val followUpMessage = h.rows().last { it.getString("role") == "user" }.getString("id")
            val followUpTrigger = triggerOf(h, followUpMessage)
            h.await("follow-up attached to the live ticket") {
                h.runtime().store.tickets.get(ticket.id)?.inputs?.any { it.triggerId == followUpTrigger } == true
            }
            h.await("master saw the follow-up") {
                h.gateway.masterMessages.any { JSONObject(it).optString("trigger_id") == followUpTrigger }
            }
            h.await("follow-up answer saved") {
                h.assistantRows().any { it.getString("content").contains("已追加") }
            }
            assertEquals(1, h.tickets().size)

            val trigger = requireNotNull(h.runtime().store.triggers.get(followUpTrigger))
            val manifest = trigger.meta["attachments"] as List<*>
            assertEquals("followup.md", (manifest.single() as Map<*, *>)["name"])
            val prompt = h.gateway.masterMessages.map(::JSONObject)
                .first { it.optString("trigger_id") == followUpTrigger }
            assertTrue("the prompt must list the ticket the master may attach to",
                prompt.has("open_tickets") && prompt.getJSONArray("open_tickets").length() == 1)
            assertEquals(ticket.id, prompt.getJSONArray("open_tickets").getJSONObject(0).getString("ticket_id"))
            assertEquals("followup.md", prompt.getJSONArray("attachments").getString(0))
        }
    }

    @Test fun followUpAttachesToTheNamedTicketWithoutStopOrRedispatch() {
        fixture("followup-updated").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }

            h.gateway.scriptedTurn = { prompt ->
                if (prompt.optString("text").startsWith("派吧，放到这"))
                    MasterTurn(attachDecision(prompt, ticket.id), "已更新到工单《整理卡片》。", "已更新。")
                else null
            }
            val body = "截图里的位置是新的范围。"
            h.submitAttachment("派吧，放到这", "shot.md", body)
            val followUpMessage = h.rows().last { it.getString("role") == "user" }.getString("id")
            val followUpTrigger = triggerOf(h, followUpMessage)
            h.await("master saw the follow-up") {
                h.gateway.masterMessages.any { JSONObject(it).optString("trigger_id") == followUpTrigger }
            }
            val prompt = h.gateway.masterMessages.map(::JSONObject)
                .first { it.optString("trigger_id") == followUpTrigger }
            assertTrue("the master must see the user's own words first",
                prompt.getString("text").startsWith("派吧，放到这"))
            assertTrue("the master must see the ticket it may attach to",
                prompt.has("open_tickets") && prompt.getJSONArray("open_tickets").length() == 1)
            val openTicket = prompt.getJSONArray("open_tickets").getJSONObject(0)
            assertEquals(ticket.id, openTicket.getString("ticket_id"))
            assertEquals("整理卡片", openTicket.getString("title"))
            assertTrue("the ticket state must be readable", openTicket.getString("state").isNotBlank())
            assertTrue("the ticket start time must be readable", openTicket.getString("started_at").isNotBlank())
            assertEquals("shot.md", prompt.getJSONArray("attachments").getString(0))

            h.await("follow-up answer saved") {
                h.assistantRows().any { it.getString("content").contains("已更新到工单《整理卡片》") }
            }
            assertEquals("a follow-up must not create a second ticket", 1, h.tickets().size)
            assertNull("a follow-up must not stop the ticket", h.runtime().store.tickets.get(ticket.id)?.ended)
            assertTrue("the worker must receive the user's own words as a ticket input",
                h.runtime().store.tickets.get(ticket.id)?.inputs?.any { it.kind == "trigger" && it.triggerId == followUpTrigger } == true)
            h.await("frozen follow-up attachment") {
                h.runtime().store.get("native-material:$followUpTrigger") != null
            }
            val destination = folder.newFolder("followup-updated-inputs")
            materialiseWorkerInputs(h, ticket.id, destination)
            assertTrue("the worker input directory did not receive the follow-up attachment",
                destination.walkTopDown().filter { it.isFile }.any { it.readBytes().contentEquals(body.toByteArray()) })
        }
    }

    @Test fun imageOnBetaMessageReachesTheMasterAndTheWorker() {
        fixture("image").use { h ->
            val bytes = "fixture-png-bytes".toByteArray()
            val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
            val pictures = JSONArray().put(JSONObject().put("name", "shot.png")
                .put("mediaType", "image/png").put("base64", encoded)).toString()
            assertTrue("message with an image was not accepted", h.conversation.submitWithPictures("按这张图整理", pictures))
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("master request") { h.gateway.masterImages.isNotEmpty() }
            val image = h.gateway.masterImages.last().single()
            assertEquals("shot.png", image.name)
            assertEquals("image/png", image.mediaType)
            assertEquals(encoded, image.base64)

            val messageId = h.rows().first { it.getString("role") == "user" }.getString("id")
            val triggerId = triggerOf(h, messageId)
            val prompt = h.gateway.masterMessages.map(::JSONObject)
                .first { it.optString("trigger_id") == triggerId }
            assertEquals("shot.png", prompt.getJSONArray("attachments").getString(0))

            h.await("frozen worker image") { h.runtime().store.get("native-material:$triggerId") != null }
            val destination = folder.newFolder("worker-input-image")
            materialiseWorkerInputs(h, ticket.id, destination)
            assertTrue("the worker input directory did not receive the image",
                destination.walkTopDown().filter { it.isFile }.any { it.readBytes().contentEquals(bytes) })
        }
    }

    /**
     * docs/plugin/harness/ticket-workspace.md TW01/TW05: accepting with a primary workspace stores
     * its name, and the worker's first shell call lands in that folder; the other named workspace
     * appears under /workspace-also/<name>.
     */
    @Test fun tw01AcceptStoresThePrimaryWorkspaceAndTheWorkerLandsInIt() {
        val lab = folder.newFolder("lab").canonicalFile
        val papers = folder.newFolder("papers").canonicalFile
        fixture("tw01", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab", "papers")
            h.gateway.workerCallsFirst = "shell" to JSONObject().put("command", "ls").toString()
            h.gateway.workerGate.countDown()
            h.submit("汇总实验室和论文里的资料")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            assertEquals(listOf("lab", "papers"), h.workspaceNames(ticket.id))

            val request = h.fixtureWaitForShell()
            assertEquals(lab.path, File(h.primaryMount(request).getString("source")).canonicalFile.path)
            val papersMount = requireNotNull(h.mountFor(request, papers))
            assertEquals(papers.path, File(papersMount.getString("source")).canonicalFile.path)
            assertTrue("the ticket's other workspace is writable", papersMount.getBoolean("writable"))
        }
    }

    /** A worker profile with two API models, so a ticket can be given either; the first is the default. */
    private fun twoExecutors(h: Fixture, default: String = "deepseek") {
        val apis = mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", "main", "fixture-key"),
            "opencode-go" to ModelApi("https://fixture.invalid/v1", "kimi", "fixture-key"))
        h.settings = h.settings.copy(roleModels = RoleModels(h.profile, h.profile, RoleModelProfile(default, apis)))
    }

    /** A ready report leaves the ticket for the person; a progress report keeps it with its worker. */
    private val progress = JSONObject().put("state", "progress").put("summary", "做了一半。")

    @Test fun ex01ATicketWithoutANamedExecutorRunsOnTheDefaultAndKeepsIt() {
        fixture("ex01").use { h ->
            twoExecutors(h)
            h.gateway.workerReport = progress
            h.gateway.workerGate.countDown()
            h.submit("整理卡片")
            h.await("the worker ran") { h.gateway.workerModels.isNotEmpty() }
            val ticket = h.tickets().single()
            assertEquals("deepseek/main", h.gateway.workerModels.first())
            assertEquals(RoleModel("deepseek", "main"), h.runtime().store.ticketExecutor(ticket.id))
            // The dispatch tool offers the executors by id; the main session has no tool on sessions.
            assertTrue("executor" in h.gateway.routeFields)
            assertTrue(h.gateway.masterTools.none { "agent_sessions" in it })
        }
    }

    @Test fun ex02ANamedExecutorDoesTheTicketAndAnUnknownOneIsRefused() {
        fixture("ex02").use { h ->
            twoExecutors(h)
            h.gateway.acceptExecutor = "opencode-go/kimi"
            h.gateway.workerReport = progress
            h.gateway.workerGate.countDown()
            h.submit("让 kimi 整理卡片")
            h.await("the worker ran") { h.gateway.workerModels.isNotEmpty() }
            assertEquals("opencode-go/kimi", h.gateway.workerModels.first())
            assertEquals(RoleModel("opencode-go", "kimi"), h.runtime().store.ticketExecutor(h.tickets().single().id))
            h.gateway.acceptExecutor = "nobody/none"
            h.submit("让不存在的助手做")
            h.await("the refusal") { h.masterToolResults().any { "没有这个执行者" in it } }
            assertEquals(1, h.tickets().size)
        }
    }

    @Test fun ex03ASettingsChangeNeverMovesATicketAndAnOldTicketIsFixedOnItsFirstRun() {
        val lab = folder.newFolder("ex03-lab").canonicalFile
        fixture("ex03", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            twoExecutors(h)
            h.gateway.acceptWorkspaces = listOf("lab")
            h.gateway.workerReport = progress
            h.gateway.workerGate.countDown()
            h.submit("整理卡片")
            h.await("the first round") { h.gateway.workerModels.size == 1 && h.tickets().single().let { !h.runtime().sessions.running("worker-" + it.id) } }
            val id = h.tickets().single().id
            // Both the global default and the workspace's default change; the ticket keeps its executor.
            twoExecutors(h, default = "opencode-go")
            h.settings = h.settings.copy(agentDirectories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE,
                projectId = "lab", executor = "opencode-go/kimi")))
            h.runtime().changeTicket(id, "note", "继续").join()
            h.await("the second round") { h.gateway.workerModels.size == 2 }
            assertEquals(listOf("deepseek/main", "deepseek/main"), h.gateway.workerModels.toList())
            // A ticket from before this release has no executor: its next run fixes the one the settings name then.
            h.await("the second round ended") { !h.runtime().sessions.running("worker-$id") }
            h.runtime().store.delete("ticket-executor:$id")
            h.settings = h.settings.copy(agentDirectories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab")))
            h.runtime().changeTicket(id, "note", "再继续").join()
            h.await("the third round") { h.gateway.workerModels.size == 3 }
            assertEquals("opencode-go/kimi", h.gateway.workerModels.last())
            assertEquals(RoleModel("opencode-go", "kimi"), h.runtime().store.ticketExecutor(id))
        }
    }

    @Test fun ex04TheNamedExecutorWinsOverTheWorkspaceDefaultWhichWinsOverTheSettings() {
        val lab = folder.newFolder("ex04-lab").canonicalFile
        fixture("ex04", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab",
            executor = "opencode-go/kimi"))).use { h ->
            twoExecutors(h)
            h.gateway.workerReport = progress
            h.gateway.workerGate.countDown()
            h.submit("没有工作区的事")
            h.await("one ticket") { h.tickets().size == 1 }
            h.gateway.acceptWorkspaces = listOf("lab")
            h.submit("在 lab 里整理")
            h.await("two tickets") { h.tickets().size == 2 }
            h.gateway.acceptExecutor = "deepseek/main"
            h.submit("在 lab 里整理，用 deepseek")
            h.await("three tickets") { h.tickets().size == 3 }
            val executors = h.tickets().sortedBy { it.createdAt }.map { h.runtime().store.ticketExecutor(it.id) }
            assertEquals(listOf(RoleModel("deepseek", "main"), RoleModel("opencode-go", "kimi"), RoleModel("deepseek", "main")), executors)
        }
    }

    @Test fun ex05HandingOverStopsTheRunningSessionAndTheNextOneStartsWithTheHandover() {
        fixture("ex05").use { h ->
            twoExecutors(h)
            h.gateway.workerHoldMillis = 20_000
            h.gateway.workerReport = progress
            h.submit("整理卡片")
            h.await("the first worker request") { h.gateway.workerModels.size == 1 }
            val id = h.tickets().single().id
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                h.taskView("reassign", JSONObject().put("project", DesktopBetaWorkspace.ID).put("id", id).put("executor", "nobody/none"))
            }
            h.taskView("reassign", JSONObject().put("project", DesktopBetaWorkspace.ID).put("id", id).put("executor", "opencode-go/kimi"))
            assertEquals("the running session ended", 1, h.gateway.workerCancelled.get())
            h.gateway.workerGate.countDown()
            h.await("the new executor's request") { h.gateway.workerModels.size == 2 }
            assertEquals(listOf("deepseek/main", "opencode-go/kimi"), h.gateway.workerModels.toList())
            val handed = h.gateway.workerRequests.last()
            assertTrue(handed, handed.contains("handed this ticket to you"))
            assertTrue("the earlier work comes along", handed.contains("整理卡片"))
            assertEquals(RoleModel("opencode-go", "kimi"), h.runtime().store.ticketExecutor(id))
            // The person's sessions can only be looked at from here.
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
                h.taskView("agent-sessions", JSONObject().put("action", "send").put("id", "orca/x").put("text", "你好"))
            }
            val listed = h.taskView("agent-sessions", JSONObject().put("action", "list")) as JSONObject
            val ids = listed.getJSONArray("executors").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }
            assertEquals(listOf("deepseek/main", "opencode-go/kimi"), ids)
        }
    }

    /** The master is told which workspaces it may name, with their writable flag and no path. */
    @Test fun theMasterSeesEveryWorkspaceNameAndWritableFlag() {
        val lab = folder.newFolder("master-lab").canonicalFile
        val papers = folder.newFolder("master-papers").canonicalFile
        fixture("master-workspaces", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.READ, projectId = "papers"))).use { h ->
            h.submit("汇总资料")
            h.await("the master ran") { h.gateway.masterMessages.isNotEmpty() }
            val prompt = h.gateway.masterMessages.map(::JSONObject).first { it.has("workspaces") }
            val rows = prompt.getJSONArray("workspaces")
            assertEquals(listOf("lab", "papers"),
                (0 until rows.length()).map { rows.getJSONObject(it).getString("name") })
            assertEquals(listOf(true, false),
                (0 until rows.length()).map { rows.getJSONObject(it).getBoolean("writable") })
            assertFalse("the master must not receive workspace paths", prompt.toString().contains(lab.path))
        }
    }

    /** The master reads a named workspace through the same `read` the worker uses. */
    @Test fun theMasterReadsAFileInAnAuthorizedWorkspaceByName() {
        val lab = folder.newFolder("master-read-lab").canonicalFile
        File(lab, "hello.md").writeText("master-read-sentinel")
        fixture("master-read", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.masterCallsFirst = "read" to
                JSONObject().put("ref", "workspace/source/path/lab/hello.md").toString()
            h.submit("读一下实验室的文件")
            h.await("the master read a file") { h.masterToolResults().any { it.contains("master-read-sentinel") } }
            val result = h.masterToolResults().first { it.contains("master-read-sentinel") }
            assertFalse("the master must not receive the disk path: $result", result.contains(lab.path))
        }
    }

    /** The root reference lists the person's workspace names and no disk path. */
    @Test fun theMasterListsWorkspaceNamesAtTheRoot() {
        val lab = folder.newFolder("master-root-lab").canonicalFile
        val papers = folder.newFolder("master-root-papers").canonicalFile
        File(lab, "lab.md").writeText("lab")
        File(papers, "papers.md").writeText("papers")
        fixture("master-root", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.gateway.masterCallsFirst = "read" to JSONObject().put("ref", "workspace/source").toString()
            h.submit("有哪些工作区")
            h.await("the master listed the workspace names") {
                h.masterToolResults().any { it.contains("\"name\":\"lab\"") && it.contains("\"name\":\"papers\"") }
            }
            val result = h.masterToolResults().first { it.contains("\"name\":\"lab\"") }
            assertFalse("the root listing exposed a disk path: $result", result.contains(lab.path))
            assertTrue("the root listing did not page itself: $result", result.contains("\"kind\":\"directory\""))
        }
    }

    /** A folder the person did not authorize is not addressable by name. */
    @Test fun theMasterCannotReadAnUnauthorizedFolder() {
        val lab = folder.newFolder("master-secret-lab").canonicalFile
        File(lab, "hello.md").writeText("authorized-sentinel")
        val secret = folder.newFolder("master-secret-outside").canonicalFile
        File(secret, "secret.md").writeText("outside-sentinel")
        fixture("master-secret", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.masterCallsFirst = "read" to
                JSONObject().put("ref", "workspace/source/path/secret/secret.md").toString()
            h.submit("读一下 secret 文件夹")
            h.await("the master received the refusal") {
                h.masterToolResults().any { it.contains("不存在或未授权") }
            }
            assertTrue(h.masterToolResults().none { it.contains("outside-sentinel") })
        }
    }

    /** Private folders and credential-shaped files stay hidden inside an authorized workspace. */
    @Test fun theMasterCannotReadPrivateFilesInsideAWorkspace() {
        val lab = folder.newFolder("master-private-lab").canonicalFile
        File(lab, ".ssh").mkdirs()
        File(lab, ".ssh/id_rsa").writeText("private-key-sentinel")
        File(lab, "notes.md").writeText("notes-sentinel")
        fixture("master-private", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.masterCallsFirst = "read" to
                JSONObject().put("ref", "workspace/source/path/lab/.ssh/id_rsa").toString()
            h.submit("读一下实验室里的密钥")
            h.await("the master received the refusal") { h.masterToolResults().isNotEmpty() }
            assertTrue(h.masterToolResults().none { it.contains("private-key-sentinel") })
        }
    }

    /** A drive root is listed one page at a time; a nested folder is not walked. */
    @Test fun theMasterListsAnAuthorizedDriveRootInBoundedTime() {
        val drive = folder.newFolder("master-drive-root").canonicalFile
        repeat(45) { File(drive, "file-$it.txt").writeText("entry") }
        File(drive, "nested").mkdirs()
        File(drive, "nested/deep.txt").writeText("deep-sentinel")
        fixture("master-drive", directories = listOf(AgentDirectory(drive.path, WorkspacePermission.WRITE, projectId = "drive"))).use { h ->
            h.gateway.masterCallsFirst = "read" to
                JSONObject().put("ref", "workspace/source/path/drive").toString()
            val started = System.nanoTime()
            h.submit("列一下这个盘")
            h.await("the master listed the drive root", timeoutMs = 10_000) {
                h.masterToolResults().any { it.contains("file-0.txt") }
            }
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
            assertTrue("listing the drive root took ${elapsedMs}ms", elapsedMs < 5_000)
            val result = h.masterToolResults().first { it.contains("file-0.txt") }
            assertTrue("the first page must be bounded: $result", result.contains("\"nextOffset\""))
            assertFalse("listing must not walk a nested folder: $result", result.contains("deep-sentinel"))
        }
    }

    /**
     * The master's read-only groups carry the two read tools and still refuse every write group.
     * This is the same grant and the same decision function the real master session uses.
     */
    @Test fun writeToolsStayOutOfTheMasterByGroupNotByName() {
        fixture("master-write-groups").use { h ->
            h.submit("帮我整理卡片")
            h.await("master tools") { h.gateway.masterTools.isNotEmpty() }
            val offered = h.gateway.masterTools.first().toSet()
            assertTrue(offered.containsAll(setOf("read", "workspace_summary")))
            assertTrue("no write tool may be offered: $offered",
                offered.none { it in setOf("card", "shell", "todo", "job_kill", "subagent") })

            val known = setOf("harness.main.read", "card.read", "card.mutate", "workspace.read",
                "workspace.mutate", "harness.worker.mutate", "plugin.read", "plugin.mutate")
            val grant = TicketGrant.readOnly()
            for ((groupId, tool) in listOf(
                "workspace.mutate" to "shell",
                "card.mutate" to "card",
                "harness.worker.mutate" to "todo")) {
                val group = ToolGroup(groupId, if (groupId.startsWith("card")) CapabilityProvider.CARD
                    else if (groupId.startsWith("harness")) CapabilityProvider.HARNESS
                    else CapabilityProvider.WORKSPACE, CapabilityRisk.MUTATE, setOf(tool))
                val decision = ToolAuthorization.decide(grant, group, tool, known)
                assertEquals("$tool was not refused by its group: $decision", ToolDenial.GROUP_NOT_GRANTED,
                    (decision as ToolDecision.Denied).reason)
            }
        }
    }

    /** TW02/TW06: an accept without workspaces stores an empty list and the worker lands in its draft. */
    @Test fun tw02AcceptWithoutWorkspacesLeavesTheWorkerInItsDraft() {
        fixture("tw02").use { h ->
            h.gateway.workerCallsFirst = "shell" to JSONObject().put("command", "ls").toString()
            h.gateway.workerGate.countDown()
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            assertEquals(emptyList<String>(), h.workspaceNames(ticket.id))

            val request = h.fixtureWaitForShell()
            assertEquals(File(requireNotNull(ticket.execution).directory).canonicalFile.path,
                File(h.primaryMount(request).getString("source")).canonicalFile.path)
            val mounts = request.getJSONArray("mounts")
            assertEquals(2, mounts.length())
        }
    }

    /** TW03: an unknown workspace refuses that decision and no ticket is created. */
    @Test fun tw03UnknownWorkspaceRefusesTheDispatch() {
        fixture("tw03").use { h ->
            h.gateway.acceptWorkspaces = listOf("missing")
            h.submit("汇总不存在的文件夹")
            h.await("the master received the refusal") {
                h.masterToolResults().any { it.contains("工作区不存在或未授权：missing") }
            }
            assertTrue("a refused dispatch must not create a ticket", h.tickets().isEmpty())
        }
    }

    /** TW04: two authorized folders with the same name (here only by case) refuse the dispatch. */
    @Test fun tw04ConflictingWorkspaceNamesRefuseTheDispatch() {
        val first = folder.newFolder("conflict-a").canonicalFile
        val second = folder.newFolder("conflict-b").canonicalFile
        fixture("tw04", directories = listOf(
            AgentDirectory(first.path, WorkspacePermission.WRITE, projectId = "Lab"),
            AgentDirectory(second.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("Lab")
            h.submit("汇总实验室")
            h.await("the master received the conflict") {
                h.masterToolResults().any {
                    it.contains("工作区重名") && it.contains("Lab") && it.contains("lab")
                }
            }
            assertTrue("a conflicting dispatch must not create a ticket", h.tickets().isEmpty())
        }
    }

    /** TW07: a writable primary workspace is offered to the sandbox as writable. */
    @Test fun tw07ThePrimaryWorkspaceIsWritableWhenAuthorized() {
        val lab = folder.newFolder("tw07-lab").canonicalFile
        fixture("tw07", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            h.gateway.workerCallsFirst = "shell" to JSONObject().put("command", "ls").toString()
            h.gateway.workerGate.countDown()
            h.submit("在实验室里写一个清单")
            h.await("one ticket") { h.tickets().size == 1 }
            val request = h.fixtureWaitForShell()
            assertEquals(lab.path, File(h.primaryMount(request).getString("source")).canonicalFile.path)
            assertTrue(h.primaryMount(request).getBoolean("writable"))
        }
    }

    /** TW08: a read-only primary workspace is offered as read-only. */
    @Test fun tw08AReadOnlyPrimaryWorkspaceIsNotWritable() {
        val lab = folder.newFolder("tw08-lab").canonicalFile
        fixture("tw08", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.READ, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            h.gateway.workerCallsFirst = "shell" to JSONObject().put("command", "ls").toString()
            h.gateway.workerGate.countDown()
            h.submit("只读看看实验室")
            h.await("one ticket") { h.tickets().size == 1 }
            val request = h.fixtureWaitForShell()
            assertEquals(lab.path, File(h.primaryMount(request).getString("source")).canonicalFile.path)
            assertFalse(h.primaryMount(request).getBoolean("writable"))
        }
    }

    /** TW09: an authorized folder the ticket did not name is not mounted into its sandbox. */
    @Test fun tw09AnUnnamedAuthorizedFolderIsNotMounted() {
        val lab = folder.newFolder("tw09-lab").canonicalFile
        val papers = folder.newFolder("tw09-papers").canonicalFile
        fixture("tw09", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            h.gateway.workerCallsFirst = "shell" to JSONObject().put("command", "ls").toString()
            h.gateway.workerGate.countDown()
            h.submit("只看实验室")
            h.await("one ticket") { h.tickets().size == 1 }
            val request = h.fixtureWaitForShell()
            val mounts = request.optJSONArray("mounts")
            assertTrue("the unnamed workspace was mounted",
                mounts == null || (0 until mounts.length()).none { mounts.getJSONObject(it).getString("path").contains("papers") })
        }
    }

    /**
     * TW09 through the card tool: a file in a folder the ticket did not name cannot be attached, and
     * the failure says it is outside the ticket's read range.
     */
    @Test fun tw09CardAttachOfAnUnnamedWorkspaceIsRefused() {
        val lab = folder.newFolder("attach-lab").canonicalFile
        val papers = folder.newFolder("attach-papers").canonicalFile
        val other = File(papers, "other.md").apply { writeText("papers-only") }
        fixture("attach-denied", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.createCard("QA/Attach")
            h.gateway.acceptWorkspaces = listOf("lab")
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", "QA/Attach")
                .put("do", JSONObject().put("attach", other.path)).toString()
            h.gateway.workerGate.countDown()
            h.submit("只整理实验室")
            h.await("one ticket") { h.tickets().size == 1 }
            h.await("worker tool result") { h.gateway.workerToolResults.isNotEmpty() }
            val result = h.gateway.workerToolResults.first()
            assertTrue("the attach was not refused: $result", result.contains("超出本工作区"))
            assertTrue("a refused attach still changed the card: " + h.attachmentNames("QA/Attach"),
                h.attachmentNames("QA/Attach").isEmpty())
        }
    }

    /** TW09 through the read tool: a file only present in an unnamed workspace is not reachable. */
    @Test fun tw09ReadFromAnUnnamedWorkspaceIsNotReachable() {
        val lab = folder.newFolder("read-lab").canonicalFile
        val papers = folder.newFolder("read-papers").canonicalFile
        File(papers, "papers-only.md").writeText("papers-only-sentinel")
        fixture("read-denied", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            h.gateway.workerCallsFirst = "read" to JSONObject()
                .put("ref", "workspace/source/path/papers-only.md").toString()
            h.gateway.workerGate.countDown()
            h.submit("只读实验室")
            h.await("one ticket") { h.tickets().size == 1 }
            h.await("worker tool result") { h.gateway.workerToolResults.isNotEmpty() }
            val result = h.gateway.workerToolResults.first()
            assertFalse("the unnamed workspace's file was read: $result", result.contains("papers-only-sentinel"))
            assertTrue("the read did not report why: $result", result.contains("不可读") || result.contains("超出"))
        }
    }

    /** A ticket that names 甲 and 乙 can attach a file from each; both routes agree with the Shell. */
    @Test fun tw09ATicketThatNamesTwoWorkspacesAttachesAFileFromEach() {
        val lab = folder.newFolder("both-lab").canonicalFile
        val papers = folder.newFolder("both-papers").canonicalFile
        val labFile = File(lab, "lab.md").apply { writeText("lab bytes") }
        val papersFile = File(papers, "papers.md").apply { writeText("papers bytes") }
        for ((index, target) in listOf("QA/FromLab" to labFile, "QA/FromPapers" to papersFile).withIndex()) {
            fixture("both-$index", directories = listOf(
                AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
                AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
                h.createCard(target.first)
                h.gateway.acceptWorkspaces = listOf("lab", "papers")
                h.gateway.workerCallsFirst = "card" to JSONObject().put("card", target.first)
                    .put("do", JSONObject().put("attach", target.second.path)).toString()
                h.gateway.workerGate.countDown()
                h.submit("两个文件夹都要")
                h.await("one ticket") { h.tickets().size == 1 }
                h.await("worker tool result") { h.gateway.workerToolResults.isNotEmpty() }
                val result = h.gateway.workerToolResults.first()
                assertTrue("attach ${target.second.name} was refused: $result",
                    h.attachmentNames(target.first).contains(target.second.name))
            }
        }
    }

    /** TW06: an unplaced ticket's authorized folder is not reachable, but its draft is writable. */
    @Test fun tw06AnUnplacedTicketCannotAttachAnAuthorizedFile() {
        val lab = folder.newFolder("unplaced-lab").canonicalFile
        val file = File(lab, "notes.md").apply { writeText("authorized only") }
        fixture("unplaced-denied", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.createCard("QA/Unplaced")
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", "QA/Unplaced")
                .put("do", JSONObject().put("attach", file.path)).toString()
            h.gateway.workerGate.countDown()
            h.submit("整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            h.await("worker tool result") { h.gateway.workerToolResults.isNotEmpty() }
            val result = h.gateway.workerToolResults.first()
            assertTrue("the unplaced ticket reached an authorized folder: $result", result.contains("超出本工作区"))
            assertTrue(h.attachmentNames("QA/Unplaced").isEmpty())
        }
    }

    /** TW06: the draft belongs to the unplaced ticket and accepts an attach. */
    @Test fun tw06AnUnplacedTicketCanAttachItsOwnDraftFile() {
        fixture("unplaced-draft").use { h ->
            h.createCard("QA/Draft")
            h.submit("整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            val draft = File(requireNotNull(ticket.execution).directory).apply { mkdirs() }
            val file = File(draft, "draft.md").apply { writeText("draft bytes") }
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", "QA/Draft")
                .put("do", JSONObject().put("attach", file.path)).toString()
            h.gateway.workerGate.countDown()
            h.await("worker tool result") { h.gateway.workerToolResults.isNotEmpty() }
            val result = h.gateway.workerToolResults.first()
            assertTrue("the draft attach was refused: $result", h.attachmentNames("QA/Draft").contains("draft.md"))
        }
    }

    /** TW10: a workspace the master adds mid-run is reachable by the next attach. */
    @Test fun tw10AddingAWorkspaceMakesItsFileAttachable() {
        val lab = folder.newFolder("tw10-attach-lab").canonicalFile
        val papers = folder.newFolder("tw10-attach-papers").canonicalFile
        val file = File(papers, "added.md").apply { writeText("added bytes") }
        fixture("tw10-attach", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.createCard("QA/Added")
            h.gateway.acceptWorkspaces = emptyList()
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", "QA/Added")
                .put("do", JSONObject().put("attach", file.path)).toString()
            h.submit("先整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            assertEquals(emptyList<String>(), h.workspaceNames(ticket.id))
            h.gateway.followUpAddsWorkspaces = listOf("papers")
            h.submit("还要看论文文件夹")
            h.await("the ticket gained the workspace") { h.workspaceNames(ticket.id) == listOf("papers") }
            h.gateway.workerGate.countDown()
            h.await("worker tool result") { h.gateway.workerToolResults.isNotEmpty() }
            val result = h.gateway.workerToolResults.first()
            assertTrue("the added workspace's file was refused: $result",
                h.attachmentNames("QA/Added").contains("added.md"))
        }
    }

    /** TW11: revoking the ticket's workspace makes its file unattachable before the next call runs. */
    @Test fun tw11RevokingAWorkspaceMakesItsFileUnattachable() {
        val papers = folder.newFolder("tw11-attach-papers").canonicalFile
        val file = File(papers, "revoked.md").apply { writeText("revoked bytes") }
        fixture("tw11-attach", directories = listOf(AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.createCard("QA/Revoked")
            h.gateway.acceptWorkspaces = listOf("papers")
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", "QA/Revoked")
                .put("do", JSONObject().put("attach", file.path)).toString()
            h.submit("在论文里整理")
            h.await("one ticket") { h.tickets().size == 1 }
            h.settings = h.settings.copy(agentDirectories = emptyList())
            h.gateway.workerGate.countDown()
            // The attach must not reach the card. Depending on when the binding changed, the host
            // refuses at authorization (ending the turn) or returns a tool result that states why.
            Thread.sleep(1_000)
            assertFalse("a revoked workspace was still attached", h.attachmentNames("QA/Revoked").contains("revoked.md"))
            h.gateway.workerToolResults.firstOrNull()?.let { result ->
                assertTrue("the refusal did not explain the change: $result",
                    result.contains("工作区绑定已变化") || result.contains("超出本工作区") || result.contains("未授权"))
            }
        }
    }

    /** TW10: a follow-up note adds a workspace; the worker's next shell call sees it. */
    @Test fun tw10TheMasterAddsAWorkspaceAndTheNextCommandSeesIt() {
        val lab = folder.newFolder("tw10-lab").canonicalFile
        val papers = folder.newFolder("tw10-papers").canonicalFile
        fixture("tw10", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.gateway.acceptWorkspaces = emptyList()
            h.gateway.workerCallsFirst = "shell" to JSONObject().put("command", "ls").toString()
            h.submit("先整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            assertEquals(emptyList<String>(), h.workspaceNames(ticket.id))

            h.gateway.followUpAddsWorkspaces = listOf("papers")
            h.submit("还要看论文文件夹")
            h.await("the ticket gained the workspace") { h.workspaceNames(ticket.id) == listOf("papers") }

            h.gateway.workerGate.countDown()
            val request = h.fixtureWaitForShell()
            assertEquals(papers.path, File(h.primaryMount(request).getString("source")).canonicalFile.path)
        }
    }

    /** TW11: revoking the ticket's workspace authorization stops the next command before it starts. */
    @Test fun tw11RevokingTheWorkspaceStopsTheNextCommand() {
        val lab = folder.newFolder("tw11-lab").canonicalFile
        fixture("tw11", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            h.gateway.workerCallsFirst = "shell" to JSONObject().put("command", "ls").toString()
            h.submit("在实验室里整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            h.settings = h.settings.copy(agentDirectories = emptyList())
            h.gateway.workerGate.countDown()
            Thread.sleep(1_000)
            assertTrue("a revoked workspace must not reach the execution layer", h.shellRequests().isEmpty())
        }
    }

    /**
     * docs/plugin/harness/superagent-beta.md, "worker 通过 todo 工具写程序卡": a ticket's worker is
     * handed `todo`. The tool being in the catalog is not enough; the ticket's grant must let it run.
     */
    @Test fun aRealTicketsWorkerCanWriteATodo() {
        fixture("worker-todo").use { h ->
            h.gateway.workerCallsFirst = "todo" to JSONObject().put("action", "add").put("text", "交周报").toString()
            h.gateway.workerGate.countDown()
            h.submit("把交周报记进待办")
            h.await("the worker ran") { h.gateway.workerTools.isNotEmpty() }
            assertTrue("the worker was not offered todo: " + h.gateway.workerTools.first(), h.gateway.workerTools.first().contains("todo"))
            h.await("the worker called todo and went on") { h.gateway.workerRounds.get() >= 2 }
            val answer = h.gateway.workerToolResults.firstOrNull().orEmpty()
            assertFalse("the worker's todo was refused: $answer", answer.contains("未授权"))
            assertTrue("the to-do was not stored: $answer", h.memos.all().any { it.text == "交周报" })
        }
    }

    /** Coming with the role does not override the person's own denial for the workspace. */
    @Test fun aWorkspaceThatDeniesTodoStillKeepsItFromTheWorker() {
        fixture("worker-todo-denied").use { h ->
            File(h.config, "workflow").mkdirs()
            File(h.config, "workflow/workspaces.json").writeText(
                JSONObject().put(DesktopBetaWorkspace.ID, JSONObject().put("denyTools", JSONArray().put("todo"))).toString())
            com.mindtravel.reduction.runtime.permissions.WorkflowPolicy.useConfig(h.config)
            try {
                h.gateway.workerGate.countDown()
                h.submit("把交周报记进待办")
                h.await("the worker ran") { h.gateway.workerTools.isNotEmpty() }
                assertFalse("a denied tool was still offered", h.gateway.workerTools.first().contains("todo"))
            } finally {
                com.mindtravel.reduction.runtime.permissions.WorkflowPolicy.useConfig(folder.newFolder("bundled-policy"))
            }
        }
    }

    /** Upstream's worker prompt says to load the matching skill; the worker's group must allow it. */
    @Test fun aRealTicketsWorkerCanLoadASkill() {
        fixture("worker-skill").use { h ->
            h.gateway.workerCallsFirst = "skill" to JSONObject().put("name", "dsh-superagent-github").toString()
            h.gateway.workerGate.countDown()
            h.submit("帮我整理卡片")
            h.await("the worker ran") { h.gateway.workerTools.isNotEmpty() }
            assertTrue("the worker was not offered skill: " + h.gateway.workerTools.first(),
                h.gateway.workerTools.first().contains("skill"))
            h.await("the worker loaded the skill and went on") { h.gateway.workerRounds.get() >= 2 }
            val answer = h.gateway.workerToolResults.firstOrNull().orEmpty()
            assertFalse("the worker's skill was refused: $answer", answer.contains("未授权"))
            assertTrue("no skill content came back: $answer", answer.contains("dsh-superagent-github"))
        }
    }

    /** A workspace's own deny list beats the role's harness group, just as it does for todo. */
    @Test fun aWorkspaceThatDeniesSkillKeepsItFromTheWorker() {
        fixture("worker-skill-denied").use { h ->
            File(h.config, "workflow").mkdirs()
            File(h.config, "workflow/workspaces.json").writeText(
                JSONObject().put(DesktopBetaWorkspace.ID, JSONObject().put("denyTools", JSONArray().put("skill"))).toString())
            com.mindtravel.reduction.runtime.permissions.WorkflowPolicy.useConfig(h.config)
            try {
                h.gateway.workerGate.countDown()
                h.submit("帮我整理卡片")
                h.await("the worker ran") { h.gateway.workerTools.isNotEmpty() }
                assertFalse("a denied skill was still offered", h.gateway.workerTools.first().contains("skill"))
            } finally {
                com.mindtravel.reduction.runtime.permissions.WorkflowPolicy.useConfig(folder.newFolder("bundled-policy-skill"))
            }
        }
    }

    /** Upstream's worker prompt tells it to read with orchestrator_read; the ticket's grant must allow it. */
    @Test fun theWorkerCanReadItsOwnTicket() {
        fixture("worker-read").use { h ->
            h.gateway.workerReadsTicketFirst = true
            h.gateway.workerGate.countDown()
            h.submit("帮我整理卡片")
            h.await("the worker read and went on") { h.gateway.workerRounds.get() >= 2 }
            assertTrue(h.gateway.workerTools.first().contains("orchestrator_read"))
            val answer = h.gateway.workerToolResults.firstOrNull().orEmpty()
            assertFalse("the worker was refused its own ticket: $answer", answer.contains("未授权"))
            assertTrue("the read returned no ticket: $answer", answer.contains(h.tickets().single().id))
        }
    }

    /**
     * Baseline recorded before tools became groups: the master keeps its six dispatch/read tools
     * and gains the two read-only workspace tools its `workspace.read` group carries; the worker
     * keeps these twenty-two. card_files is not registered by any provider in this build, so it is
     * absent from both sides; orchestrator_ack is absent because desktop triggers have no reply
     * channel (the channel-bearing engine case keeps it in SuperAgentOrchestrationToolsTest).
     */
    @Test fun theMasterAndWorkerAreOfferedTheSameToolSetsAsBeforeGroups() {
        fixture("tool-groups-baseline").use { h ->
            h.gateway.workerGate.countDown()
            h.submit("帮我整理卡片")
            h.await("master tools") { h.gateway.masterTools.isNotEmpty() }
            h.await("worker tools") { h.gateway.workerTools.isNotEmpty() }
            assertEquals(
                setOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note",
                    "search_cards", "read_card", "submit_reply", "read", "workspace_summary", "open_settings"),
                h.gateway.masterTools.first().toSet())
            assertEquals(
                setOf(
                    "orchestrator_read", "orchestrator_thread_unrelated",
                    "orchestrator_thread_follow", "orchestrator_trigger_handback", "orchestrator_report",
                    "skill",
                    "job_list", "job_output", "job_kill", "subagent", "list_agents", "send_message", "interrupt_agent",
                    "read", "shell", "workspace_summary", "card", "search_cards", "read_card",
                    "arxiv_pdf", "alphaxiv_discover", "todo"),
                h.gateway.workerTools.first().toSet())
        }
    }

    /** A tool a provider registers in its own group needs no other registration to reach a worker. */
    @Test fun aToolRegisteredOnlyByItsProviderReachesTheWorker() {
        val fake = object : ChatTool {
            override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.PLUGIN)
            override val spec = ToolSpec("fake_group_tool", "Provider-only test tool", emptyList())
            override fun execute(argumentsJson: String) = "fake ok"
        }
        fixture("provider-only-tool", nativeTools = { catalog, _, _ ->
            catalog.registerHostedTool(fake, "fake", repeatable = true) { true }
        }).use { h ->
            h.gateway.workerCallsFirst = "fake_group_tool" to JSONObject().put("summary", "调用").toString()
            h.gateway.workerGate.countDown()
            h.submit("帮我整理卡片")
            h.await("worker tools") { h.gateway.workerTools.isNotEmpty() }
            assertTrue("the worker was not offered the provider's tool: " + h.gateway.workerTools.first(),
                h.gateway.workerTools.first().contains("fake_group_tool"))
            h.await("the fake tool ran") { h.gateway.workerRounds.get() >= 2 }
            val answer = h.gateway.workerToolResults.firstOrNull().orEmpty()
            assertFalse("a provider-registered tool was refused: $answer", answer.contains("未授权"))
            assertTrue("the fake tool was not called: $answer", answer.contains("fake ok"))
        }
    }

    @Test fun pureTextDispatchKeepsFrozenEvidenceAfterChatClearAndRestoresTheTask() {
        fixture("pure-text-restore").use { h ->
            h.gateway.workerReport = JSONObject().put("state", "blocked").put("summary", "等你确认。")
            h.gateway.workerGate.countDown()
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.await("worker blocked report") {
                h.runtime().store.tickets.get(ticket.id)?.assignments?.lastOrNull()?.report?.state == "blocked"
            }
            val messageId = h.rows().first { it.getString("role") == "user" }.getString("id")
            val triggerId = triggerOf(h, messageId)
            h.await("handoff material") { h.runtime().store.get("native-material:$triggerId") != null }
            val frozen = h.runtime().store.get("native-material:$triggerId") as JSONObject
            assertEquals(0, frozen.getJSONArray("chatAttachments").length())
            assertTrue(h.conversation.clear())
            assertNull(h.store.transaction { message(MessageId(messageId)) })
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "恢复后完成。")
                .put("deliverables", JSONArray())
            h.change(ticket.id, "retry")
            h.await("second assignment reported") {
                h.runtime().store.tickets.get(ticket.id)?.assignments?.size == 2
            }
            h.await("restored worker reported") {
                h.runtime().store.tickets.get(ticket.id)?.assignments?.lastOrNull()?.report?.state == "ready"
            }
            assertTrue("the restored worker reaches its model", h.gateway.workerRounds.get() >= 2)
        }
    }

    @Test fun messageWithoutAttachmentsIsUnchanged() {
        fixture("plain").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            val messageId = h.rows().first { it.getString("role") == "user" }.getString("id")
            val triggerId = triggerOf(h, messageId)
            val trigger = requireNotNull(h.runtime().store.triggers.get(triggerId))
            assertTrue((trigger.meta["attachments"] as List<*>).isEmpty())
            assertTrue("a message without pictures must not gain any", h.gateway.masterImages.all { it.isEmpty() })

            val prompt = h.gateway.masterMessages.map(::JSONObject)
                .first { it.optString("trigger_id") == triggerId }
            assertFalse(prompt.has("attachments"))

            val destination = folder.newFolder("worker-input-plain")
            materialiseWorkerInputs(h, ticket.id, destination)
            assertTrue("worker input directory should stay empty",
                destination.walkTopDown().none { it.isFile })
        }
    }

    @Test fun dispatchCreatesOneTicketWithoutEvaluation() {
        fixture("dispatch").use { h ->
            h.submit("帮我整理卡片")
            val runtime = h.runtime()
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            assertEquals("整理卡片", ticket.title)
            h.await("worker session") { runtime.sessions.exists(workerSessionId(ticket.id)) }

            val messageId = h.rows().first { it.getString("role") == "user" }.getString("id")
            val reference = AssistantMessageRef(h.store.libraryId.value, ASSISTANT_MAIN_CONVERSATION, messageId)
            val thread = threadKey(AssistantIngress.thread(reference))
            runtime.command { runtime.engine.evaluateDue() }.join()
            assertNull(runtime.store.threads.get(thread)?.evaluating)
            assertTrue(runtime.store.threads.get(thread)?.pending.orEmpty().isEmpty())


            assertEquals(setOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note",
                "search_cards", "read_card", "submit_reply", "read", "workspace_summary", "open_settings"),
                h.gateway.masterTools.single().toSet())
            assertEquals(betaMasterPrompt(), h.gateway.masterSystemPrompts.first())
            assertFalse("the orchestrator must not receive the worker delivery rule",
                h.gateway.masterSystemPrompts.first().contains(ModelText.text("harness/superagent-beta/worker/delivery")))
        }
    }

    @Test fun verifiedCardsFollowTheActualReportIntoTheVisibleSummary() {
        fixture("result-links").use { h ->
            val previews = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
            val previewCards = java.util.concurrent.ConcurrentHashMap<String, List<Pair<String, String>>>()
            h.conversation.onReplyPreview = { _, text, id, cards, _ ->
                previews.add(text to id)
                previewCards[text] = cards.map { it.title to it.href }
            }
            val names = listOf("工程/给 Codex 的修复方案", "工程/验证清单")
            val ids = names.map(h::createCard)
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "报告".repeat(400))
                .put("deliverables", JSONArray(names.map { JSONObject().put("kind", "card").put("name", it) }))
            h.submit("给我方案和清单")
            h.await("dispatch answer") { h.assistantRows().isNotEmpty() }
            h.gateway.workerGate.countDown()
            h.await("worker result line") { h.resultRows().size == 1 }
            val line = h.resultRows().single()
            h.await("PR01 pet-reply.md") { previews.contains(line.getString("speech") to line.getString("id")) }
            assertEquals("第一张卡可以合并。", line.getString("speech"))
            assertEquals("整理完成。", line.getString("spoken"))
            assertEquals("整理完成：第一张卡可以合并。", line.getString("content"))
            assertFalse(line.getString("speech").contains("#card="))
            assertFalse(line.getString("content").contains("#card="))
            val expected = names.zip(ids).map { (name, id) -> name to "#card=$id" }
            assertEquals(expected, previewCards[line.getString("speech")])
            val cards = line.getJSONArray("cards")
            assertEquals(expected, (0 until cards.length()).map {
                cards.getJSONObject(it).getString("title") to cards.getJSONObject(it).getString("href")
            })
            h.conversation.reloadPersonalMessages()
            assertEquals(cards.toString(), h.resultRows().single().getJSONArray("cards").toString())
            assertFalse(h.assistantRows().first().getString("speech").contains("#card="))
            h.gateway.scriptedTurn = { MasterTurn(summary = "不用派工。", spoken = "不用派工。") }
            h.submit("下一句只要简单回答")
            h.await("LK02 next answer") { h.assistantRows().size == 3 }
            assertEquals("不用派工。", h.assistantRows().last().getString("speech"))
            assertFalse("普通回答没有涉及卡片", h.assistantRows().last().has("cards"))
            h.await("PR05 pet-reply.md") { previews.lastOrNull() == ("不用派工。" to null) }
            h.gateway.scriptedTurn = { MasterTurn(summary = "短摘要", spoken = "读音", full = "不同的长正文") }
            h.submit("给我详细版本")
            h.await("PR01 ordinary reply") {
                h.assistantRows().size == 4 && previews.lastOrNull() == ("短摘要" to h.assistantRows().last().getString("id"))
            }
        }
    }

    @Test fun verifiedCardsAlreadyLinkedInSummaryAppearOnce() {
        fixture("result-linked").use { h ->
            val name = "工程/方案"
            val id = h.createCard(name)
            h.gateway.echoWorkerSummary = true
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "[方案](#card=$id)")
                .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", name)))
            h.submit("交付方案")
            h.await("dispatch answer") { h.assistantRows().isNotEmpty() }
            h.gateway.workerGate.countDown()
            h.await("worker result line") { h.resultRows().size == 1 }
            val line = h.resultRows().single()
            assertEquals(1, line.getString("speech").split("#card=$id").size - 1)
            assertEquals(1, line.getJSONArray("cards").length())
            assertEquals(name, line.getJSONArray("cards").getJSONObject(0).getString("title"))
            assertEquals("#card=$id", line.getJSONArray("cards").getJSONObject(0).getString("href"))
            assertFalse("软件不应再往正文后面接卡片链接", line.getString("content").contains("\n\n[$name]"))
        }
    }

    @Test fun readingOrSearchingCardsAndBodyNamesDoNotAddLinks() {
        fixture("read-card-links").use { h ->
            val names = listOf("验收/甲", "验收/乙")
            val ids = names.map(h::createCard)
            h.gateway.masterTurn = master@{ request, onEvent ->
                val prompt = runCatching {
                    JSONObject(request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty())
                }.getOrNull()
                if (prompt?.optString("kind") == "message") {
                    if (request.messages.none { it.role == Role.TOOL }) {
                        onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "read_card",
                            JSONObject().put("card_ref", ids[0]).toString()))
                        onEvent(ChatStreamEvent.ToolCallDelta(1, UUID.randomUUID().toString(), "search_cards",
                            JSONObject().put("query", "验收").toString()))
                    } else {
                        onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "submit_reply",
                            StructuredReply("只写卡片名：" + names.joinToString("、"), "读到了两张卡。").toJson().toString()))
                    }
                    true
                } else false
            }
            h.submit("看看这两张卡")
            h.await("reply saved") {
                h.assistantRows().size == 1 && h.assistantRows().single().getString("content").contains("只写卡片名")
            }
            val row = h.assistantRows().single()
            assertEquals("只写卡片名：验收/甲、验收/乙", row.getString("content"))
            assertFalse(row.getString("content").contains("#card="))
            assertFalse("查卡、读卡不算卡片输出，不产生下方链接", row.has("cards"))
            h.gateway.masterTurn = null
            h.gateway.scriptedTurn = { prompt ->
                when (prompt.optString("text")) {
                    "只是提一下名字" -> MasterTurn(summary = "卡片叫验收/甲。", spoken = "卡片叫验收/甲。")
                    "普通回答" -> MasterTurn(summary = "好了。", spoken = "好了。")
                    else -> null
                }
            }
            h.submit("只是提一下名字")
            h.await("card name answer") {
                h.assistantRows().size == 2 && h.assistantRows().last().getString("content") == "卡片叫验收/甲。"
            }
            assertFalse("正文只写卡片名不产生下方链接", h.assistantRows().last().has("cards"))
            h.submit("普通回答")
            h.await("plain answer") {
                h.assistantRows().size == 3 && h.assistantRows().last().getString("content") == "好了。"
            }
            assertFalse("没有涉及卡片时不显示链接行", h.assistantRows().last().has("cards"))
        }
    }

    @Test fun deliveredCardReadInTheSameTurnIsListedOnce() {
        fixture("delivered-and-read").use { h ->
            val name = "验收/成品"
            val id = h.createCard(name)
            var reads = 0
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "已整理")
                .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", name)))
            h.gateway.masterTurn = master@{ request, onEvent ->
                val prompt = runCatching {
                    JSONObject(request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty())
                }.getOrNull()
                if (prompt?.optString("kind") == "worker_report") {
                    val userIndex = request.messages.indexOfLast { it.role == Role.USER }
                    val currentTools = request.messages.drop(userIndex + 1).count { it.role == Role.TOOL }
                    if (currentTools == 0) {
                        reads++
                        onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "read_card",
                            JSONObject().put("card_ref", id).toString()))
                    } else {
                        onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "submit_reply",
                            StructuredReply("已经交付并核对。", "已经交付。").toJson().toString()))
                    }
                    true
                } else false
            }
            h.submit("交付一张卡并读一下")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("worker result line") { h.resultRows().size == 1 }
            val line = h.resultRows().single()
            assertEquals(1, reads)
            assertEquals(1, line.getJSONArray("cards").length())
            assertEquals(name, line.getJSONArray("cards").getJSONObject(0).getString("title"))
            assertEquals("#card=$id", line.getJSONArray("cards").getJSONObject(0).getString("href"))
            assertFalse(line.getString("content").contains("#card="))
        }
    }

    @Test fun workerCardEditAddsOneUndoEntryAndHidesItAfterUndo() {
        fixture("card-undo").use { h ->
            val name = "工程/草稿"
            val initial = "<!doctype html><html><head></head><body><p>第一段</p><p>旧文字</p></body></html>"
            val id = h.cards.create(name, initial).value
            val beforeRevision = h.cards.lifecycleRevision(id)
            val ref = CardComponents.apply(JSONObject().put("source", initial).put("cardId", id))
                .getJSONArray("blocks").getJSONObject(1).getString("ref")
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("old", "旧文字").put("text", "新文字")).toString()
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "改好了")
                .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", name)))
            h.gateway.workerGate.countDown()
            h.submit("改文字")
            h.await("worker result line") { h.resultRows().size == 1 }
            val line = h.resultRows().single()
            assertEquals(1, line.getJSONArray("cards").length())
            val undos = line.getJSONArray("undos")
            assertEquals(1, undos.length())
            val undo = undos.getJSONObject(0)
            val record = requireNotNull(h.cards.assistantUndoRecord(id))
            assertEquals("#card=$id", undo.getString("href"))
            assertEquals(name, undo.getString("title"))
            assertEquals(beforeRevision, undo.getString("beforeRevision"))
            assertEquals(record.getString("beforeRevision"), undo.getString("beforeRevision"))
            assertFalse(undo.has("status"))
            val receipt = JSONObject(h.cards.undoCard(JSONObject().put("cardId", id)
                .put("beforeRevision", undo.getString("beforeRevision"))
                .put("operationId", UUID.randomUUID().toString()).toString()))
            assertEquals("saved", receipt.getString("status"))
            assertEquals(initial, h.cards.document(id))
            assertFalse(h.resultRows().single().has("undos"))
        }
    }

    @Test fun workerCardWritesInOneTicketFormOneBatchThatUndoesTogether() {
        fixture("card-batch").use { h ->
            val name = "工程/草稿"
            val initial = "<!doctype html><html><head></head><body><p>第一段</p><p>旧文字</p></body></html>"
            val id = h.cards.create(name, initial).value
            val ref = CardComponents.apply(JSONObject().put("source", initial).put("cardId", id))
                .getJSONArray("blocks").getJSONObject(1).getString("ref")
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("old", "旧文字").put("text", "新文字")).toString()
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "改好了")
                .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", name)))
            h.gateway.workerGate.countDown()
            h.submit("改文字")
            h.await("worker result line") { h.resultRows().size == 1 }
            val ticket = h.tickets().single()
            val batch = JSONObject(h.cards.undoCard(JSONObject().put("taskId", ticket.id).put("preview", true).toString()))
            assertEquals(h.cards.cardBatchId(com.mindtravel.reduction.plugin.standard.cards.CardRepository.taskBatchKey(ticket.id)),
                batch.getString("id"))
            val entry = batch.getJSONArray("cards").getJSONObject(0)
            assertEquals(id, entry.getString("cardId"))
            assertEquals("available", entry.getString("state"))
            val result = JSONObject(h.cards.undoCard(JSONObject().put("taskId", ticket.id).toString()))
            assertEquals("undone", result.getString("status"))
            assertEquals(initial, h.cards.document(id))
        }
    }

    @Test fun twoCardEditsInOneReplyKeepOneUndoBackToBeforeTheReply() {
        fixture("card-undo-twice").use { h ->
            val name = "工程/草稿"
            val initial = "<!doctype html><html><head></head><body><p>第一段</p><p>旧文字</p></body></html>"
            val id = h.cards.create(name, initial).value
            val beforeRevision = h.cards.lifecycleRevision(id)
            val ref = CardComponents.apply(JSONObject().put("source", initial).put("cardId", id))
                .getJSONArray("blocks").getJSONObject(1).getString("ref")
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("old", "旧文字").put("text", "新文字")).toString()
            h.gateway.workerCall = { round ->
                if (round != 2) null else {
                    val current = requireNotNull(h.cards.document(id))
                    val next = CardComponents.apply(JSONObject().put("source", current).put("cardId", id))
                        .getJSONArray("blocks").getJSONObject(1).getString("ref")
                    "card" to JSONObject().put("card", id)
                        .put("do", JSONObject().put("ref", next).put("old", "新文字").put("text", "再改一次")).toString()
                }
            }
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "改了两次")
                .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", name)))
            h.gateway.workerGate.countDown()
            h.submit("改两次")
            h.await("worker result line") { h.resultRows().size == 1 }
            val line = h.resultRows().single()
            val undos = line.getJSONArray("undos")
            assertEquals(1, undos.length())
            val undo = undos.getJSONObject(0)
            assertEquals(beforeRevision, undo.getString("beforeRevision"))
            assertTrue(h.cards.read(id)!!.contains("再改一次"))
            val receipt = JSONObject(h.cards.undoCard(JSONObject().put("cardId", id)
                .put("beforeRevision", undo.getString("beforeRevision"))
                .put("operationId", UUID.randomUUID().toString()).toString()))
            assertEquals("saved", receipt.getString("status"))
            assertEquals(initial, h.cards.document(id))
            assertFalse(h.resultRows().single().has("undos"))
        }
    }

    @Test fun replyUndoEntryDisappearsWhenTheCardIsEditedAgainOrDeleted() {
        fixture("card-undo-changed").use { h ->
            val name = "工程/草稿"
            val initial = "<!doctype html><html><head></head><body><p>第一段</p><p>旧文字</p></body></html>"
            val id = h.cards.create(name, initial).value
            val ref = CardComponents.apply(JSONObject().put("source", initial).put("cardId", id))
                .getJSONArray("blocks").getJSONObject(1).getString("ref")
            h.gateway.workerCallsFirst = "card" to JSONObject().put("card", id)
                .put("do", JSONObject().put("ref", ref).put("old", "旧文字").put("text", "新文字")).toString()
            h.gateway.workerReport = JSONObject().put("state", "ready").put("summary", "改好了")
                .put("deliverables", JSONArray().put(JSONObject().put("kind", "card").put("name", name)))
            h.gateway.workerGate.countDown()
            h.submit("改文字")
            h.await("worker result line") { h.resultRows().size == 1 }
            val undo = h.resultRows().single().getJSONArray("undos").getJSONObject(0)
            val changed = "<!doctype html><html><head></head><body><p>第一段</p><p>别处又改了</p></body></html>"
            assertTrue(h.cards.save(id, changed))
            assertFalse(h.resultRows().single().has("undos"))
            val receipt = JSONObject(h.cards.undoCard(JSONObject().put("cardId", id)
                .put("beforeRevision", undo.getString("beforeRevision"))
                .put("operationId", UUID.randomUUID().toString()).toString()))
            assertEquals("version_conflict", receipt.getString("status"))
            assertEquals(changed, h.cards.document(id))
            assertTrue(h.cards.delete(id, h.cards.lifecycleRevision(id)))
            assertFalse(h.resultRows().single().has("undos"))
        }
    }

    @Test fun workerResultBecomesOneAssistantLineWithSpeech() {
        fixture("result").use { h ->
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("worker result line") { h.resultRows().size == 1 }
            assertTrue("the beta worker must receive the card delivery rule",
                h.gateway.workerSystemPrompts.single().contains(ModelText.text("harness/superagent-beta/worker/delivery")))
            val line = h.resultRows().single()
            assertEquals("整理完成：第一张卡可以合并。", line.getString("content"))
            assertEquals("第一张卡可以合并。", line.getString("speech"))
            assertEquals("整理完成。", line.getString("spoken"))
            h.await("only one result line stays") { h.resultRows().size == 1 }
            // No acknowledgement or terminal notice may be posted as another assistant line.
            assertEquals(2, h.assistantRows().size)
            assertTrue(h.announcements.any { it.second == "整理完成。" })
            // The stable delivery id is the master message's own id, so a retry adds nothing.
            val deliveryId = line.getString("id").removePrefix("workspace-result-")
            assertTrue(h.conversation.acceptStandingReply(deliveryId, "第一张卡可以合并。", "整理完成。",
                System.currentTimeMillis()))
            assertEquals(1, h.resultRows().size)
        }
    }

    @Test fun wholeTaskWorkerFinalMessageEndsTheTicketAndReachesTheConversation() {
        fixture("whole-task-done", gateway = WholeTaskGateway()).use { h ->
            h.gateway.echoWorkerSummary = true
            h.gateway.workerPlainText = "已修好 wordcount.py，测试全部通过。"
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("ticket ended") { h.tickets().singleOrNull()?.ended != null }
            val ticket = h.tickets().single()
            assertEquals("executor", ticket.ended!!.by)
            assertEquals("completed", ticket.ended!!.outcome)
            val report = latestReport(ticket)!!
            assertEquals("ready", report.state)
            assertEquals("已修好 wordcount.py，测试全部通过。", report.summary)
            h.await("the result reaches the conversation") {
                h.resultRows().any { it.getString("content").contains("已修好 wordcount.py，测试全部通过。") }
            }
            assertTrue("the master was told the ticket is ready",
                h.gateway.masterMessages.any { it.contains("\"kind\":\"worker_report\"") && it.contains("\"state\":\"ready\"") })
            assertEquals("one worker turn, no correction for a missing report call", 1, h.gateway.workerRounds.get())
        }
    }

    /**
     * A failed whole-task turn comes back as a failed report with its reason; it is not turned into a
     * silent `waiting`. Whether the ticket then ends is the Core's rule for failed reports: this
     * fixture's ticket is not a direct desktop handoff, so the main session decides.
     */
    @Test fun wholeTaskWorkerFailureIsReportedAsFailedWithItsReason() {
        fixture("whole-task-failed", gateway = WholeTaskGateway()).use { h ->
            h.gateway.workerFailure = ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "经 Orca 的助手 120 秒没有进展，请在 Orca 里查看")
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("the failure reason reaches the conversation") {
                h.assistantRows().any { it.getString("content").contains("120 秒没有进展") }
            }
            h.await("the turn ended") { h.tickets().single().assignments.last().idleAt != null }
            val report = latestReport(h.tickets().single())!!
            assertEquals("a failed turn stays failed, never waiting", "failed", report.state)
            assertTrue(report.summary, report.summary.contains("120 秒没有进展"))
            val rows = h.taskRows()
            val row = (0 until rows.length()).map(rows::getJSONObject).single()
            assertTrue("the task card shows the failure: $row", row.has("failure"))
        }
    }

    @Test fun workerMalformedArgumentsAreAToolFailureNotAFailedTicket() {
        fixture("worker-invalid-arguments").use { h ->
            h.gateway.workerMalformedFirst = true
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("worker result line") { h.resultRows().size == 1 }
            assertEquals("整理完成：第一张卡可以合并。", h.resultRows().single().getString("content"))

            val runtime = h.runtime()
            val ticket = h.tickets().single()
            assertEquals(2, h.gateway.workerRounds.get())
            val history = runtime.inbox.messages(workerSessionId(ticket.id), SessionBox.history).map { it.message() }
            val reportCalls = history.sumOf { row ->
                val calls = row.optJSONArray("toolCalls") ?: return@sumOf 0
                (0 until calls.length()).count { calls.getJSONObject(it).optString("name") == "orchestrator_report" }
            }
            assertEquals(2, reportCalls)
            assertTrue(history.any { it.optString("role") == "tool" &&
                it.optString("content").startsWith("工具执行失败：") && it.optString("content").contains("summary") && it.optString("content").contains("没有执行") })
            assertEquals("completed", JSONObject(runtime.inbox.state(workerSessionId(ticket.id), "turn-status")!!).getString("state"))
        }
    }

    @Test fun workerUndeclaredToolIsCorrectedNotRetriedOrAnnounced() {
        fixture("worker-undeclared-tool").use { h ->
            // The real worker hallucinated orchestrator_ack, which a desktop task never declares.
            h.gateway.workerCall = { round -> if (round == 1) "orchestrator_ack" to "{}" else null }
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("worker result line") { h.resultRows().size == 1 }
            assertEquals("整理完成：第一张卡可以合并。", h.resultRows().single().getString("content"))

            val runtime = h.runtime()
            val ticket = h.tickets().single()
            assertEquals("one rejected round, one corrected round", 2, h.gateway.workerRounds.get())
            val history = runtime.inbox.messages(workerSessionId(ticket.id), SessionBox.history).map { it.message() }
            assertTrue("the model is told the tool does not exist", history.any { it.optString("role") == "user" &&
                it.optString("content").contains("orchestrator_ack") && it.optString("content").contains("不存在") })
            assertFalse("an undeclared tool is never executed", history.any { row ->
                val calls = row.optJSONArray("toolCalls") ?: return@any false
                (0 until calls.length()).any { calls.getJSONObject(it).optString("name") == "orchestrator_ack" } })
            assertFalse("no model failure reaches the conversation",
                h.rows().any { it.optString("content").contains("模型请求失败") })
            assertNull("no failure cause is stored on the ticket", runtime.store.get("host-failure:" + ticket.id))
            assertEquals("completed", JSONObject(runtime.inbox.state(workerSessionId(ticket.id), "turn-status")!!).getString("state"))
        }
    }

    @Test fun launcherFailureReachesTheConversationWithItsOwnCause() {
        fixture("launcher-failure").use { h ->
            h.setPrepare("fail-preparation")
            h.submit("帮我整理卡片")
            h.await("launcher cause in the conversation") {
                h.assistantRows().any { it.getString("content").contains("执行环境没能启动") }
            }
            val line = h.assistantRows().first { it.getString("content").contains("执行环境没能启动") }
            val rows = h.taskRows()
            val row = (0 until rows.length()).map(rows::getJSONObject).first { it.has("failure") }
            val message = row.getJSONObject("failure").getString("message")
            val detailLine = message.substringAfter("：")
            assertTrue("the failure message has a detail line: " + message, detailLine.isNotBlank())
            assertFalse("the detail line is one line: " + message, message.contains("\n"))
            assertTrue("the launcher detail line is shown: " + line.getString("content"), line.getString("content").contains(detailLine))
            // The conversation notice and the master's report are sent separately; wait for the report too.
            h.await("the master received the host cause") { h.gateway.masterMessages.map(::JSONObject).any {
                it.optString("kind") == "worker_report" && it.optString("summary").contains("执行环境没能启动")
            } }
        }
    }

    @Test fun modelFailureReachesTheConversationWithItsOwnCause() {
        fixture("model-failure").use { h ->
            h.gateway.workerFailure = IllegalStateException("provider exploded with a stack-like detail; key fixture-key")
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            try {
                h.await("model cause in the conversation") {
                    h.assistantRows().any { it.getString("content").contains("模型请求失败") }
                }
            } catch (failure: Throwable) {
                throw AssertionError(failure.message + " rows=" + h.assistantRows(), failure)
            }
            val line = h.assistantRows().first { it.getString("content").contains("模型请求失败") }
            assertTrue("the model failure detail line is shown: " + line.getString("content"), line.getString("content").contains("provider exploded with a stack-like detail"))
            assertFalse("the conversation line leaked the provider key: " + line.getString("content"),
                line.getString("content").contains("fixture-key"))
            val rows = h.taskRows()
            val row = (0 until rows.length()).map(rows::getJSONObject).first { it.has("failure") }
            assertFalse("the projected failure message leaked the provider key",
                row.getJSONObject("failure").getString("message").contains("fixture-key"))
        }
    }

    @Test fun stopReachesTheConversationWithItsOwnCause() {
        fixture("stopped").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.stopOnFollowUp = true
            h.submit("停掉它")
            h.await("ticket stopped") { h.runtime().store.tickets.get(ticket.id)?.ended?.by == "human" }
            h.await("stop cause in the conversation") {
                h.assistantRows().any { it.getString("content").contains("被停止") }
            }
            val stop = h.assistantRows().first { it.getString("content").contains("被停止") }
            assertTrue("the stop detail line is shown: " + stop.getString("content"), stop.getString("content").contains("用户要求停止"))
        }
    }

    @Test fun workerBlockedReportStillArrivesAsTheWorkersWords() {
        fixture("worker-blocked").use { h ->
            h.gateway.echoWorkerSummary = true
            h.gateway.workerReport = JSONObject().put("state", "blocked")
                .put("summary", "缺少资料，需要你提供链接。")
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("worker words in the conversation") {
                h.assistantRows().any { it.getString("content").contains("缺少资料，需要你提供链接。") }
            }
            assertTrue(h.assistantRows().none { it.getString("content").contains("执行环境没能启动") })
        }
    }

    /**
     * A clear follow-up attaches only to the ticket the master names; a second running ticket is
     * untouched and routing never gets `workerDecides`.
     */
    @Test fun followUpAttachesToTheChosenTicketAndTheOtherIsUntouched() {
        fixture("followup-parallel").use { h ->
            h.gateway.scriptedTurn = { prompt ->
                when (prompt.optString("text")) {
                    "整理学习卡" -> MasterTurn(acceptDecision(prompt, "整理学习卡"), "已派工。", "已派工。")
                    "整理生活卡" -> MasterTurn(acceptDecision(prompt, "整理生活卡"), "已派工。", "已派工。")
                    "重试一下" -> MasterTurn(attachDecision(prompt, openTicketId(prompt, "整理学习卡")), "已追加到整理学习卡。", "已追加。")
                    else -> null
                }
            }
            h.submit("整理学习卡")
            h.await("study ticket") { h.tickets().any { it.title == "整理学习卡" } }
            h.submit("整理生活卡")
            h.await("both tickets") { h.tickets().size == 2 }
            val study = h.tickets().first { it.title == "整理学习卡" }
            val life = h.tickets().first { it.title == "整理生活卡" }
            val before = study.inputs.count { it.kind == "trigger" }

            h.submit("重试一下")
            val followUpMessage = h.rows().last { it.getString("role") == "user" }.getString("id")
            val followUpTrigger = triggerOf(h, followUpMessage)
            h.await("follow-up attached to the study ticket") {
                h.runtime().store.tickets.get(study.id)?.inputs?.any { it.triggerId == followUpTrigger } == true
            }

            assertEquals("the chosen ticket gained exactly one input",
                before + 1, h.runtime().store.tickets.get(study.id)!!.inputs.count { it.kind == "trigger" })
            assertFalse("the other running ticket must not receive the follow-up",
                h.runtime().store.tickets.get(life.id)!!.inputs.any { it.triggerId == followUpTrigger })
            assertEquals("a follow-up must not create a third ticket", 2, h.tickets().size)
            assertNull("a follow-up must not stop the chosen ticket", h.runtime().store.tickets.get(study.id)?.ended)
            assertNull("a follow-up must not stop the other ticket", h.runtime().store.tickets.get(life.id)?.ended)

            h.await("routing result recorded") { h.masterToolResults().any { it.contains("Attached") } }
            assertTrue("routing must not be refused with workerDecides: " + h.masterToolResults(),
                h.masterToolResults().none { it.contains("workerDecides") || it.contains("This message reached ticket") })
        }
    }

    @Test fun statusQuestionWhileTheWorkerRunsGetsAReplyWithoutEndingTheTicket() {
        fixture("status-during-work").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }

            h.gateway.scriptedTurn = { prompt ->
                if (prompt.optString("text") == "现在做到哪了？")
                    MasterTurn(summary = "还在整理，稍等。", spoken = "还在整理，稍等。")
                else null
            }
            // The worker is still blocked, so the answer must not wait for the ticket to end.
            h.submit("现在做到哪了？")
            h.await("status answer") {
                h.assistantRows().any { it.getString("content").contains("还在整理") }
            }
            assertEquals("the master's own answer must not create a ticket", 1, h.tickets().size)
            assertNull(h.runtime().store.tickets.get(ticket.id)?.ended)
        }
    }

    @Test fun openTicketPromptUsesOpenRowsAndKeepsCreatedAtThenRowOrder() {
        fixture("open-order").use { h ->
            val runtime = h.runtime()
            fun ticket(id: String, created: String, ended: Boolean = false) = Ticket(
                id, id, "decision", Mandate("explicit", "v", emptyMap(), ActorRef("assistant", "person"), "scope"),
                mutableListOf(), mutableListOf(Assignment("a-$id", "pending", created)), mutableListOf(), mutableListOf(),
                created, created, Origin("source", emptyList()),
                ended = if (ended) TicketEnd("2026-12-01T00:00:09.000Z", "human", "stopped") else null)
            runtime.command {
                runtime.store.atomic {
                    runtime.store.tickets.save(ticket("old", "2026-12-01T00:00:01.000Z", ended = true))
                    runtime.store.tickets.save(ticket("same-b", "2026-12-01T00:00:03.000Z"))
                    runtime.store.tickets.save(ticket("same-a", "2026-12-01T00:00:03.000Z"))
                    runtime.store.tickets.save(ticket("early", "2026-12-01T00:00:02.000Z"))
                    runtime.store.tickets.save(ticket("late-ended", "2026-12-01T00:00:04.000Z", ended = true))
                }
            }.get(5, TimeUnit.SECONDS)
            assertEquals(listOf("early", "same-a", "same-b"), betaOpenTickets(runtime).map { it.id })
        }
    }

    @Test fun endedTicketIsNotResumedAndANewTicketCanBeAccepted() {
        fixture("ended").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val first = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("first ticket ended") { h.runtime().store.tickets.get(first.id)?.ended != null }
            h.await("result line") { h.resultRows().size >= 1 }

            h.submit("再整理一遍卡片")
            h.await("second ticket") { h.tickets().size == 2 }
            val ended = h.runtime().store.tickets.get(first.id)!!
            assertNotNull(ended.ended)
            assertTrue(h.tickets().any { it.id != first.id })
            val thirdPrompt = h.gateway.masterMessages.map(::JSONObject).first { it.optString("text") == "再整理一遍卡片" }
            assertEquals("an ended ticket is not offered for attach", 0,
                thirdPrompt.getJSONArray("open_tickets").length())
            assertFalse(h.runtime().store.tickets.get(first.id)!!.inputs.any {
                it.kind == "trigger" && it.triggerId == thirdPrompt.getString("trigger_id")
            })
        }
    }

    /**
     * An unrelated new message while a ticket runs: the master accepts it, and both workers have a
     * model round in flight at the same time. The message must not enter the first ticket.
     */
    @Test fun anUnrelatedMessageStartsASecondTicketAlongsideTheRunningOne() {
        fixture("parallel").use { h ->
            h.submit("整理学习卡")
            h.await("first ticket") { h.tickets().size == 1 }
            val first = h.tickets().single()
            h.await("first dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }

            h.submit("查一下十二月十九到二十号有什么事")
            h.await("second ticket") { h.tickets().size == 2 }
            val second = h.tickets().first { it.id != first.id }
            val messageId = h.rows().last { it.getString("role") == "user" }.getString("id")
            val trigger = triggerOf(h, messageId)

            h.await("both workers have a round in progress") {
                h.gateway.workerRequests.any { it.contains(first.id) } &&
                    h.gateway.workerRequests.any { it.contains(second.id) }
            }
            assertNull("the first ticket keeps running", h.runtime().store.tickets.get(first.id)?.ended)
            assertNull("the second ticket starts running", h.runtime().store.tickets.get(second.id)?.ended)
            assertFalse("an unrelated message must not enter the first ticket",
                h.runtime().store.tickets.get(first.id)!!.inputs.any { it.triggerId == trigger })
        }
    }

    /**
     * The accident shape: five messages arrive, three are separate new matters and two are
     * follow-ups. Three tickets run at once and each follow-up reaches only its own ticket.
     */
    @Test fun theAccidentBecameThreeParallelTicketsAndTwoOwnedFollowUps() {
        fixture("accident").use { h ->
            h.gateway.scriptedTurn = { prompt ->
                when (prompt.optString("text")) {
                    "记入 12-13 课程考试" ->
                        MasterTurn(acceptDecision(prompt, "整理课程考试"), "已派工。", "已派工。")
                    "把汇报顺序表也整理一下" ->
                        MasterTurn(acceptDecision(prompt, "整理汇报顺序表"), "已派工。", "已派工。")
                    "帮我确认 12 月 19–20 号有什么事" ->
                        MasterTurn(acceptDecision(prompt, "确认12月19-20日安排"), "已派工。", "已派工。")
                    "课程考试那张按新顺序重排" ->
                        MasterTurn(attachDecision(prompt, openTicketId(prompt, "整理课程考试")), "已追加。", "已追加。")
                    "汇报顺序表再补一列" ->
                        MasterTurn(attachDecision(prompt, openTicketId(prompt, "整理汇报顺序表")), "已追加。", "已追加。")
                    else -> null
                }
            }
            h.submit("记入 12-13 课程考试")
            h.await("exam ticket") { h.tickets().any { it.title == "整理课程考试" } }
            h.submit("把汇报顺序表也整理一下")
            h.await("report ticket") { h.tickets().any { it.title == "整理汇报顺序表" } }
            h.submit("帮我确认 12 月 19–20 号有什么事")
            h.await("date ticket") { h.tickets().any { it.title == "确认12月19-20日安排" } }

            val exam = h.tickets().first { it.title == "整理课程考试" }
            val report = h.tickets().first { it.title == "整理汇报顺序表" }
            val dates = h.tickets().first { it.title == "确认12月19-20日安排" }

            h.submit("课程考试那张按新顺序重排")
            val firstFollowMessage = h.rows().last { it.getString("role") == "user" }.getString("id")
            val firstFollow = triggerOf(h, firstFollowMessage)
            h.await("first follow-up reached its ticket") {
                h.runtime().store.tickets.get(exam.id)?.inputs?.any { it.triggerId == firstFollow } == true
            }
            h.submit("汇报顺序表再补一列")
            val secondFollowMessage = h.rows().last { it.getString("role") == "user" }.getString("id")
            val secondFollow = triggerOf(h, secondFollowMessage)
            h.await("second follow-up reached its ticket") {
                h.runtime().store.tickets.get(report.id)?.inputs?.any { it.triggerId == secondFollow } == true
            }

            assertEquals("three parallel tickets", 3, h.tickets().size)
            assertFalse("the first follow-up must not reach the report ticket",
                h.runtime().store.tickets.get(report.id)!!.inputs.any { it.triggerId == firstFollow })
            assertFalse("the second follow-up must not reach the exam ticket",
                h.runtime().store.tickets.get(exam.id)!!.inputs.any { it.triggerId == secondFollow })
            assertFalse("the date ticket must receive neither follow-up",
                h.runtime().store.tickets.get(dates.id)!!.inputs.any { it.triggerId == firstFollow || it.triggerId == secondFollow })

            h.await("all three workers have a round in progress") {
                listOf(exam.id, report.id, dates.id).all { id ->
                    h.gateway.workerRequests.any { it.contains(id) }
                }
            }
            assertTrue("routing must not be refused with workerDecides: " + h.masterToolResults(),
                h.masterToolResults().none { it.contains("workerDecides") || it.contains("This message reached ticket") })
        }
    }
    @Test fun everyTicketChangeIsStructuredAndReachesTheWorkerAtTheNextToolGap() {
        val lab = folder.newFolder("changes-lab").canonicalFile
        val papers = folder.newFolder("changes-papers").canonicalFile
        fixture("ticket-changes", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.gateway.acceptWorkspaces = emptyList()
            h.gateway.workerCallsFirst = "orchestrator_report" to JSONObject().put("state", "progress").put("summary", "working").toString()
            h.submit("先做一件事")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("first dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.await("worker is inside its first model turn") { h.gateway.workerUserMessages.isNotEmpty() }
            h.gateway.scriptedTurn = { prompt ->
                when (prompt.optString("text")) {
                    "补充一句" -> MasterTurn(null, "已补充。", "已补充。", tool = "orchestrator_ticket_note" to
                        JSONObject().put("ticket_id", ticket.id).put("text", "请改用简洁标题"))
                    "追加工作区" -> MasterTurn(null, "已补上工作区。", "已补上工作区。", tool = "orchestrator_ticket_note" to
                        JSONObject().put("ticket_id", ticket.id).put("text", "需要论文文件夹").put("add_workspaces", JSONArray().put("papers")))
                    "改交付要求" -> MasterTurn(null, "已改交付要求。", "已改交付要求。", tool = "orchestrator_ticket_note" to
                        JSONObject().put("ticket_id", ticket.id).put("text", "改为演示交付").put("deliverables", JSONArray().put("slides")))
                    "转达用户消息" -> MasterTurn(attachDecision(prompt, ticket.id), "已追加。", "已追加。")
                    else -> null
                }
            }
            for ((text, answer) in listOf("补充一句" to "已补充", "追加工作区" to "已补上工作区",
                    "改交付要求" to "已改交付要求", "转达用户消息" to "已追加")) {
                h.submit(text)
                h.await("master answered $text") { h.assistantRows().any { it.getString("content").contains(answer) } }
                h.await("master finished $text") { !h.conversation.isBusy() }
            }
            val sessionId = workerSessionId(ticket.id)
            val queued = h.runtime().inbox.messages(sessionId, SessionBox.nextStep).map { JSONObject(it.message().getString("content")) }
            fun change(name: String) = queued.single { it.optString("change") == name }
            assertTrue(queued.filter { it.optString("change") == "note" }.any {
                it.getString("kind") == "ticket_change" && it.getString("value") == "请改用简洁标题"
            })
            assertEquals(JSONArray(listOf("papers")).toString(), change("workspaces").getJSONArray("value").toString())
            assertEquals(JSONArray(listOf("slides")).toString(), change("deliverables").getJSONArray("value").toString())
            val message = change("message").getJSONObject("value")
            assertEquals("转达用户消息", message.getString("text"))
            val followUpMessage = h.rows().last { it.getString("role") == "user" }.getString("id")
            assertEquals(triggerOf(h, followUpMessage), message.getString("trigger_id"))
            assertTrue("all changes share one structured payload", queued.all {
                it.getString("kind") == "ticket_change" && it.has("change") && it.has("value")
            })

            h.gateway.workerGate.countDown()
            h.await("worker reaches its next model gap") { h.gateway.workerRounds.get() >= 2 }
            val nextRequest = h.gateway.workerUserMessages.last()
            val parsed = nextRequest.mapNotNull { runCatching { JSONObject(it) }.getOrNull() }
                .filter { it.optString("kind") == "ticket_change" }
            for (name in listOf("note", "workspaces", "deliverables", "message")) {
                assertTrue("$name must arrive in the next worker request", parsed.any { it.optString("change") == name })
            }
            assertTrue("the next worker request sees the changed workspace list",
                h.workspaceNames(ticket.id) == listOf("papers"))
            assertTrue("the next worker request sees the changed deliverables",
                h.declaredFormats(ticket.id) == listOf("slides"))
            val changes = listOf("note" to "TC01", "message" to "TC02", "workspaces" to "TC03", "deliverables" to "TC04")
                .map { (name, event) -> JSONObject().put("change", name).put("event", event)
                    .put("queued", queued.any { it.optString("change") == name })
                    .put("nextRequest", parsed.any { it.optString("change") == name }) }
            File("build/ticket-changes.json").apply { parentFile.mkdirs() }.writeText(JSONObject().put("changes", JSONArray(changes)).toString())
        }
    }

    private fun emitReply(onEvent: (ChatStreamEvent) -> Unit, summary: String, spoken: String = summary) {
        onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "submit_reply",
            StructuredReply(summary, spoken).toJson().toString()))
    }

    private fun promptOf(request: ChatRequest): JSONObject? =
        runCatching { JSONObject(request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()) }.getOrNull()

    @Test fun queuedSecondMessageAfterLastRequestAnswersSeparatelyWithoutMergedMark() {
        fixture("queued-after-last").use { h ->
            val firstSeen = CompletableFuture<Unit>()
            val releaseFirst = CompletableFuture<Unit>()
            val requestTexts = CopyOnWriteArrayList<String>()
            h.gateway.masterTurn = master@{ request, onEvent ->
                val prompt = promptOf(request) ?: return@master false
                if (prompt.optString("kind") != "message") return@master false
                val text = prompt.optString("text")
                requestTexts += text
                when (text) {
                    "第一句" -> {
                        firstSeen.complete(Unit)
                        releaseFirst.get(15, TimeUnit.SECONDS)
                        emitReply(onEvent, "第一句的答复。")
                        true
                    }
                    "第二句" -> { emitReply(onEvent, "第二句的答复。"); true }
                    else -> false
                }
            }
            h.submit("第一句")
            firstSeen.get(15, TimeUnit.SECONDS)
            h.submit("第二句")
            val runtime = h.runtime()
            h.await("second message reached the running turn inbox") {
                runtime.inbox.messages(runtime.masterId, SessionBox.nextStep)
                    .any { it.message().optString("content").contains("\"text\":\"第二句\"") }
            }
            releaseFirst.complete(Unit)
            h.await("two separate answers") { h.assistantRows().size == 2 }
            assertEquals(listOf("第一句", "第二句"), requestTexts.toList())
            assertEquals("第一句的答复。", h.assistantRows().first().getString("content"))
            assertEquals("第二句的答复。", h.assistantRows().last().getString("content"))
            val second = h.rows().single { it.getString("role") == "user" && it.getString("content") == "第二句" }
            assertFalse("unread second message must not be marked merged", second.optBoolean("merged", false))
            assertEquals(0, h.tickets().size)
            assertFalse(h.storedEntries().single { it.id == second.getString("id") }.merged)
        }
    }

    @Test fun queuedSecondMessageReadAfterToolCallMarksMergedOnceWithoutListingTheReadCard() {
        fixture("queued-after-tool").use { h ->
            val cardName = "工程/合并卡"
            val cardId = h.createCard(cardName)
            val firstSeen = CompletableFuture<Unit>()
            val releaseFirst = CompletableFuture<Unit>()
            val requestTexts = CopyOnWriteArrayList<String>()
            val lastTurnUsers = java.util.concurrent.atomic.AtomicReference<List<String>>(emptyList())
            h.gateway.masterTurn = master@{ request, onEvent ->
                val prompt = promptOf(request) ?: return@master false
                if (prompt.optString("kind") != "message") return@master false
                val text = prompt.optString("text")
                requestTexts += text
                if (request.messages.none { it.role == Role.TOOL }) {
                    firstSeen.complete(Unit)
                    releaseFirst.get(15, TimeUnit.SECONDS)
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "read_card",
                        JSONObject().put("card_ref", cardId).toString()))
                    true
                } else {
                    lastTurnUsers.set(request.messages.filter { it.role == Role.USER }.map { it.content.orEmpty() })
                    emitReply(onEvent, "一起答完了。")
                    true
                }
            }
            h.submit("第一句")
            firstSeen.get(15, TimeUnit.SECONDS)
            h.submit("第二句")
            val runtime = h.runtime()
            h.await("second message reached the running turn inbox") {
                runtime.inbox.messages(runtime.masterId, SessionBox.nextStep)
                    .any { it.message().optString("content").contains("\"text\":\"第二句\"") }
            }
            releaseFirst.complete(Unit)
            h.await("one combined reply") { h.assistantRows().size == 1 }
            h.await("second message marked merged") {
                h.rows().any { it.getString("role") == "user" && it.getString("content") == "第二句" && it.optBoolean("merged", false) }
            }
            assertEquals(listOf("第一句", "第二句"), requestTexts.toList())
            assertTrue("the second request must contain both messages",
                lastTurnUsers.get().any { it.contains("第二句") } && lastTurnUsers.get().any { it.contains("第一句") })
            val second = h.rows().single { it.getString("role") == "user" && it.getString("content") == "第二句" }
            assertTrue(second.optBoolean("merged"))
            val reply = h.assistantRows().single()
            assertEquals("一起答完了。", reply.getString("content"))
            // A card the turn only read is not one of its outputs.
            assertTrue(reply.optJSONArray("cards").let { it == null || it.length() == 0 })
            assertEquals(0, h.tickets().size)
            assertTrue(h.storedEntries().single { it.id == second.getString("id") }.merged)
            h.conversation.reloadPersonalMessages()
            assertTrue(h.rows().single { it.getString("id") == second.getString("id") }.optBoolean("merged", false))
            assertEquals(1, h.assistantRows().size)
        }
    }

    @Test fun queuedSecondMessageAfterReplyPreparedDeliversFirstReplyThenAnswersSeparately() {
        fixture("queued-after-prepared").use { h ->
            val prepared = CompletableFuture<Unit>()
            val release = CompletableFuture<Unit>()
            val requestTexts = CopyOnWriteArrayList<String>()
            h.gateway.masterTurn = master@{ request, onEvent ->
                val prompt = promptOf(request) ?: return@master false
                if (prompt.optString("kind") != "message") return@master false
                val text = prompt.optString("text")
                requestTexts += text
                when (text) {
                    "第一句" -> {
                        emitReply(onEvent, "第一句先答。")
                        prepared.complete(Unit)
                        release.get(15, TimeUnit.SECONDS)
                        true
                    }
                    "第二句" -> { emitReply(onEvent, "第二句随后答。"); true }
                    else -> false
                }
            }
            h.submit("第一句")
            prepared.get(15, TimeUnit.SECONDS)
            h.submit("第二句")
            val runtime = h.runtime()
            h.await("second message delivered before the first turn closed") {
                runtime.inbox.messages(runtime.masterId, SessionBox.nextStep)
                    .any { it.message().optString("content").contains("\"text\":\"第二句\"") }
            }
            release.complete(Unit)
            h.await("two separate answers") { h.assistantRows().size == 2 }
            assertEquals(listOf("第一句", "第二句"), requestTexts.toList())
            assertEquals("第一句先答。", h.assistantRows().first().getString("content"))
            assertEquals("第二句随后答。", h.assistantRows().last().getString("content"))
            val second = h.rows().single { it.getString("role") == "user" && it.getString("content") == "第二句" }
            assertFalse(second.optBoolean("merged", false))
            assertEquals(0, h.tickets().size)
        }
    }

    @Test fun queuedSecondMessageReadInFirstStepIsConfirmedFromTheAnswerInputSet() {
        fixture("queued-first-read").use { h ->
            h.awaitReady()
            val sessions = ScriptedSessions(h.runtime().masterId)
            val engine = h.engineWith(sessions)
            val deliveryId = sessions.promptedId("chat:b-first")
            var joined = 0
            assertTrue(engine.queued(h.origin("a-first"), h.origin("b-first"), "第二句", emptyList()) { joined++ })
            assertEquals(1, sessions.prompted.size)
            assertEquals("chat:b-first", sessions.prompted.single().first)
            assertEquals(0, joined)
            sessions.listener!!.inputsRead(h.runtime().masterId, listOf("dsh-superagent:test:chat:a-first", deliveryId))
            sessions.listener!!.output(h.runtime().masterId, StructuredReply("一起。", "一起。").toJson().toString())
            assertEquals(1, joined)
            assertEquals(0, h.tickets().size)
        }
    }

    @Test fun queuedDeliveryFailureReadsBackOriginalIdWithoutResendOrMerge() {
        fixture("queued-failure").use { h ->
            h.awaitReady()
            val sessions = ScriptedSessions(h.runtime().masterId).apply {
                storeOnPrompt = false
                promptFailure = IllegalStateException("投递失败")
            }
            val engine = h.engineWith(sessions)
            var joined = 0
            val accepted = engine.queued(h.origin("a-fail"), h.origin("b-fail"), "第二句", emptyList()) { joined++ }
            assertFalse("a failed delivery is not accepted into the turn", accepted)
            assertEquals(1, sessions.prompted.size)
            assertEquals("chat:b-fail", sessions.prompted.single().first)
            assertEquals(0, sessions.resumes.size)
            assertEquals(0, joined)
            assertEquals(0, h.tickets().size)
            assertNotNull("the trigger was recorded once before delivery", h.runtime().store.triggers.get(triggerOf(h, "b-fail")))
        }
    }

    @Test fun queuedDeliveryStoredButWakeFailedOnlyRestoresWakeAndMarksWhenRead() {
        fixture("queued-wake-failure").use { h ->
            h.awaitReady()
            val sessions = ScriptedSessions(h.runtime().masterId).apply {
                storeOnPrompt = true
                promptFailure = IllegalStateException("唤醒失败")
            }
            val engine = h.engineWith(sessions)
            val deliveryId = sessions.promptedId("chat:b-wake")
            var joined = 0
            assertTrue(engine.queued(h.origin("a-wake"), h.origin("b-wake"), "第二句", emptyList()) { joined++ })
            assertEquals(1, sessions.prompted.size)
            assertEquals(1, sessions.resumes.size)
            assertEquals(0, joined)
            sessions.listener!!.inputsRead(h.runtime().masterId, listOf("dsh-superagent:test:chat:a-wake"))
            sessions.listener!!.output(h.runtime().masterId, StructuredReply("第一句单独答。", "第一句单独答。").toJson().toString())
            assertEquals("an answer without the second message must not mark it", 0, joined)
            sessions.listener!!.idle(h.runtime().masterId, false)
            sessions.listener!!.inputsRead(h.runtime().masterId, listOf(deliveryId))
            sessions.listener!!.output(h.runtime().masterId, StructuredReply("第二句随后答。", "第二句随后答。").toJson().toString())
            assertEquals("a later separate answer must not confirm the cleared join", 0, joined)
        }
    }

    @Test fun queuedDeliveryStorageUnreadableKeepsRetryableWithoutBlindResend() {
        fixture("queued-unreadable").use { h ->
            h.awaitReady()
            val sessions = ScriptedSessions(h.runtime().masterId).apply {
                storeOnPrompt = false
                promptFailure = IllegalStateException("投递失败")
                holdsFailure = IllegalStateException("存储不可读")
            }
            val engine = h.engineWith(sessions)
            var joined = 0
            val accepted = engine.queued(h.origin("a-unreadable"), h.origin("b-unreadable"), "第二句", emptyList()) { joined++ }
            assertTrue("an unverified delivery must stay pending instead of resending", accepted)
            assertEquals(1, sessions.prompted.size)
            assertEquals(0, sessions.resumes.size)
            assertEquals(0, joined)
            assertEquals(0, h.tickets().size)
        }
    }

    @Test fun queuedSecondMessageFromAnotherLibraryOrConversationIsNotDelivered() {
        fixture("queued-other-library").use { h ->
            h.awaitReady()
            val sessions = ScriptedSessions(h.runtime().masterId)
            val engine = h.engineWith(sessions)
            var joined = 0
            val previous = h.origin("a-other")
            val otherLibrary = previous.copy(libraryId = "another-library")
            val otherConversation = previous.copy(conversationId = "another-conversation")
            assertFalse(engine.queued(previous, otherLibrary, "第二句", emptyList()) { joined++ })
            assertFalse(engine.queued(previous, otherConversation, "第二句", emptyList()) { joined++ })
            assertEquals(0, sessions.prompted.size)
            assertEquals(0, joined)
        }
    }

    @Test fun cancelingWhileSecondMessageIsDeliveredLeavesItUnmarked() {
        fixture("queued-cancel").use { h ->
            val firstSeen = CompletableFuture<Unit>()
            val release = CompletableFuture<Unit>()
            h.gateway.masterTurn = master@{ request, onEvent ->
                val prompt = promptOf(request) ?: return@master false
                if (prompt.optString("kind") != "message") return@master false
                if (prompt.optString("text") == "第一句") {
                    firstSeen.complete(Unit)
                    release.get(15, TimeUnit.SECONDS)
                    emitReply(onEvent, "取消前的回答。")
                    true
                } else {
                    emitReply(onEvent, "取消后的回答。")
                    true
                }
            }
            h.submit("第一句")
            firstSeen.get(15, TimeUnit.SECONDS)
            h.submit("第二句")
            val runtime = h.runtime()
            h.await("second message reached the running turn inbox") {
                runtime.inbox.messages(runtime.masterId, SessionBox.nextStep)
                    .any { it.message().optString("content").contains("\"text\":\"第二句\"") }
            }
            assertTrue(h.conversation.interrupt())
            release.complete(Unit)
            h.await("chat idle after cancel", timeoutMs = 10_000) { !h.conversation.isBusy() }
            val second = h.rows().single { it.getString("role") == "user" && it.getString("content") == "第二句" }
            assertFalse("a canceled turn must not mark the queued message merged", second.optBoolean("merged", false))
            assertTrue(h.assistantRows().isEmpty())
            assertEquals(0, h.tickets().size)
        }
    }

    @Test fun queuedSecondMessageIsAnsweredOnItsOwnWhenTheRunningTurnFailsBeforeReadingIt() {
        fixture("queued-running-fails").use { h ->
            val firstSeen = CompletableFuture<Unit>()
            val release = CompletableFuture<Unit>()
            h.gateway.masterTurn = master@{ request, onEvent ->
                val prompt = promptOf(request) ?: return@master false
                if (prompt.optString("kind") != "message") return@master false
                when (prompt.optString("text")) {
                    "第一句" -> {
                        firstSeen.complete(Unit)
                        release.get(15, TimeUnit.SECONDS)
                        throw com.mindtravel.reduction.runtime.api.model.ModelFailure(
                            com.mindtravel.reduction.runtime.api.model.ModelFailureKind.PROVIDER_FAILURE, "上游断开")
                    }
                    "第二句" -> { emitReply(onEvent, "第二句单独答。"); true }
                    else -> false
                }
            }
            h.submit("第一句")
            firstSeen.get(15, TimeUnit.SECONDS)
            h.submit("第二句")
            val runtime = h.runtime()
            h.await("second message reached the running turn inbox") {
                runtime.inbox.messages(runtime.masterId, SessionBox.nextStep)
                    .any { it.message().optString("content").contains("\"text\":\"第二句\"") }
            }
            release.complete(Unit)
            // The failed turn never read the follow-up and left the master stopped: it must still be answered.
            h.await("second message answered on its own", timeoutMs = 15_000) {
                h.assistantRows().any { it.getString("content") == "第二句单独答。" }
            }
            h.await("chat idle", timeoutMs = 10_000) { !h.conversation.isBusy() }
            val second = h.rows().single { it.getString("role") == "user" && it.getString("content") == "第二句" }
            assertFalse(second.optBoolean("merged", false))
            assertEquals(1, h.assistantRows().count { it.getString("content") == "第二句单独答。" })
        }
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun reportToolCalls(h: Fixture, ticketId: String): Int {
        val history = h.runtime().inbox.messages(workerSessionId(ticketId), SessionBox.history).map { it.message() }
        return history.sumOf { row ->
            val calls = row.optJSONArray("toolCalls") ?: return@sumOf 0
            (0 until calls.length()).count { calls.getJSONObject(it).optString("name") == "orchestrator_report" }
        }
    }

    private fun readyReport(summary: String, vararg deliverables: Pair<String, String>): JSONObject =
        JSONObject().put("state", "ready").put("summary", summary).put("deliverables",
            JSONArray(deliverables.map { (kind, name) -> JSONObject().put("kind", kind).put("name", name) }))

    private fun pauseAfterRound(round: Int): Pair<CompletableFuture<Unit>, (Int) -> Unit> {
        val release = CompletableFuture<Unit>()
        return release to { current -> if (current >= round) release.get(15, TimeUnit.SECONDS) }
    }

    /**
     * docs/plugin/harness/superagent-delivery.md DV01 and ticket-workspace.md TW05: the report checks
     * the ticket's current primary workspace, not the hidden internal root, another workspace or the draft.
     */
    @Test fun dv01TheReportVerifiesTheTicketsPrimaryWorkspaceNotTheInternalRoot() {
        val lab = folder.newFolder("dv01-lab").canonicalFile
        val papers = folder.newFolder("dv01-papers").canonicalFile
        val primaryBytes = "primary workspace deliverable\n".toByteArray()
        File(lab, "shared.txt").writeBytes(primaryBytes)
        File(papers, "shared.txt").writeText("secondary workspace")
        fixture("dv01-report", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.beta.root.mkdirs()
            File(h.beta.root, "shared.txt").writeText("internal beta root")
            h.gateway.acceptWorkspaces = listOf("lab", "papers")
            h.gateway.echoWorkerSummary = true
            val first = CompletableFuture<Unit>()
            h.gateway.workerBeforeRound = { if (it == 1) first.get(15, TimeUnit.SECONDS) }
            h.gateway.workerReport = readyReport("报告已经写好", "file" to "shared.txt")
            h.gateway.workerGate.countDown()
            h.submit("在工作区根目录保存成果")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            val draft = File(requireNotNull(ticket.execution).directory).apply { mkdirs() }
            File(draft, "shared.txt").writeText("draft folder")
            first.complete(Unit)
            h.await("worker result line") { h.resultRows().size == 1 }

            val storedTicket = requireNotNull(h.runtime().store.tickets.get(ticket.id))
            assertEquals("completed", storedTicket.ended?.outcome)
            val report = requireNotNull(latestReport(storedTicket))
            val verified = requireNotNull(h.runtime().store.get(ReportDeliverables.storeKey(ticket.id, report.at)) as? JSONArray)
            val item = verified.getJSONObject(0)
            assertEquals("file", item.getString("kind"))
            assertEquals("shared.txt", item.getString("name"))
            assertEquals(primaryBytes.size.toLong(), item.getLong("size"))
            assertEquals(sha256(primaryBytes), item.getString("sha256"))
            assertTrue(primaryBytes.contentEquals(File(lab, "shared.txt").readBytes()))
            assertEquals("secondary workspace", File(papers, "shared.txt").readText())
            assertEquals("internal beta root", File(h.beta.root, "shared.txt").readText())
            assertEquals("draft folder", File(draft, "shared.txt").readText())
            val line = h.resultRows().single()
            assertTrue(line.getString("content"), line.getString("content").contains(ReportDeliverables.HEADING))
            assertTrue(line.getString("content"), line.getString("content").contains(
                "文件：shared.txt（工作区文件夹，${primaryBytes.size} 字节）"))
            assertEquals("the first valid declaration passed without a retry", 1, reportToolCalls(h, ticket.id))
        }
    }

    /**
     * docs/plugin/harness/ticket-workspace.md TW05 and superagent-delivery.md DV02: a file present only
     * in another workspace, the hidden root or the draft is not searched, copied or accepted.
     */
    @Test fun dv02AFileOutsideThePrimaryWorkspaceIsRefusedWithTheCheckedWorkspaceName() {
        val lab = folder.newFolder("dv02-lab").canonicalFile
        val papers = folder.newFolder("dv02-papers").canonicalFile
        File(papers, "shared.txt").writeText("secondary workspace")
        fixture("dv02-other-workspace", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.beta.root.mkdirs()
            File(h.beta.root, "shared.txt").writeText("internal beta root")
            h.gateway.acceptWorkspaces = listOf("lab", "papers")
            val first = CompletableFuture<Unit>()
            val (release, hook) = pauseAfterRound(2)
            h.gateway.workerBeforeRound = { round -> if (round == 1) first.get(15, TimeUnit.SECONDS) else hook(round) }
            h.gateway.workerReport = readyReport("报告已经写好", "file" to "shared.txt")
            h.gateway.workerGate.countDown()
            h.submit("交付 shared.txt")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            File(requireNotNull(ticket.execution).directory).apply { mkdirs() }.let { File(it, "shared.txt").writeText("draft folder") }
            first.complete(Unit)
            try {
                h.await("the worker received the refusal") { h.gateway.workerToolResults.isNotEmpty() }
                val refusal = h.gateway.workerToolResults.last()
                assertTrue(refusal, refusal.contains("工作区「lab」文件夹里没有这个文件"))
                assertFalse("the refusal must not expose an internal absolute path: $refusal", refusal.contains(lab.path))
                assertFalse(h.resultRows().any { it.getString("content").contains(ReportDeliverables.HEADING) })
                assertNull(h.runtime().store.tickets.get(ticket.id)?.ended)
            } finally { release.complete(Unit) }
        }
    }

    /** DV02: empty files, traversal and symlinks are refused; none of those declarations completes the ticket. */
    @Test fun dv02EmptyTraversalAndSymlinkDeclarationsNeverCompleteTheTicket() {
        val lab = folder.newFolder("dv02-bad-lab").canonicalFile
        val outside = folder.newFile("dv02-outside.txt").apply { writeText("outside bytes") }
        File(lab, "empty.txt").writeText("")
        java.nio.file.Files.createSymbolicLink(File(lab, "link.txt").toPath(), outside.toPath())
        fixture("dv02-bad", directories = listOf(AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            val (release, hook) = pauseAfterRound(4)
            h.gateway.workerBeforeRound = hook
            h.gateway.workerReportPlan = { round ->
                when (round) {
                    1 -> readyReport("空文件", "file" to "empty.txt")
                    2 -> readyReport("越界路径", "file" to "../dv02-outside.txt")
                    3 -> readyReport("符号链接", "file" to "link.txt")
                    else -> JSONObject().put("state", "progress").put("summary", "仍在处理")
                }
            }
            h.gateway.workerGate.countDown()
            h.submit("交付一个文件")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            try {
                h.await("three refusals") { h.gateway.workerToolResults.toSet().size >= 3 }
                val refusals = h.gateway.workerToolResults.toSet()
                assertTrue(refusals.toString(), refusals.any { it.contains("工作区「lab」文件夹里没有这个文件") || it.contains("文件是空的") })
                assertTrue(refusals.toString(), refusals.any { it.contains("路径必须是工作区文件夹内的相对路径") })
                assertTrue(refusals.toString(), refusals.any { it.contains("文件是空的") })
                assertNull("no refused declaration may complete the ticket", h.runtime().store.tickets.get(ticket.id)?.ended)
                assertFalse(h.resultRows().any { it.getString("content").contains(ReportDeliverables.HEADING) })
            } finally { release.complete(Unit) }
        }
    }

    /** DV04: a read-only primary refuses a file but accepts a draft attachment. */
    @Test fun dv04ReadOnlyPrimaryRefusesAFileAndThenAcceptsDraftAttachment() {
        val lab = folder.newFolder("dv04-lab").canonicalFile
        File(lab, "result.txt").writeText("already in read-only workspace")
        fixture("dv04-readonly", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.READ, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            val first = CompletableFuture<Unit>()
            h.gateway.workerBeforeRound = { if (it == 1) first.get(15, TimeUnit.SECONDS) }
            h.gateway.workerReportPlan = { round ->
                when (round) {
                    1 -> readyReport("声明主工作区的文件", "file" to "result.txt")
                    else -> readyReport("改用草稿附件", "attachment" to "result.md")
                }
            }
            h.gateway.workerGate.countDown()
            h.submit("交付成果")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            val draft = File(requireNotNull(ticket.execution).directory).apply { mkdirs() }
            val draftBytes = "# draft attachment\n".toByteArray()
            File(draft, "result.md").writeBytes(draftBytes)
            first.complete(Unit)
            h.await("worker result line") { h.resultRows().size == 1 }

            val refusal = h.gateway.workerToolResults.first { it.contains("交付物") }
            assertTrue(refusal, refusal.contains("工作区「lab」只读"))
            assertTrue(refusal, refusal.contains("attachment"))
            val storedTicket = requireNotNull(h.runtime().store.tickets.get(ticket.id))
            assertEquals("completed", storedTicket.ended?.outcome)
            val report = requireNotNull(latestReport(storedTicket))
            val item = requireNotNull(h.runtime().store.get(ReportDeliverables.storeKey(ticket.id, report.at)) as? JSONArray).getJSONObject(0)
            assertEquals("attachment", item.getString("kind"))
            assertEquals("result.md", item.getString("name"))
            assertEquals(draftBytes.size.toLong(), item.getLong("size"))
            assertEquals(sha256(draftBytes), item.getString("sha256"))
            assertEquals("already in read-only workspace", File(lab, "result.txt").readText())
            assertEquals(2, reportToolCalls(h, ticket.id))
        }
    }

    /**
     * TW11 and DV02: revoking the named workspace refuses the report instead of falling back to the draft.
     */
    @Test fun tw11RevokedWorkspaceRefusesTheReportInsteadOfFallingBackToTheDraft() {
        val lab = folder.newFolder("dv02-revoked-lab").canonicalFile
        File(lab, "shared.txt").writeText("primary bytes")
        fixture("dv02-revoked", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            val first = CompletableFuture<Unit>()
            val (release, hook) = pauseAfterRound(2)
            h.gateway.workerBeforeRound = { round -> if (round == 1) first.get(15, TimeUnit.SECONDS) else hook(round) }
            h.gateway.workerReport = readyReport("报告已经写好", "file" to "shared.txt")
            h.gateway.workerGate.countDown()
            h.submit("交付 shared.txt")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            val runtime = h.runtime()
            val workerSession = workerSessionId(ticket.id)
            h.await("worker started") { h.gateway.workerRounds.get() >= 1 }
            File(requireNotNull(ticket.execution).directory).apply { mkdirs() }.let { File(it, "shared.txt").writeText("draft copy") }
            h.settings = h.settings.copy(agentDirectories = emptyList())
            first.complete(Unit)
            try {
                h.await("the revoked report does not complete") {
                    h.gateway.workerToolResults.isNotEmpty() ||
                        runtime.store.tickets.get(ticket.id)?.ended != null ||
                        runtime.inbox.state(workerSession, "turn-status")?.contains("failed") == true ||
                        !runtime.sessions.running(workerSession)
                }
                h.gateway.workerToolResults.firstOrNull { it.contains("交付物") }?.let { refusal ->
                    assertTrue(refusal, refusal.contains("任务的工作区「lab」已不存在或未授权"))
                    assertFalse(refusal, refusal.contains(lab.path))
                }
                assertFalse("a revoked workspace report may not complete",
                    runtime.store.tickets.get(ticket.id)?.ended?.outcome == "completed")
                assertTrue(h.resultRows().isEmpty())
            } finally { release.complete(Unit) }
        }
    }

    /**
     * The report resolves the current mapping at verification time: an old-path declaration is refused,
     * and a file in the newly mapped folder passes with the new bytes and digest.
     */
    @Test fun dv02ReboundWorkspaceUsesTheCurrentFolderAndNeverTheOldOne() {
        val oldLab = folder.newFolder("dv02-old-lab").canonicalFile
        val papers = folder.newFolder("dv02-papers-lab").canonicalFile
        File(oldLab, "old-only.txt").writeText("old workspace")
        File(oldLab, "shared.txt").writeText("old shared")
        val newBytes = "new workspace shared\n".toByteArray()
        File(papers, "shared.txt").writeBytes(newBytes)
        fixture("dv02-rebind", directories = listOf(
            AgentDirectory(oldLab.path, WorkspacePermission.WRITE, projectId = "lab"),
            AgentDirectory(papers.path, WorkspacePermission.WRITE, projectId = "papers"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            val first = CompletableFuture<Unit>()
            h.gateway.workerBeforeRound = { if (it == 1) first.get(15, TimeUnit.SECONDS) }
            h.gateway.workerReportPlan = { round ->
                when (round) {
                    1 -> readyReport("旧目录里的文件", "file" to "old-only.txt")
                    else -> readyReport("新目录里的文件", "file" to "shared.txt")
                }
            }
            h.gateway.workerGate.countDown()
            h.submit("交付文件")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("worker started") { h.gateway.workerRounds.get() >= 1 }
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.await("dispatch route saved") { h.masterToolResults().any { it.contains("\"decision\":\"accept\"") } }
            val workspaces = TicketListStore(File(h.data, "native-runtime/ticket-workspaces.json"), "ticket-workspaces.json")
            h.await("ticket workspace recorded") { workspaces.read(ticket.id) == listOf("lab") }
            workspaces.write(ticket.id, listOf("papers"))
            assertEquals("sidecar write is readable", listOf("papers"), workspaces.read(ticket.id))
            first.complete(Unit)
            h.await("worker result line after the old-path refusal") {
                h.gateway.workerToolResults.any { it.contains("交付物") } && h.resultRows().size == 1
            }

            val refusal = h.gateway.workerToolResults.first { it.contains("交付物") }

            assertTrue(refusal, refusal.contains("工作区「papers」文件夹里没有这个文件"))
            val storedTicket = requireNotNull(h.runtime().store.tickets.get(ticket.id))
            assertEquals("completed", storedTicket.ended?.outcome)
            val report = requireNotNull(latestReport(storedTicket))
            val item = requireNotNull(h.runtime().store.get(ReportDeliverables.storeKey(ticket.id, report.at)) as? JSONArray).getJSONObject(0)
            assertEquals("shared.txt", item.getString("name"))
            assertEquals(newBytes.size.toLong(), item.getLong("size"))
            assertEquals(sha256(newBytes), item.getString("sha256"))
            assertEquals("old shared", File(oldLab, "shared.txt").readText())
            assertEquals(2, reportToolCalls(h, ticket.id))
        }
    }

    /** A ticket naming a workspace that is no longer authorized refuses instead of checking the draft. */
    @Test fun dv02AnUnavailableNamedWorkspaceRefusesWithoutCheckingTheDraft() {
        val lab = folder.newFolder("dv02-unavailable-lab").canonicalFile
        File(lab, "shared.txt").writeText("primary bytes")
        fixture("dv02-unavailable", directories = listOf(
            AgentDirectory(lab.path, WorkspacePermission.WRITE, projectId = "lab"))).use { h ->
            h.gateway.acceptWorkspaces = listOf("lab")
            val first = CompletableFuture<Unit>()
            val (release, hook) = pauseAfterRound(2)
            h.gateway.workerBeforeRound = { round -> if (round == 1) first.get(15, TimeUnit.SECONDS) else hook(round) }
            h.gateway.workerReport = readyReport("报告已经写好", "file" to "shared.txt")
            h.gateway.workerGate.countDown()
            h.submit("交付 shared.txt")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("worker started") { h.gateway.workerRounds.get() >= 1 }
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.await("dispatch route saved") { h.masterToolResults().any { it.contains("\"decision\":\"accept\"") } }
            File(requireNotNull(ticket.execution).directory).apply { mkdirs() }.let { File(it, "shared.txt").writeText("draft copy") }
            val workspaces = TicketListStore(File(h.data, "native-runtime/ticket-workspaces.json"), "ticket-workspaces.json")
            h.await("ticket workspace recorded") { workspaces.read(ticket.id) == listOf("lab") }
            workspaces.write(ticket.id, listOf("missing"))
            first.complete(Unit)
            try {
                h.await("the worker received the refusal") { h.gateway.workerToolResults.isNotEmpty() }
                val refusal = h.gateway.workerToolResults.last()
                assertTrue(refusal, refusal.contains("任务的工作区「missing」已不存在或未授权"))
                assertFalse(refusal, refusal.contains(lab.path))
                assertNull(h.runtime().store.tickets.get(ticket.id)?.ended)
                assertTrue(h.resultRows().isEmpty())
            } finally { release.complete(Unit) }
        }
    }

    @Test fun stoppingWaitsForTheWorkerProcessToExit() {
        fixture("stop-waits").use { h ->
            val block = CompletableFuture<Unit>()
            h.gateway.workerBlock = block
            h.submit("先做一件事")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("first dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.await("worker turn started") { h.gateway.workerUserMessages.isNotEmpty() }
            h.gateway.scriptedTurn = { prompt ->
                if (prompt.optString("text") == "停止它")
                    MasterTurn(routeStopDecision(prompt, ticket.id), "已停止。", "已停止。")
                else null
            }
            h.submit("停止它")
            h.await("ticket marked stopped") { h.runtime().store.tickets.get(ticket.id)?.ended?.outcome == "stopped" }
            val exit = h.runtime().executor.whenStopped(ticket.id).toCompletableFuture()
            assertFalse("the worker process has not exited yet", exit.isDone)
            assertTrue("the master is still waiting for the stop receipt", h.conversation.isBusy())
            assertFalse("stop must not report completion while the worker is still running",
                h.assistantRows().any { it.getString("content").contains("已停止") })
            val evidence = JSONObject().put("waitingForExit", !exit.isDone && h.conversation.isBusy() &&
                h.assistantRows().none { it.getString("content").contains("已停止") })
            block.complete(Unit)
            h.await("stop answer after process exit") { h.assistantRows().any { it.getString("content").contains("已停止") } }
            File("build/ticket-stop.json").apply { parentFile.mkdirs() }
                .writeText(evidence.put("stoppedAfterExit", true).toString())
        }
    }

}
