package com.mindtravel.reduction.checks.desktopwindows.computeruse

import com.mindtravel.reduction.app.desktopcommon.host.ConversationAssembly
import com.mindtravel.reduction.app.desktopcommon.host.DesktopHarnessServices
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktophost.host.DesktopMcp
import com.mindtravel.reduction.app.desktophost.host.McpApproval
import com.mindtravel.reduction.app.desktophost.host.McpReply
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins
import com.mindtravel.reduction.app.desktopsuperagent.host.betaMasterPrompt
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.skill.PromptPack
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.audio.TestSpeechController
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.AuthorizedRoot
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.SandboxResult
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The selected computer-use plugin through the real main-session and task assembly, with a scripted model. */
class ComputerUseProductPathTest {
    @get:Rule val temporary = TemporaryFolder()

    private val cuaTools = listOf(
        "list_windows", "get_window_state", "zoom", "verify_state", "set_window_frame",
        "click", "double_click", "right_click", "drag", "type_text", "press_key",
        "hotkey", "set_value", "scroll", "move_cursor",
        "run_steps", "run_script", "bring_to_front", "parse_visual_regions", "get_guide", "get_desktop_state", "get_screen_size", "get_cursor_position", "list_apps", "launch_app", "kill_app", "invoke_menu", "clipboard_read", "clipboard_write", "browser_prepare", "get_browser_state", "page", "browser_navigate", "browser_click", "browser_type", "browser_pointer", "browser_select", "browser_dialog", "browser_download", "browser_set_input_files", "browser_motion_policy", "start_session", "get_session", "list_sessions", "end_session", "get_agent_cursor_state", "set_agent_cursor_enabled", "set_agent_cursor_badge", "set_agent_cursor_motion", "set_agent_cursor_theme", "get_recording_state", "start_recording", "stop_recording", "get_config", "set_config", "install_extension", "check_permissions", "check_for_update", "health_report", "debug_window_info"
    )

    private fun node(): File =
        listOf("/usr/bin/node", "/usr/local/bin/node").map(::File).firstOrNull(File::isFile)
            ?: File(System.getenv("NODE") ?: "node")

    private fun platform(root: File) = object : CompanyPlatform {
        override val windows = false
        override val configDir: File = File(root, "platform-config").apply { mkdirs() }
        override fun localPath(path: String): File = File(path)
        override val cardProgramDirectory: File = File(root, "program")
        override val cardPageSlicer = object : CardPageSlicer {
            override fun pageCount(file: File) = 1
            override fun slice(file: File, page: Int, heightPx: Int): ByteArray? =
                if (page == 1) file.readBytes() else null
        }
        override fun python(script: String, useConfiguredReader: Boolean): Process = error("no python")
        override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
        override fun openFolder(folder: File) = Unit
        override fun workspaceSandbox(): WorkspaceSandbox = object : WorkspaceSandbox {
            override fun commandDirectory(hostDirectory: File) = hostDirectory.path
            override fun reconcile(authorized: List<AuthorizedRoot>, protectedRoots: List<File>) = Unit
            override fun run(policy: SandboxPolicy, argv: List<String>, signal: CancelSignal,
                             channel: SandboxCardChannel?, stillAuthorized: () -> Unit): SandboxResult =
                SandboxResult(1, "", "", false, false, false, true, 0, emptyList(), false)
        }
    }

    @Test fun selectedComputerUseReachesMainSessionWorkerCallAndConfirmation() {
        val root = temporary.newFolder("root")
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val cards = CardRepository(store, File(data, "cards"))
        val history = HistoryRepository(store, File(data, "context")) { null }
        val log = DiagnosticLog(File(data, "diagnostics"), "computer-use-product", freeSpace = { Long.MAX_VALUE })
        val confirmations = CopyOnWriteArrayList<JSONObject>()
        val queries = CopyOnWriteArrayList<JSONObject>()
        val mcpHome = File(root, "mcp-home").apply { mkdirs() }
        File(root, "Reduction-tools/cua-driver/bin/cua-driver.exe").apply {
            parentFile.mkdirs(); writeText("fixture"); setExecutable(true)
        }
        File(mcpHome, "node_modules/@modelcontextprotocol/sdk/package.json").apply {
            parentFile.mkdirs(); writeText("{}")
        }
        val toolList = cuaTools.joinToString(",") { JSONObject.quote(it) }
        File(mcpHome, "mcp.mjs").writeText("""
            let raw = '';
            process.stdin.setEncoding('utf8');
            process.stdin.on('data', chunk => raw += chunk);
            process.stdin.on('end', () => {
              let doc = {};
              try { doc = JSON.parse(raw); } catch {}
              const tools = [$toolList].map(name => ({name, inputSchema: {
                type: 'object', additionalProperties: false,
                properties: {
                  pid: {type: 'integer', description: 'Target process ID'},
                  window_id: {type: 'integer'}, x: {type: 'integer'}, y: {type: 'integer'},
                  width: {type: 'integer'}, height: {type: 'integer'}
                }
              }}));
              process.stdout.write(JSON.stringify({ok: true, tools}) + '\n');
            });
        """.trimIndent())
        File(mcpHome, "mcp.mjs").let { require(it.isFile) }
        val mcp = DesktopMcp(
            home = mcpHome,
            accountRoot = File(root, "accounts").apply { mkdirs() },
            node = node(),
            draft = File(root, "draft").apply { mkdirs() },
            approval = { request, callback ->
                confirmations += JSONObject().put("title", request.title).put("message", request.message)
                callback(McpApproval.ALLOW)
            },
            query = { server, method, arguments, _ ->
                queries += JSONObject().put("server", server).put("method", method).put("arguments", arguments)
                McpReply("done:$method")
            },
        )
        val plugins = ToolPlugins(config, mcp)
        plugins.bindLibrary(LibrarySettings(store))
        plugins.settings(JSONObject().put("id", "mcp-cua").put("enabled", true))
        assertTrue(plugins.permits("set_window_frame"))

        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi(
            "https://fixture.invalid/v1", "main", "fixture-key")))
        val settings = AppSettings(roleModels = RoleModels(profile, profile, profile))
        val settingsGateway = object : SettingsGateway { override fun load() = settings }
        val masterTools = CopyOnWriteArrayList<List<String>>()
        val workerTools = CopyOnWriteArrayList<List<String>>()
        val workerSystem = CopyOnWriteArrayList<String>()
        val workerRounds = AtomicInteger()
        val workerDone = CountDownLatch(1)
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                val system = request.messages.firstOrNull { it.role == Role.SYSTEM }?.content.orEmpty()
                val names = request.tools.map { it.name }
                if (system == betaMasterPrompt()) {
                    masterTools += names
                    val lastUser = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
                    if (request.messages.none { it.role == Role.TOOL }) {
                        val trigger = JSONObject(lastUser).getString("trigger_id")
                        onEvent(ChatStreamEvent.ToolCallDelta(0, "route", "orchestrator_route", JSONObject()
                            .put("decisions", JSONArray().put(JSONObject().put("kind", "accept")
                                .put("trigger_id", trigger).put("title", "移动记事本窗口")
                                .put("acknowledgement", "马上把记事本窗口移到右边。"))).toString()))
                    } else {
                        onEvent(ChatStreamEvent.ToolCallDelta(0, "reply", "submit_reply", JSONObject()
                            .put("summary", "已交给任务处理。").put("spoken", "已交给任务处理。")
                            .put("full_reply", "已交给任务处理。").toString()))
                    }
                } else {
                    workerTools += names
                    workerSystem += system
                    if (workerRounds.incrementAndGet() == 1) {
                        onEvent(ChatStreamEvent.ToolCallDelta(0, "move", "set_window_frame", JSONObject()
                            .put("pid", 4242).put("window_id", 99)
                            .put("x", 1500).put("y", 200).put("width", 800).put("height", 700).toString()))
                    } else {
                        workerDone.countDown()
                        onEvent(ChatStreamEvent.ToolCallDelta(0, "report", "orchestrator_report", JSONObject()
                            .put("state", "ready").put("summary", "窗口已移到右边。")
                            .put("deliverables", JSONArray()).toString()))
                    }
                }
                onEvent(ChatStreamEvent.Finished("tool_calls"))
                onEvent(ChatStreamEvent.Done)
            }
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val assembly = ConversationAssembly(
            harnessId = DesktopDefaults.taskHarness,
            data = data,
            settings = settingsGateway,
            history = history,
            cards = cards,
            prompts = PromptPack,
            gateway = gateway,
            emitter = TestEventSink(),
            speech = TestSpeechController(),
            say = { _: com.mindtravel.reduction.runtime.api.audio.Cue -> },
            scope = scope,
            today = { "2026-12-01" },
            services = { conversation, historyProvider ->
                DesktopHarnessServices(
                    data, config, { settings }, Any(), store, cards, desktopPublicPrivacy(),
                    gateway, CardSources(File(config, "mounts.json")), log,
                    conversation, historyProvider,
                    object : DesktopPeerAuthority {
                        override fun current(): String? = null
                        override fun <T> withCurrent(action: (String?) -> T): T = action(null)
                    },
                    {}, platform(root),
                    IntegrationConfig(File(config, "integrations.json"), { it }, { it }),
                    plugins, { Unit },
                )
            },
            cardsThroughWorkspace = true,
        )
        try {
            assembly.open()
            assertTrue("the message was accepted", assembly.conversation.submit("把这个记事本窗口移到右边"))
            val finished = workerDone.await(30, TimeUnit.SECONDS)
            assertTrue("worker did not finish; masterTools=${masterTools.size} workerTools=${workerTools.size} workerRounds=${workerRounds.get()} confirmations=${confirmations.size} queries=${queries.size} workerSystem=${workerSystem.firstOrNull()?.take(120)}",
                finished)
            assertTrue("no confirmation was shown", confirmations.isNotEmpty())
            assertTrue("main session missing Cua tools: ${masterTools.firstOrNull()}", masterTools.isNotEmpty() && cuaTools.all { it in masterTools.first() })
            assertTrue("worker missing Cua tools: ${workerTools.firstOrNull()}", workerTools.isNotEmpty() && cuaTools.all { it in workerTools.first() })
            assertTrue("worker prompt must come from the product prompts", workerSystem.first().contains("worker"))
            assertTrue("worker prompt carries the three computer-use behavior rules",
                workerSystem.first().contains(ModelText.text("harness/superagent-beta/worker/computer-use")))
            // The action is followed by one read of the same window, so the model sees the result at once.
            assertEquals(listOf("set_window_frame", "get_window_state"), queries.map { it.getString("method") })
            assertEquals("cua", queries.first().getString("server"))
            assertEquals(4242, queries.first().getJSONObject("arguments").getInt("pid"))
            assertEquals(4242, queries.last().getJSONObject("arguments").getInt("pid"))
            val confirmation = confirmations.single()
            assertTrue(confirmation.getString("title").contains("修改"))
            assertTrue(confirmation.getString("message").contains("set_window_frame"))
            assertTrue(confirmation.getString("message").contains("4242"))
            println("PASS computer-use product path: master and worker received 60 Cua tools and set_window_frame reached one confirmation")
        } finally {
            runCatching { assembly.harness.close() }
            scope.cancel()
            log.close()
            runCatching { plugins.closeAccounts() }
        }
    }
}
