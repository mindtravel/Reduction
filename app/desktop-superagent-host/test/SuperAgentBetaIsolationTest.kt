package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopcommon.host.DesktopTaskHarness
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.plugin.PluginContext
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Two desktops built by the SAME plugin object never share a conversation. Each instance answers
 * with its own gateway and saves only its own reply; the shared factory keeps no per-instance field.
 */
class SuperAgentBetaIsolationTest {
    @get:Rule val folder = TemporaryFolder()

    private val plugin = SuperAgentBetaHarnessPlugin()

    private fun platform(root: File): CompanyPlatform = object : CompanyPlatform {
        override val windows = false
        override val configDir = File(root, "config").apply { mkdirs() }
        override fun localPath(path: String) = File(path)
        override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) = arguments
        override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
        override val cardProgramDirectory: File get() = File(root, "program")
        override val cardPageSlicer = object : CardPageSlicer {
            override fun pageCount(file: File) = 1
            override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = if (page == 1) file.readBytes() else null
        }
        override fun python(script: String, useConfiguredReader: Boolean): Process = error("no python in this test")
        override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
        override fun openFolder(folder: File) = Unit
        override fun startLinuxWorkspaceScope(bootstrap: String): Process = error("no shell in this test")
        override fun workspaceSupervisor(): WorkspaceCommandSupervisor = WorkspaceCommandSupervisor {
            ProcessBuilder("/bin/sh", "-c", "read line; printf '%s' '" +
                "{\"treeExited\":true,\"exitCode\":1,\"stdout\":\"\",\"stderr\":\"\"," +
                "\"stdoutTruncated\":false,\"stderrTruncated\":false,\"cancelled\":false,\"pid\":0,\"pids\":[]}'").start()
        }
    }

    /** Answers every master turn with one structured reply that names its own instance. */
    private class MarkerGateway(private val marker: String) : ChatGateway {
        val masterMessages = CopyOnWriteArrayList<String>()
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            if (request.tools.any { it.name == SubmitReplyTool.NAME }) {
                masterMessages += request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
                val reply = StructuredReply("$marker 已答复。", "$marker 已答复。", "$marker 只回答自己的消息。")
                onEvent(ChatStreamEvent.ToolCallDelta(0, UUID.randomUUID().toString(), SubmitReplyTool.NAME,
                    reply.toJson().toString()))
                onEvent(ChatStreamEvent.Finished("tool_calls"))
                onEvent(ChatStreamEvent.Done)
                return
            }
            onEvent(ChatStreamEvent.Finished("stop"))
            onEvent(ChatStreamEvent.Done)
        }
    }

    private class TestToolPlugins(config: File) : CompanyToolPlugins {
        override val packages = CapabilityPackages(config)
        override fun permits(tool: String) = true
        override fun registerNativeTools(catalog: CompanyToolCatalog) = Unit
    }

    private inner class Instance(name: String) : AutoCloseable {
        private val root = folder.newFolder(name)
        private val data = File(root, "data").apply { mkdirs() }
        private val config = File(root, "config").apply { mkdirs() }
        private val user = File(root, "user").apply { mkdirs() }
        private val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        private val history = HistoryRepository(store, File(data, "context")) { null }
        private val cards = CardRepository(store, File(data, "card-cache"))
        private val diagnostics = DiagnosticLog(File(data, "diagnostics"), "isolation", freeSpace = { Long.MAX_VALUE })
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val ended = java.util.concurrent.ConcurrentHashMap<String, () -> Unit>()
        private val speech = object : SpeechController {
            override fun open(id: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, onEnd: () -> Unit) {
                ended[id] = onEnd
            }
            override fun push(id: String, text: String) = Unit
            override fun restart(id: String) = Unit
            override fun close(id: String) { ended.remove(id)?.invoke() }
            override fun stop(notify: Boolean) { ended.clear() }
        }
        private val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        private val settings = AppSettings(
            agentDirectories = listOf(AgentDirectory(user.path, writable = true, projectId = "demo")),
            roleModels = RoleModels(profile, profile, profile))
        private val settingsGateway = object : SettingsGateway { override fun load() = settings }
        private val emitter = object : EventSink { override fun emit(event: NativeEvent) = Unit }
        val gateway = MarkerGateway(name.uppercase())
        lateinit var conversation: Conversation
            private set
        private val harness: DesktopTaskHarness
        private lateinit var chat: ChatController

        init {
            val services = DesktopHarnessServices(
                data, config, { settings }, Any(), store, cards, desktopPublicPrivacy(), gateway,
                CardSources(File(config, "mounts.json")), diagnostics, { conversation }, { history },
                object : DesktopPeerAuthority {
                    override fun current(): String? = null
                    override fun <T> withCurrent(action: (String?) -> T): T = action(null)
                }, {}, platform(user),
                IntegrationConfig(File(config, "integrations.json"), { it }, { it }),
                TestToolPlugins(config), {},
            )
            val context = PluginContext(CancelSignal(), mapOf(DesktopHarnessServices::class.java to services))
            harness = plugin.create(context)
        }

        /** Builds the chat on the engine this harness instance owns, never on the plugin's fields. */
        fun wire() {
            val engine = requireNotNull(harness.conversation()) { "the beta harness supplied no engine" }
            chat = ChatController(
                settingsGateway, engine,
                capabilities = { _, turn, _, origin, _ ->
                    val binding = harness.bindAssistant(origin, turn, AssistantWorkspaceAccess(false, false, emptyList()),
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

        fun submit(text: String) { assertTrue("message was not accepted", conversation.submit(text)) }

        fun assistantRows(): List<JSONObject> = org.json.JSONArray(conversation.historyJson()).let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it) }.filter { it.getString("role") == "assistant" }
        }

        fun awaitAssistant(timeoutMs: Long = 30_000): JSONObject {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (System.nanoTime() < deadline) {
                assistantRows().lastOrNull()?.let { return it }
                Thread.sleep(25)
            }
            throw AssertionError("Timed out waiting for an assistant reply")
        }

        override fun close() {
            runCatching { harness.close() }
            runCatching { scope.cancel() }
            runCatching { diagnostics.close() }
        }
    }

    @Test fun theSharedPluginCarriesNoPerInstanceState() {
        // The old beta plugin kept mutable conversationOwner/conversationHost fields here; a later
        // create() overwrote them and both harnesses read the last one. Only the constants may stay.
        val mutable = SuperAgentBetaHarnessPlugin::class.java.declaredFields.filterNot { field ->
            field.isSynthetic || java.lang.reflect.Modifier.isStatic(field.modifiers) ||
                java.lang.reflect.Modifier.isFinal(field.modifiers)
        }
        assertEquals(emptyList<java.lang.reflect.Field>(), mutable)
    }

    @Test(timeout = 120_000)
    fun twoInstancesFromOnePluginNeverShareAConversation() {
        val a = Instance("instance-a")
        val b = Instance("instance-b")
        try {
            a.wire()
            b.wire()
            val started = CountDownLatch(1)
            val done = CountDownLatch(2)
            val send = { instance: Instance, text: String ->
                Thread {
                    runCatching {
                        started.await()
                        instance.submit(text)
                    }.also { done.countDown() }
                }.apply { isDaemon = true; start() }
            }
            send(a, "只回答 A 的消息")
            send(b, "只回答 B 的消息")
            started.countDown()
            assertTrue("both submissions must finish", done.await(30, TimeUnit.SECONDS))

            val replyA = a.awaitAssistant().getString("content")
            val replyB = b.awaitAssistant().getString("content")
            assertTrue("A saved its own reply: $replyA", replyA.contains("INSTANCE-A"))
            assertFalse("A must not save B's reply: $replyA", replyA.contains("INSTANCE-B"))
            assertTrue("B saved its own reply: $replyB", replyB.contains("INSTANCE-B"))
            assertFalse("B must not save A's reply: $replyB", replyB.contains("INSTANCE-A"))

            assertTrue("A's master saw its own message", a.gateway.masterMessages.single().contains("只回答 A 的消息"))
            assertTrue("B's master saw its own message", b.gateway.masterMessages.single().contains("只回答 B 的消息"))
            assertFalse("A's master never saw B's message", a.gateway.masterMessages.single().contains("只回答 B 的消息"))
            assertFalse("B's master never saw A's message", b.gateway.masterMessages.single().contains("只回答 A 的消息"))
        } finally {
            a.close()
            b.close()
        }
    }

    @Test(timeout = 120_000)
    fun closingOneInstanceLeavesTheOtherAnswering() {
        val closed = Instance("closed")
        val running = Instance("running")
        try {
            closed.wire()
            running.wire()
            closed.submit("先回答关闭前的问题")
            closed.awaitAssistant()
            closed.close()
            assertEquals(1, closed.assistantRows().size)

            running.submit("关闭另一个后仍然回答")
            val reply = running.awaitAssistant().getString("content")
            assertTrue("the surviving instance answers: $reply", reply.contains("RUNNING"))
        } finally {
            runCatching { closed.close() }
            runCatching { running.close() }
        }
    }
}
