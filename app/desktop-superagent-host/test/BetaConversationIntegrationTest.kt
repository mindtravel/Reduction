package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.TestDesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.chat.SaidLine
import com.mindtravel.reduction.runtime.chat.TestChatCallbacks
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.TestCompanyPlatform
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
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

    private fun platform(root: File): CompanyPlatform = TestCompanyPlatform(root)

    private class Gateway(val omissions:Int = 0) : TestChatGateway() {
        val toolNames = CopyOnWriteArrayList<List<String>>()
        val requirements = CopyOnWriteArrayList<Boolean>()
        override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
            toolNames += request.tools.map { it.name }
            requirements += request.requireTool
            if (requirements.size <= omissions) {
                onEvent(ChatStreamEvent.Content("未提交的正文"))
                onEvent(ChatStreamEvent.Finished("stop"))
                onEvent(ChatStreamEvent.Done)
                return
            }
            if (omissions > 0) {
                assertTrue(request.messages.any { it.role==Role.ASSISTANT && it.content=="未提交的正文" })
                assertEquals(ChatSession.MISSING_TOOL_CALL, request.messages.last().content)
            }
            onEvent(ChatStreamEvent.ToolCallDelta(0, "reply", SubmitReplyTool.NAME,
                JSONObject().put(StructuredReply.SUMMARY, "第一张卡可以合并。")
                    .put(StructuredReply.SPOKEN, "整理好了。")
                    .put(StructuredReply.FULL, "第一张卡可以合并。").toString()))
            onEvent(ChatStreamEvent.Finished("tool_calls"))
            onEvent(ChatStreamEvent.Done)
        }
    }

    private fun owner(data: File, config: File, user: File, settings: AppSettings,
                      store: PersonalStore, gateway: ChatGateway): DesktopSuperAgent {
        return DesktopSuperAgent(
            authority = DesktopHostAuthority({ settings }, Any(), TestDesktopPeerAuthority()),
            conversations = DesktopHostConversations(gateway,
                BetaConversationRelay(conversation = { error("no conversation in this test") })),
            storage = DesktopHostStorage(data, config, store, CardRepository(store, File(data, "card-cache")),
                desktopPublicPrivacy(), CardSources(File(config, "mounts.json"))),
            diagnostics = DesktopHostDiagnostics(
                DiagnosticLog(File(data, "diagnostics"), "beta-conversation", freeSpace = { Long.MAX_VALUE }), {}),
            execution = DesktopHostExecution(platform(user)),
        )
    }

    @Test fun oneTurnCallsSubmitReplyThroughTheRealMasterSession() = checkDelivery(Gateway())

    @Test fun plainAnswerIsCorrectedThroughTheSameChatPolicy() = checkDelivery(Gateway(1))

    /** OB04: a branch answered on the phone joins the master history once, without a model turn. */
    @Test fun phoneBranchJoinsTheMasterHistoryOnce() {
        val data = folder.newFolder("data-branch")
        val config = folder.newFolder("config-branch")
        val user = folder.newFolder("user-branch")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", "main", "fixture-key")))
        val settings = AppSettings(
            agentDirectories = listOf(AgentDirectory(user.path, access = WorkspacePermission.WRITE, projectId = "demo")),
            roleModels = RoleModels(profile, profile, profile))
        val gateway = Gateway()
        val owner = owner(data, config, user, settings, store, gateway)
        try {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            val engine = BetaConversationEngine { BetaConversationRuntime(runtime.masterId, runtime.sessions,
                runtime, owner.conversationProblem(runtime)) }
            val lines = listOf(SaidLine("q-1", Role.USER, "卡片里写了什么", 1L), SaidLine("branch-a-1", Role.ASSISTANT, "写了三件事", 2L))
            assertTrue(engine.remember(lines))
            assertTrue(engine.remember(lines))
            val history = runtime.inbox.messages(runtime.masterId, SessionBox.history).map { it.message() }
            assertEquals(listOf("user" to "卡片里写了什么", "assistant" to "写了三件事"),
                history.filter { it.optString("content") in setOf("卡片里写了什么", "写了三件事") }
                    .map { it.optString("role") to it.optString("content") })
            assertEquals("no model turn", 0, gateway.toolNames.size)
        } finally { owner.close() }
    }

    private fun checkDelivery(gateway: Gateway) {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val user = folder.newFolder("user")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        val settings = AppSettings(
            agentDirectories = listOf(AgentDirectory(user.path, access = WorkspacePermission.WRITE, projectId = "demo")),
            roleModels = RoleModels(profile, profile, profile))
        val owner = owner(data, config, user, settings, store, gateway)
        try {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            val callbacks = TestChatCallbacks()
            val engine = BetaConversationEngine { BetaConversationRuntime(runtime.masterId, runtime.sessions,
                runtime, owner.conversationProblem(runtime)) }
            engine.run(ChatRequest("", "test", listOf(ChatMessage(Role.USER, "帮我整理卡片")),
                emptyList(), turnId = "turn-1"), ToolRegistry(emptyList()), callbacks)

            assertEquals(emptyList<String>(), callbacks.failed)
            val reply = StructuredReply.parse(callbacks.completed.single())
            assertEquals(StructuredReply("第一张卡可以合并。", "整理好了。", "第一张卡可以合并。"), reply)
            assertEquals(setOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note",
                "search_cards", "read_card", "submit_reply", "read", "workspace_summary", "open_settings", "quick_edit"),
                gateway.toolNames.distinct().single().toSet())
            assertEquals("the main chat must require delivery independently of prompt text",List(gateway.omissions + 1){true},gateway.requirements)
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
            agentDirectories = listOf(AgentDirectory(user.path, access = WorkspacePermission.WRITE, projectId = "demo")),
            roleModels = RoleModels(unconfigured, assistant, unconfigured))
        val gateway = Gateway()
        val owner = owner(data, config, user, settings, store, gateway)
        try {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            val callbacks = TestChatCallbacks()
            val engine = BetaConversationEngine { BetaConversationRuntime(runtime.masterId, runtime.sessions,
                runtime, owner.conversationProblem(runtime)) }
            val started = System.nanoTime()
            engine.run(ChatRequest("", "test", listOf(ChatMessage(Role.USER, "帮我整理卡片")),
                emptyList(), turnId = "turn-2"), ToolRegistry(emptyList()), callbacks)
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)

            assertEquals(emptyList<String>(), callbacks.completed)
            assertEquals(listOf("未配置助手和执行者的模型，请在设置中填写后再试。"), callbacks.failed)
            assertTrue("a paused runtime must not make the turn wait (took ${elapsedMs}ms)", elapsedMs < 10_000)
            assertEquals(0, gateway.toolNames.size)
        } finally { owner.close() }
    }
}
