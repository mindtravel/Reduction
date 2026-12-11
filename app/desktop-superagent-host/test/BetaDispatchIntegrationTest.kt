package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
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
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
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
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceFilePolicy
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellBinding
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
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
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Dispatch, follow-ups and worker results through the real beta runtime and a fake gateway. */
class BetaDispatchIntegrationTest {
    @get:Rule val folder = TemporaryFolder()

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

    private class Gateway : ChatGateway {
        val masterSystemPrompts = CopyOnWriteArrayList<String>()
        val workerSystemPrompts = CopyOnWriteArrayList<String>()
        /** Every message a worker's request carried, so a test can see what the worker was told. */
        val workerRequests = CopyOnWriteArrayList<String>()
        /** The names a worker was offered, and what its first read of its own ticket returned. */
        val workerTools = CopyOnWriteArrayList<List<String>>()
        val workerToolResults = CopyOnWriteArrayList<String>()
        @Volatile var workerReadsTicketFirst = false
        /** A host tool the worker calls in its first round, with these arguments. */
        @Volatile var workerCallsFirst: Pair<String, String>? = null
        val masterMessages = CopyOnWriteArrayList<String>()
        val masterImages = CopyOnWriteArrayList<List<ChatImage>>()
        val masterTools = CopyOnWriteArrayList<List<String>>()
        val workerGate = CountDownLatch(1)
        val workerRounds = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var workerMalformedFirst = false
        @Volatile var workerFailure: Throwable? = null
        @Volatile var workerReport: JSONObject? = null
        @Volatile var echoWorkerSummary = false
        @Volatile var stopOnFollowUp = false
        @Volatile var followUpAware = false

        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            val system = request.messages.firstOrNull { it.role == Role.SYSTEM }?.content.orEmpty()
            val lastUser = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
            if (system == betaMasterPrompt()) {
                masterSystemPrompts += system
                masterMessages += lastUser
                masterImages += request.messages.lastOrNull { it.role == Role.USER }?.images.orEmpty()
                masterTools += request.tools.map { it.name }
                val prompt = runCatching { JSONObject(lastUser) }.getOrNull()
                when {
                    lastUser.contains("\"kind\":\"worker_report\"") -> {
                        if (echoWorkerSummary) {
                            val summary = prompt?.optString("summary").orEmpty().ifBlank { "第一张卡可以合并。" }
                            submit(onEvent, summary, summary, summary)
                        } else submit(onEvent, "第一张卡可以合并。", "整理完成。", "整理完成：第一张卡可以合并。")
                    }
                    stopOnFollowUp && prompt?.has("delivered_to") == true -> {
                        val ticketId = prompt.getJSONArray("delivered_to").getJSONObject(0).getString("ticket_id")
                        routeStop(onEvent, prompt.getString("trigger_id"), ticketId)
                        submit(onEvent, "已停止。", "已停止。")
                    }
                    followUpAware && prompt?.has("delivered_to") == true -> {
                        val title = prompt.getJSONArray("delivered_to").getJSONObject(0).getString("title")
                        submit(onEvent, "已更新到工单《$title》。", "已更新。")
                    }
                    else -> {
                        val trigger = JSONObject(lastUser).getString("trigger_id")
                        routeAccept(onEvent, trigger)
                        submit(onEvent, if (JSONObject(lastUser).has("delivered_to"))
                            "收到后续要求，已经交给正在做的工单。" else "已派工：先出整理清单。",
                            if (JSONObject(lastUser).has("delivered_to")) "收到后续要求。" else "已派工。")
                    }
                }
            } else {
                workerSystemPrompts += system
                workerRequests += request.messages.joinToString("\n") { it.content.orEmpty() }
                workerTools += request.tools.map { it.name }
                request.messages.filter { it.role == Role.TOOL }.forEach { workerToolResults += it.content.orEmpty() }
                runCatching { workerGate.await(10, TimeUnit.SECONDS) }
                workerFailure?.let { throw it }
                val round = workerRounds.incrementAndGet()
                val first = workerCallsFirst
                if (first != null && round == 1) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), first.first, first.second))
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
                    val report = workerReport ?: JSONObject().put("state", "ready").put("summary", "卡片已经整理好。")
                        .put("deliverables", JSONArray())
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
            onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), "orchestrator_route", JSONObject()
                .put("decisions", JSONArray().put(JSONObject()
                    .put("kind", "accept").put("trigger_id", triggerId)
                    .put("title", "整理卡片").put("worktree_name", "organize-cards")
                    .put("acknowledgement", "先给你一份整理清单。"))).toString()))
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

    private inner class Fixture(val name: String, authorized: Boolean = true, writable: Boolean = true,
        private val nativeTools: (CompanyToolCatalog, CancelSignal) -> Unit = { _, _ -> }) : AutoCloseable {
        val data = folder.newFolder(name)
        val config = File(data, "config").apply { mkdirs() }
        val user = File(data, "user").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val history = HistoryRepository(store, File(data, "context")) { null }
        val cards = CardRepository(store, File(data, "card-cache"))
        val gateway = Gateway()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val announcements = CopyOnWriteArrayList<Pair<String, String>>()
        val beta = DesktopBetaWorkspace(data)
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        val settings = AppSettings(
            agentDirectories = if (authorized) listOf(AgentDirectory(user.path, writable = writable, projectId = "demo")) else emptyList(),
            roleModels = RoleModels(profile, profile, profile))
        private val settingsGateway = object : SettingsGateway { override fun load() = settings }
        private val emitter = object : EventSink { override fun emit(event: NativeEvent) = Unit }
        private val ended = mutableMapOf<String, () -> Unit>()
        private val speech = object : SpeechController {
            override fun open(id: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, onEnd: () -> Unit) { ended[id] = onEnd }
            override fun push(id: String, text: String) = Unit
            override fun restart(id: String) = Unit
            override fun close(id: String) { ended.remove(id)?.invoke() }
            override fun stop(notify: Boolean) = Unit
        }
        val memos = com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore(store)
        private val memoTool = com.mindtravel.reduction.plugin.standard.tasks.tools.MemoTool(memos,
            object : EventSink { override fun emit(event: NativeEvent) = Unit })
        lateinit var conversation: Conversation
        private lateinit var host: BetaConversationHost
        private lateinit var owner: DesktopSuperAgent
        private lateinit var harness: DesktopTaskHarnessHolder

        init {
            host = BetaConversationHost({ conversation })
            owner = DesktopSuperAgent(
                authority = DesktopHostAuthority({ settings }, Any(), object : DesktopPeerAuthority {
                    override fun current(): String? = null
                    override fun <T> withCurrent(action: (String?) -> T): T = action(null)
                }),
                conversations = DesktopHostConversations(gateway, host.relay),
                storage = DesktopHostStorage(data, config, store, cards, desktopPublicPrivacy(),
                    CardSources(File(config, "mounts.json"))),
                diagnostics = DesktopHostDiagnostics(
                    DiagnosticLog(File(data, "diagnostics"), "beta-dispatch", freeSpace = { Long.MAX_VALUE }), {}),
                execution = DesktopHostExecution(platform(user)),
                tools = DesktopHostTools(nativeTools, memoTool = memoTool),
            )
            harness = DesktopTaskHarnessHolder(desktopSuperAgentHarness { owner })
            val engine = host.engine {
                val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
                host.relay.attach(runtime.masterId, runtime.sessions, runtime.inbox, runtime.lifetime)
                BetaConversationRuntime(runtime.masterId, runtime.sessions, runtime)
            }
            val chat = ChatController(
                settingsGateway, engine,
                capabilities = { _, _, _, _, _ -> AssistantTurnCapabilities(cardsThroughWorkspace = true) },
                consultation = { _, _, _ -> error("No consultation") },
                onWorkspaceQuestion = { _, _, _, _, _, _ -> error("No workspace question") },
                speech = speech, say = {}, emitter = emitter, scope = scope)
            conversation = Conversation(settingsGateway, history, cards,
                com.mindtravel.reduction.plugin.skill.PromptPack, chat, emitter, { "2026-12-10" }).also {
                it.onWorkspaceDelivery = { id, text -> announcements += id to text }
            }
        }

        fun runtime(): WorkspaceRuntime = owner.runtimeFor(DesktopBetaWorkspace.ID)

        fun setPrepare(command: String) {
            val runtime = runtime()
            runtime.command {
                val settings = runtime.store.settings()
                runtime.store.saveSettings(settings.copy(executor = settings.executor.copy(prepare = command)))
            }.join()
        }

        fun assistantBinding() = harness.value.bindAssistant(null, "binding",
            AssistantWorkspaceAccess(false, false, emptyList()), ConversationDeliveryProtocol.DESKTOP)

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

        override fun close() {
            runCatching { gateway.workerGate.countDown() }
            runCatching { owner.close() }
            runCatching { scope.cancel() }
        }
    }

    private class DesktopTaskHarnessHolder(val value: com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness)

    private fun fixture(name: String, authorized: Boolean = true, writable: Boolean = true,
                        nativeTools: (CompanyToolCatalog, CancelSignal) -> Unit = { _, _ -> }): Fixture =
        Fixture(name, authorized, writable, nativeTools)

    private val shellPolicy = object : WorkspaceFilePolicy {
        override fun requireBinding() = Unit
        override fun requireFile(file: File): File = file
        override fun requireWritable(file: File): File = file
        override fun requireSnapshotFile(file: File) = Unit
        override fun shellBinding() = WorkspaceShellBinding(true, {}, { true })
    }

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

    @Test fun followUpAttachmentReachesTheLiveTicket() {
        fixture("followup-attachment").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }

            val body = "后续补充：按这份附件继续。"
            h.submitAttachment("再按这个附件整理", "followup.md", body)
            val followUpMessage = h.rows().last { it.getString("role") == "user" }.getString("id")
            val followUpTrigger = triggerOf(h, followUpMessage)
            h.await("follow-up reached the live ticket") {
                h.runtime().store.tickets.get(ticket.id)?.inputs?.any { it.triggerId == followUpTrigger } == true
            }
            h.await("master saw the follow-up") {
                h.gateway.masterMessages.any { JSONObject(it).optString("trigger_id") == followUpTrigger }
            }
            h.await("follow-up answer saved") {
                h.assistantRows().any { it.getString("content").contains("收到后续要求") }
            }
            assertEquals(1, h.tickets().size)

            val trigger = requireNotNull(h.runtime().store.triggers.get(followUpTrigger))
            val manifest = trigger.meta["attachments"] as List<*>
            assertEquals("followup.md", (manifest.single() as Map<*, *>)["name"])
            val prompt = h.gateway.masterMessages.map(::JSONObject)
                .first { it.optString("trigger_id") == followUpTrigger }
            assertTrue(prompt.has("delivered_to"))
            assertEquals(ticket.id, prompt.getJSONArray("delivered_to").getJSONObject(0).getString("ticket_id"))
            assertEquals("followup.md", prompt.getJSONArray("attachments").getString(0))
        }
    }

    @Test fun followUpUpdatesTheNamedTicketWithoutStopOrRedispatch() {
        fixture("followup-updated").use { h ->
            h.gateway.followUpAware = true
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }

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
            assertTrue("the follow-up must name the ticket it updates", prompt.has("delivered_to"))
            val delivered = prompt.getJSONArray("delivered_to").getJSONObject(0)
            assertEquals(ticket.id, delivered.getString("ticket_id"))
            assertEquals("整理卡片", delivered.getString("title"))
            assertTrue("the delivered ticket state must be readable", delivered.getString("state").isNotBlank())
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
     * docs/plugin/harness/superagent-beta.md, "谁能做什么": the ticket tells the worker where things
     * are. The worker lands in the harness's own empty folder, so the folders the person authorized
     * must be named to it, each with the path its shell sees and whether it may write there.
     */
    @Test fun theWorkerIsToldEveryAuthorizedFolderByNameAndPath() {
        fixture("folders").use { h ->
            h.submit("汇总里面的资料写一个卡片")
            h.await("the worker ran") { h.gateway.workerRequests.isNotEmpty() }
            val told = h.gateway.workerRequests.first()
            assertTrue("the worker was not told the folder's name: $told", told.contains("demo"))
            assertTrue("the worker was not told where the folder is mounted: $told", told.contains("/workspace-roots/0"))
            assertTrue("the worker was not told it may write there: $told", Regex("/workspace-roots/0[^\\n]*(可写|writable)").containsMatchIn(told))
        }
    }

    @Test fun aReadOnlyAuthorizedFolderIsToldItIsReadOnly() {
        fixture("folders-read-only", writable = false).use { h ->
            h.submit("读一下里面的资料")
            h.await("the worker ran") { h.gateway.workerRequests.isNotEmpty() }
            val told = h.gateway.workerRequests.first()
            val line = told.lineSequence().first { it.startsWith("- DSH_SUPERAGENT_FOLDERS =") }
            assertTrue("the worker was not told the folder's name: $line", line.contains("demo"))
            assertTrue("the worker was not told its path: $line", line.contains("/workspace-roots/0"))
            assertTrue("the worker was not told the folder is read-only: $line", line.contains("/workspace-roots/0 (read-only)"))
            assertFalse("a read-only folder was offered as writable: $line", line.contains("/workspace-roots/0 (writable)"))
        }
    }

    @Test fun withNoAuthorizedFolderTheWorkerIsToldThereIsNone() {
        fixture("folders-none", authorized = false).use { h ->
            h.submit("帮我整理卡片")
            h.await("the worker ran") { h.gateway.workerRequests.isNotEmpty() }
            val told = h.gateway.workerRequests.first()
            val line = told.lineSequence().first { it.startsWith("- DSH_SUPERAGENT_FOLDERS =") }
            assertTrue("the worker was not told there is no folder: $line", line.contains("none"))
            assertTrue("the worker was not told what none means: $line", line.lowercase().contains("no folder was authorized"))
            assertFalse("no folder was authorized, yet one was listed: $line", line.contains("/workspace-roots/"))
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
     * Baseline recorded before tools became groups: the master is offered six tools and the
     * worker these twenty-three. The move to groups must not change either set (card_files is
     * not registered by any provider in this build, so it is absent from both sides).
     */
    @Test fun theMasterAndWorkerAreOfferedTheSameToolSetsAsBeforeGroups() {
        fixture("tool-groups-baseline").use { h ->
            h.gateway.workerGate.countDown()
            h.submit("帮我整理卡片")
            h.await("master tools") { h.gateway.masterTools.isNotEmpty() }
            h.await("worker tools") { h.gateway.workerTools.isNotEmpty() }
            assertEquals(
                setOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note",
                    "search_cards", "read_card", "submit_reply"),
                h.gateway.masterTools.first().toSet())
            assertEquals(
                setOf(
                    "orchestrator_read", "orchestrator_ack", "orchestrator_thread_unrelated",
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
        fixture("provider-only-tool", nativeTools = { catalog, _ ->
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

    @Test fun betaHandsTheAssistantNoOldWorkspaceTools() {
        fixture("binding").use { h ->
            val binding = h.assistantBinding()
            assertTrue(binding.tools.isEmpty())
            assertEquals("正文", binding.completeReply("正文"))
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
                "search_cards", "read_card", "submit_reply"), h.gateway.masterTools.single().toSet())
            assertEquals(betaMasterPrompt(), h.gateway.masterSystemPrompts.first())
            assertFalse("the orchestrator must not receive the worker delivery rule",
                h.gateway.masterSystemPrompts.first().contains(ModelText.text("harness/superagent-beta/worker/delivery")))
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
                it.optString("content") == "工具 orchestrator_report 的参数不符合声明" })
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
            assertFalse(line.getString("content").contains("Isolated workspace command unavailable"))
            assertTrue("the master received the host cause", h.gateway.masterMessages.map(::JSONObject).any {
                it.optString("kind") == "worker_report" && it.optString("summary").contains("执行环境没能启动")
            })
        }
    }

    @Test fun modelFailureReachesTheConversationWithItsOwnCause() {
        fixture("model-failure").use { h ->
            h.gateway.workerFailure = IllegalStateException("provider exploded with a stack-like detail")
            h.submit("帮我整理卡片")
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.gateway.workerGate.countDown()
            h.await("model cause in the conversation") {
                h.assistantRows().any { it.getString("content").contains("模型请求失败") }
            }
            val line = h.assistantRows().first { it.getString("content").contains("模型请求失败") }
            assertFalse(line.getString("content").contains("provider exploded"))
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

    @Test fun followUpReachesLiveTicketAndCannotBeAcceptedAgain() {
        fixture("followup").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }
            h.submit("只整理学习卡")
            h.await("follow-up delivered to the ticket") {
                h.runtime().store.tickets.get(ticket.id)?.inputs?.any { it.kind == "trigger" } == true &&
                    h.gateway.masterMessages.size >= 2
            }
            val prompt = h.gateway.masterMessages.map(::JSONObject).first { it.optString("text") == "只整理学习卡" }
            assertTrue(prompt.has("delivered_to"))
            assertEquals(ticket.id, prompt.getJSONArray("delivered_to").getJSONObject(0).getString("ticket_id"))
            assertEquals(1, h.tickets().size)
            val inputs = h.runtime().store.tickets.get(ticket.id)!!.inputs.filter { it.kind == "trigger" }
            assertEquals(1, inputs.size)
            assertEquals(prompt.getString("trigger_id"), inputs.single().triggerId)
            val runtime = h.runtime()
            h.await("refused second accept") {
                runtime.inbox.messages(runtime.masterId, SessionBox.history).map { it.message() }
                    .filter { it.optString("role") == "tool" }
                    .any { it.optString("content").contains("This message reached ticket") }
            }
            h.gateway.workerGate.countDown()
            h.await("ticket ends") { h.runtime().store.tickets.get(ticket.id)?.ended != null }
        }
    }

    @Test fun statusQuestionWhileTheWorkerRunsGetsAReplyWithoutEndingTheTicket() {
        fixture("status-during-work").use { h ->
            h.submit("帮我整理卡片")
            h.await("one ticket") { h.tickets().size == 1 }
            val ticket = h.tickets().single()
            h.await("dispatch answer") { h.assistantRows().any { it.getString("content").contains("已派工") } }

            // The worker is still blocked, so the answer must not wait for the ticket to end.
            h.submit("现在做到哪了？")
            h.await("status answer") {
                h.assistantRows().any { it.getString("content").contains("收到后续要求") }
            }
            assertEquals(1, h.tickets().size)
            assertNull(h.runtime().store.tickets.get(ticket.id)?.ended)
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
            assertFalse(thirdPrompt.has("delivered_to"))
            assertFalse(h.runtime().store.tickets.get(first.id)!!.inputs.any {
                it.kind == "trigger" && it.triggerId == thirdPrompt.getString("trigger_id")
            })
        }
    }
}
