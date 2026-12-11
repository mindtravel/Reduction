package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/** Proves one chat turn reaches the real master session, calls submit_reply and returns its JSON. */
class BetaConversationIntegrationTest {
    @get:Rule val folder = TemporaryFolder()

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
        override fun workspaceSupervisor(): WorkspaceCommandSupervisor = error("no shell in this test")
    }

    private class Gateway : ChatGateway {
        val toolNames = CopyOnWriteArrayList<List<String>>()
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            toolNames += request.tools.map { it.name }
            onEvent(ChatStreamEvent.ToolCallDelta(0, "reply", SubmitReplyTool.NAME,
                JSONObject().put(StructuredReply.SUMMARY, "第一张卡可以合并。")
                    .put(StructuredReply.SPOKEN, "整理好了。")
                    .put(StructuredReply.FULL, "第一张卡可以合并。").toString()))
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }
    }

    private class RecordingCallbacks : ChatCallbacks {
        val completed = mutableListOf<String>()
        val failed = mutableListOf<String>()
        override fun onToken(text: String) = Unit
        override fun onToolStarted(name: String, summary: String, arguments: String) = Unit
        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) = Unit
        override fun onCompleted(text: String) { completed += text }
        override fun onFailed(message: String) { failed += message }
    }

    private fun owner(data: File, config: File, user: File, settings: AppSettings,
                      store: PersonalStore, gateway: ChatGateway): DesktopSuperAgent {
        val beta = DesktopBetaWorkspace(data)
        return DesktopSuperAgent(
            data, config, { settings }, Any(), store, CardRepository(store, File(data, "card-cache")),
            desktopPublicPrivacy(), gateway, CardSources(File(config, "mounts.json")),
            DiagnosticLog(File(data, "diagnostics"), "beta-conversation", freeSpace = { Long.MAX_VALUE }),
            { error("no conversation in this test") }, { error("no history in this test") },
            object : DesktopPeerAuthority {
                override fun current(): String? = null
                override fun <T> withCurrent(action: (String?) -> T): T = action(null)
            }, {}, platform(user), builtinWorkspace = beta,
            stateDirectories = { beta.stateDirectory }, wrapTools = ::betaHarnessTools,
        )
    }

    @Test fun oneTurnCallsSubmitReplyThroughTheRealMasterSession() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val user = folder.newFolder("user")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        val settings = AppSettings(
            agentDirectories = listOf(AgentDirectory(user.path, writable = true, projectId = "demo")),
            roleModels = RoleModels(profile, profile, profile))
        val gateway = Gateway()
        val owner = owner(data, config, user, settings, store, gateway)
        try {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            val callbacks = RecordingCallbacks()
            val engine = BetaConversationEngine { BetaConversationRuntime(runtime.masterId, runtime.sessions,
                runtime, owner.conversationProblem(runtime)) }
            engine.run(ChatRequest("", "test", listOf(ChatMessage(Role.USER, "帮我整理卡片")),
                emptyList(), turnId = "turn-1"), ToolRegistry(emptyList()), callbacks)

            assertEquals(emptyList<String>(), callbacks.failed)
            val reply = StructuredReply.parse(callbacks.completed.single())
            assertEquals(StructuredReply("第一张卡可以合并。", "整理好了。", "第一张卡可以合并。"), reply)
            assertEquals(setOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note",
                "search_cards", "read_card", "submit_reply"), gateway.toolNames.single().toSet())
            val history = runtime.inbox.messages(runtime.masterId, SessionBox.history)
                .map { it.message() }
            assertTrue(history.any { it.optString("role") == "tool" && it.optString("content") == ModelText.text("tool/submit_reply/success") })
        } finally { owner.close() }
    }

    @Test(timeout = 30_000)
    fun missingMasterRoleModelsFailImmediatelyWithTheMissingModel() {
        val data = folder.newFolder("data-unconfigured")
        val config = folder.newFolder("config-unconfigured")
        val user = folder.newFolder("user-unconfigured")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val assistant = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        val unconfigured = RoleModelProfile("deepseek", emptyMap())
        val settings = AppSettings(
            agentDirectories = listOf(AgentDirectory(user.path, writable = true, projectId = "demo")),
            roleModels = RoleModels(assistant, unconfigured, unconfigured))
        val gateway = Gateway()
        val owner = owner(data, config, user, settings, store, gateway)
        try {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            val callbacks = RecordingCallbacks()
            val engine = BetaConversationEngine { BetaConversationRuntime(runtime.masterId, runtime.sessions,
                runtime, owner.conversationProblem(runtime)) }
            val started = System.nanoTime()
            engine.run(ChatRequest("", "test", listOf(ChatMessage(Role.USER, "帮我整理卡片")),
                emptyList(), turnId = "turn-2"), ToolRegistry(emptyList()), callbacks)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

            assertEquals(emptyList<String>(), callbacks.completed)
            assertEquals(listOf("未配置主管和执行者的模型，请在设置中填写后再试。"), callbacks.failed)
            assertTrue("a paused runtime must not make the turn wait (took ${elapsedMs}ms)", elapsedMs < 10_000)
            assertEquals(0, gateway.toolNames.size)
        } finally { owner.close() }
    }
}
