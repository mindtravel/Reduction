package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.ConversationAssembly
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Boots whatever harness the shipped defaults select, through the same assembly the product uses.
 * A changed default that breaks the answer path turns this red before the release check.
 */
class ProductDefaultAssemblyTest {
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
        override fun workspaceSupervisor(): WorkspaceCommandSupervisor = WorkspaceCommandSupervisor { error("no shell in this test") }
    }

    private class NoSpeech : SpeechController {
        override fun open(id: String, diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?, onEnd: () -> Unit) = Unit
        override fun push(id: String, text: String) = Unit
        override fun restart(id: String) = Unit
        override fun close(id: String) = Unit
        override fun stop(notify: Boolean) = Unit
    }

    private class AnsweringGateway(private val done: CountDownLatch) : ChatGateway {
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            if (request.tools.any { it.name == SUBMIT_REPLY }) {
                onEvent(ChatStreamEvent.ToolCallDelta(0, "reply", SUBMIT_REPLY,
                    JSONObject().put("summary", "收到。").put("spoken", "收到。").put("full_reply", "已经收到。").toString()))
                onEvent(ChatStreamEvent.Finished("tool_calls"))
            } else {
                onEvent(ChatStreamEvent.Content("收到。"))
                onEvent(ChatStreamEvent.Finished("stop"))
            }
            onEvent(ChatStreamEvent.Done)
        }
    }

    /**
     * The master routes the user's message with the trigger id it was handed, then answers. What
     * the route tool returned is kept: an unknown trigger means the product assembly never told
     * the harness which saved message this turn answers.
     */
    private class DispatchingGateway(private val done: CountDownLatch) : ChatGateway {
        val routeResults = java.util.concurrent.CopyOnWriteArrayList<String>()
        private val masterRounds = java.util.concurrent.atomic.AtomicInteger()
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            val tools = request.tools.map { it.name }
            val lastUser = request.messages.lastOrNull { it.role == com.mindtravel.reduction.runtime.api.model.Role.USER }?.content.orEmpty()
            val trigger = runCatching { JSONObject(lastUser).optString("trigger_id") }.getOrDefault("")
            request.messages.filter { it.role == com.mindtravel.reduction.runtime.api.model.Role.TOOL }
                .lastOrNull()?.content?.takeIf { "decision" in it || "refused" in it || "Unknown" in it }?.let(routeResults::add)
            when {
                "orchestrator_route" in tools && masterRounds.incrementAndGet() == 1 ->
                    onEvent(ChatStreamEvent.ToolCallDelta(0, "route", "orchestrator_route", JSONObject()
                        .put("decisions", org.json.JSONArray().put(JSONObject().put("kind", "accept")
                            .put("trigger_id", trigger).put("title", "整理卡片").put("worktree_name", "organize-cards")
                            .put("acknowledgement", "先整理一份清单。"))).toString()))
                SUBMIT_REPLY in tools -> {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, "reply", SUBMIT_REPLY,
                        JSONObject().put("summary", "已派工。").put("spoken", "已派工。").toString()))
                    done.countDown()
                }
                else -> onEvent(ChatStreamEvent.ToolCallDelta(0, "report", "orchestrator_report", JSONObject()
                    .put("state", "ready").put("summary", "清单好了。").put("deliverables", org.json.JSONArray()).toString()))
            }
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }
    }

    private class ToolPlugins(config: File) : CompanyToolPlugins {
        override val packages = CapabilityPackages(config)
        override fun permits(tool: String) = false
        override fun registerNativeTools(catalog: CompanyToolCatalog) = Unit
    }

    @Test fun theShippedDefaultHarnessSavesOneAssistantReply() {
        val done = CountDownLatch(1)
        val saved = runThroughTheProductAssembly(AnsweringGateway(done), done, "你好")
        assertEquals("exactly one saved assistant reply", 1, saved.size)
        assertTrue(saved.single().content.isNotBlank())
    }

    /** A message typed into the shipped assembly must be something the master can dispatch. */
    @Test fun aMessageThroughTheShippedAssemblyCanBeDispatchedAsATicket() {
        val done = CountDownLatch(1)
        val gateway = DispatchingGateway(done)
        runThroughTheProductAssembly(gateway, done, "把卡片整理一下")
        val route = gateway.routeResults.firstOrNull()
        assertTrue("the master never saw a route result", route != null)
        assertTrue("the route was refused: $route", "Unknown trigger" !in route!! && "refused" !in route)
        assertTrue("no ticket was created: $route", JSONObject(route).getJSONArray("results")
            .getJSONObject(0).optJSONObject("ticket")?.optString("ticket_id").orEmpty().isNotEmpty())
    }

    private fun runThroughTheProductAssembly(gateway: ChatGateway, done: CountDownLatch,
                                             message: String): List<HistoryRepository.Entry> {
        val root = folder.newFolder()
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val cards = CardRepository(store, File(data, "cards"))
        val history = HistoryRepository(store, File(data, "context"))
        val log = DiagnosticLog(File(data, "diagnostics"), "product-default", freeSpace = { Long.MAX_VALUE })
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        val settings = AppSettings(roleModels = RoleModels(profile, profile, profile))
        val settingsGateway = object : SettingsGateway { override fun load() = settings }
        val errors = mutableListOf<String>()
        val events = object : EventSink {
            override fun emit(event: NativeEvent) {
                when (event) {
                    is NativeEvent.ChatDone -> done.countDown()
                    is NativeEvent.ChatError -> errors.add(event.message)
                    else -> Unit
                }
            }
            override fun onError(id: String, message: String) { errors.add(message) }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val toolPlugins = ToolPlugins(config)
        val integration = IntegrationConfig(File(config, "integrations.json"), { it }, { it })
        val peer = object : DesktopPeerAuthority {
            override fun current(): String? = null
            override fun <T> withCurrent(action: (String?) -> T): T = action(null)
        }
        val assembly = ConversationAssembly(
            harnessId = DesktopDefaults.taskHarness,
            data = data,
            settings = settingsGateway,
            history = history,
            cards = cards,
            prompts = PromptPack,
            gateway = gateway,
            emitter = events,
            speech = NoSpeech(),
            say = { _: Cue -> },
            scope = scope,
            today = { "2026-12-01" },
            services = { conversation, historyProvider ->
                DesktopHarnessServices(
                    data, config, { settings }, Any(), store, cards, desktopPublicPrivacy(),
                    gateway, CardSources(File(config, "mounts.json")), log,
                    conversation, historyProvider, peer, { message -> errors.add(message) }, platform(root),
                    integration, toolPlugins, {},
                )
            },
        )
        try {
            assembly.open()
            assertTrue("the message was rejected", assembly.conversation.submit(message))
            assertTrue("no reply event: $errors", done.await(30, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
            var saved = emptyList<HistoryRepository.Entry>()
            while (System.nanoTime() < deadline) {
                var snapshot: HistoryRepository.Snapshot? = null
                HistoryRepository(PersonalStore(JdbcLedger(File(data, "personal.sqlite3"))), File(data, "independent")) { null }
                    .load { snapshot = it }
                saved = snapshot!!.entries.filter { it.role == "assistant" && it.content.isNotBlank() }
                if (saved.isNotEmpty()) break
                Thread.sleep(20)
            }
            assertTrue("the turn reported an error: $errors", errors.isEmpty())
            return saved
        } finally {
            runCatching { assembly.harness.close() }
            scope.cancel()
            log.close()
        }
    }

    private companion object {
        const val SUBMIT_REPLY = "submit_reply"
    }
}
