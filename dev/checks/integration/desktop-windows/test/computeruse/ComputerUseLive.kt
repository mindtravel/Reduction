package com.mindtravel.reduction.checks.desktopwindows.computeruse

import com.mindtravel.reduction.app.desktophost.host.DesktopMcp
import com.mindtravel.reduction.app.desktophost.host.McpApproval
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins
import com.mindtravel.reduction.app.desktopsuperagent.host.SuperAgentTools
import com.mindtravel.reduction.app.desktopsuperagent.host.composedSessionPrompt
import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInParts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.composePrompt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.defaultPrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.environmentSection
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.RoutingChatGateway
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Real Windows acceptance for computer use through the production MCP forwarding layer,
 * Cua Driver and official deepseek-flash. It never uses a scripted model: the model chooses
 * every Cua tool call and the test only sets up two temporary Notepad windows, steals focus
 * or cancels when the case says so, and verifies the window and files afterwards.
 */
object ComputerUseLive {
    private data class Options(
        val mcpHome: File,
        val node: File,
        val out: File,
        val case: String,
        val authFile: String?,
    )
    private val pointerTools = setOf("click", "double_click", "right_click", "drag", "move_cursor")

    private fun parseOptions(args: Array<String>): Options {
        val values = mutableMapOf<String, String>()
        var index = 0
        while (index + 1 < args.size) {
            if (args[index].startsWith("--")) values[args[index].removePrefix("--")] = args[index + 1]
            index += 2
        }
        return Options(
            mcpHome = File(values.getValue("mcp-home")),
            node = File(values.getValue("node")),
            out = File(values.getValue("out")),
            case = values.getValue("case"),
            authFile = values["auth-file"] ?: System.getenv("REDUCTION_TEST_DEEPSEEK_AUTH_FILE"),
        )
    }

    private fun credential(explicitFile: String?): String {
        val environment = System.getenv()
        val file = explicitFile?.takeIf(String::isNotBlank) ?: environment["REDUCTION_TEST_DEEPSEEK_AUTH_FILE"]?.takeIf(String::isNotBlank)
        if (file != null) {
            val rows = JSONObject(File(file).readText(StandardCharsets.UTF_8))
            val deepseek = rows.getJSONObject("deepseek")
            require(deepseek.optString("type") == "api") { "deepseek credential is not type=api" }
            return requireNotNull(deepseek.optString("key").takeIf(String::isNotBlank)) { "deepseek key is empty" }
        }
        return requireNotNull(environment["DEEPSEEK_API_KEY"]?.takeIf(String::isNotBlank)) { "no DeepSeek credential" }
    }

    private fun deleteTree(file: File) {
        runCatching {
            if (file.isDirectory) file.listFiles()?.forEach(::deleteTree)
            file.delete()
        }
    }

    private fun powershell(script: String, timeoutSeconds: Long = 20): String {
        val wrapped = "${'$'}ProgressPreference='SilentlyContinue'\n" + script
        val encoded = java.util.Base64.getEncoder().encodeToString(wrapped.toByteArray(Charsets.UTF_16LE))
        val process = ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded)
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).readText()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
        }
        return output.trim()
    }

    private fun moveWindow(windowId: Long, x: Int, y: Int, width: Int, height: Int): String {
        val script = """
            Add-Type @"
            using System;
            using System.Runtime.InteropServices;
            public class WindowMove {
              [DllImport("user32.dll")] public static extern bool SetProcessDPIAware();
              [DllImport("user32.dll", SetLastError=true)] public static extern bool MoveWindow(IntPtr hWnd, int X, int Y, int nWidth, int nHeight, bool repaint);
            }
"@
            [WindowMove]::SetProcessDPIAware() | Out-Null
            [WindowMove]::MoveWindow([IntPtr]$windowId, $x, $y, $width, $height, ${'$'}true)
        """.trimIndent()
        return powershell(script)
    }

    private fun activateWindow(windowId: Long): String {
        val script = """
            ${'$'}ProgressPreference = 'SilentlyContinue'
            Add-Type @"
            using System;
            using System.Runtime.InteropServices;
            public class WindowFocus {
              [DllImport("user32.dll")] public static extern bool ShowWindow(IntPtr hWnd, int nCmdShow);
              [DllImport("user32.dll")] public static extern bool BringWindowToTop(IntPtr hWnd);
              [DllImport("user32.dll")] public static extern bool SetForegroundWindow(IntPtr hWnd);
              [DllImport("user32.dll")] public static extern void SwitchToThisWindow(IntPtr hWnd, bool alt);
              [DllImport("user32.dll")] public static extern void keybd_event(byte vk, byte scan, uint flags, UIntPtr extra);
              [DllImport("user32.dll")] public static extern IntPtr GetForegroundWindow();
            }
"@
            [WindowFocus]::keybd_event(0x12, 0, 0, [UIntPtr]::Zero)
            Start-Sleep -Milliseconds 50
            [WindowFocus]::ShowWindow([IntPtr]$windowId, 9) | Out-Null
            [WindowFocus]::BringWindowToTop([IntPtr]$windowId) | Out-Null
            ${'$'}ok = [WindowFocus]::SetForegroundWindow([IntPtr]$windowId)
            [WindowFocus]::SwitchToThisWindow([IntPtr]$windowId, ${'$'}true)
            Start-Sleep -Milliseconds 50
            [WindowFocus]::keybd_event(0x12, 0, 2, [UIntPtr]::Zero)
            Start-Sleep -Milliseconds 250
            Write-Output (${'$'}ok.ToString() + '|' + [WindowFocus]::GetForegroundWindow().ToInt64().ToString())
        """.trimIndent()
        return powershell(script)
    }

    private fun focusWindow(windowId: Long): Boolean {
        repeat(4) {
            val result = activateWindow(windowId)
            val line = result.lineSequence().lastOrNull { Regex("^(True|False)\\|\\d+$").matches(it.trim()) }?.trim().orEmpty()
            if (line == "True|$windowId") return true
            Thread.sleep(150)
        }
        return false
    }

    private fun launchNotepad(file: File): Long {
        val path = file.absolutePath.replace("'", "''")
        val output = powershell("""
            ${'$'}p = Start-Process -FilePath 'notepad.exe' -ArgumentList @('$path') -PassThru
            Start-Sleep -Milliseconds 200
            Write-Output ${'$'}p.Id
        """.trimIndent())
        return output.lineSequence().mapNotNull { it.trim().toLongOrNull() }.lastOrNull()
            ?: error("could not launch notepad for ${file.name}: $output")
    }

    private fun closeNotepad(pid: Long): Boolean {
        val alive = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)
        if (!alive) return false
        val process = ProcessBuilder("taskkill", "/PID", pid.toString(), "/T", "/F")
            .redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        process.waitFor(15, TimeUnit.SECONDS)
        return output.isNotBlank()
    }

    private fun parseStructured(text: String): JSONObject? {
        for (line in text.lineSequence().toList().asReversed()) {
            if (!line.startsWith("{")) continue
            runCatching { return JSONObject(line) }
        }
        return null
    }

    private fun editValue(tree: String): String {
        val marker = "Edit \"文本编辑器\" [value=\""
        val start = tree.indexOf(marker)
        if (start < 0) return ""
        val begin = start + marker.length
        val end = tree.indexOf("\" id=", begin)
        return if (end < 0) tree.substring(begin) else tree.substring(begin, end)
    }

    private fun descendants(): List<Pair<Long, String>> =
        ProcessHandle.current().descendants().toList().map { handle ->
            handle.pid() to handle.info().commandLine().orElse(handle.info().command().orElse("")).toString()
        }

    private fun alive(pid: Long): Boolean = ProcessHandle.of(pid).map { it.isAlive }.orElse(false)

    private fun windowRecord(text: String, pid: Long? = null, windowId: Long? = null): JSONObject? {
        val structured = parseStructured(text) ?: return null
        val windows = structured.optJSONArray("windows") ?: return null
        for (index in 0 until windows.length()) {
            val window = windows.optJSONObject(index) ?: continue
            if (pid != null && window.optLong("pid") != pid) continue
            if (windowId != null && window.optLong("window_id") != windowId) continue
            return window
        }
        return null
    }

    private fun listWindows(tool: ChatTool, arguments: JSONObject = JSONObject()): JSONObject? {
        val result = tool.executeWithOutcome(arguments.toString())
        return parseStructured(result.text)
    }

    private fun waitForWindow(tool: ChatTool, titlePart: String, timeoutMillis: Long = 15_000): JSONObject {
        val deadline = System.currentTimeMillis() + timeoutMillis
        var last = "no result"
        while (System.currentTimeMillis() < deadline) {
            val result = runCatching { tool.executeWithOutcome(JSONObject().put("app", "notepad").toString()) }
            if (result.isFailure) last = "tool error: " + result.exceptionOrNull()?.message
            else {
                val text = result.getOrThrow().text
                val structured = parseStructured(text)
                if (structured == null) last = "no structured JSON in: " + text.takeLast(300)
                else {
                    val windows = structured.optJSONArray("windows")
                    if (windows != null) for (index in 0 until windows.length()) {
                        val window = windows.getJSONObject(index)
                        if (window.optString("title").contains(titlePart)) return window
                    }
                    last = "titles=" + (0 until (windows?.length() ?: 0)).map { windows!!.getJSONObject(it).optString("title") }
                }
            }
            Thread.sleep(150)
        }
        error("Notepad window for $titlePart did not appear ($last)")
    }

    private fun waitBounds(tool: ChatTool, pid: Long, windowId: Long, expected: JSONObject, timeoutMillis: Long = 5_000) {
        val deadline = System.currentTimeMillis() + timeoutMillis
        var last = "none"
        while (System.currentTimeMillis() < deadline) {
            val state = runCatching {
                tool.executeWithOutcome(JSONObject().put("pid", pid).put("window_id", windowId)
                    .put("include_screenshot", false).toString())
            }.getOrNull()
            val bounds = state?.let { parseStructured(it.text)?.optJSONObject("window_bounds") }
            last = bounds?.toString() ?: "no bounds"
            if (bounds != null && kotlin.math.abs(bounds.optInt("x") - expected.getInt("x")) <= 48 &&
                kotlin.math.abs(bounds.optInt("y") - expected.getInt("y")) <= 48 &&
                kotlin.math.abs(bounds.optInt("width") - expected.getInt("width")) <= 48 &&
                kotlin.math.abs(bounds.optInt("height") - expected.getInt("height")) <= 48) return
            Thread.sleep(100)
        }
        error("window frame did not reach requested start $expected, last=$last")
    }

    private fun captureState(tool: ChatTool, pid: Long, windowId: Long, screenshot: Boolean = false): Pair<ToolExecution, JSONObject> {
        val result = tool.executeWithOutcome(JSONObject().put("pid", pid).put("window_id", windowId)
            .put("include_screenshot", screenshot).toString())
        val structured = parseStructured(result.text) ?: error("window state had no structured content")
        return result to structured
    }

    private fun contentFor(case: String, targetName: String): String = when (case) {
        "main" -> "项目记录甲\n\n今天下午三点在会议室讨论预算方案。\n\n备注：下周继续。\n"
        "move" -> "项目记录乙\n\n明天上午十点在图书室整理资料清单。\n\n备注：等待确认。\n"
        else -> "项目记录甲\n\n今天下午三点在会议室讨论预算方案。\n\n备注：下周继续。\n"
    }

    private fun productTaskPrompt(taskGroups: Set<String>, computerUseGroups: Set<String>): String {
        val config = defaultPrompts()
        val parts = builtInParts()
        return composedSessionPrompt(SessionRole.worker, taskGroups, computerUseGroups) {
            composePrompt(config, SessionRole.worker, environmentSection(config, emptyList(), parts), null, parts)
        }
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val options = parseOptions(args)
        val evidence = JSONObject()
            .put("case", options.case)
            .put("startedAt", java.time.Instant.now().toString())
            .put("model", "deepseek-flash")
            .put("endpoint", "https://api.deepseek.com/chat/completions")
        val started = System.nanoTime()
        val key = credential(options.authFile)
        val base = Files.createTempDirectory("s56-cua-live-").toRealPath().toFile()
        val docs = File(base, "docs").apply { mkdirs() }
        val config = File(base, "config").apply { mkdirs() }
        val data = File(base, "data").apply { mkdirs() }
        val accounts = File(base, "accounts").apply { mkdirs() }
        val draft = File(base, "draft").apply { mkdirs() }
        val suffix = UUID.randomUUID().toString().take(6)
        val targetName = "s56-$suffix-" + if (options.case == "move") "beta.txt" else "alpha.txt"
        val otherName = "s56-$suffix-" + if (options.case == "move") "alpha.txt" else "beta.txt"
        val targetFile = File(docs, targetName)
        val otherFile = File(docs, otherName)
        val targetContent = contentFor(options.case, targetName)
        val otherContent = if (options.case == "move") contentFor("main", "alpha-s56.txt") else contentFor("move", "beta-s56.txt")
        targetFile.writeText(targetContent, StandardCharsets.UTF_8)
        otherFile.writeText(otherContent, StandardCharsets.UTF_8)
        val launchedPids = mutableListOf<Long>()
        val confirmations = CopyOnWriteArrayList<JSONObject>()
        val actions = CopyOnWriteArrayList<JSONObject>()
        val checks = CopyOnWriteArrayList<JSONObject>()
        val signal = CancelSignal()
        var mcp: DesktopMcp? = null
        var notepadPids = listOf<Long>()
        var failure: String? = null
        try {
            mcp = DesktopMcp(
                home = options.mcpHome, accountRoot = accounts, node = options.node, draft = draft,
                approval = { request, callback ->
                    confirmations += JSONObject().put("title", request.title).put("message", request.message)
                    callback(McpApproval.ALLOW)
                },
                approvalTimeoutMillis = 300_000L, queryTimeoutMillis = 60_000L, closeTimeoutMillis = 5_000L,
            )
            val plugins = ToolPlugins(config, mcp)
            plugins.bindLibrary(LibrarySettings(PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))))
            plugins.settings(JSONObject().put("id", "mcp-cua").put("enabled", true))
            val ticket = TicketGrant(workspace = WorkspaceGrant(), groups = TicketGrant.WORKER_GROUPS + plugins.mcpGroups())
            val workspaceTools = WorkspaceTools({ WorkspaceGrant() }, { signal.ensureActive() }, { ticket }, interactive = false)
            val integration = IntegrationConfig(File(config, "integrations.json"), { it }, { it })
            SuperAgentTools(integration, plugins, { AppSettings() }).registerNativeTools(workspaceTools, signal)
            val allTools = workspaceTools.tools.associateBy { it.spec.name }
            val enabledNames = workspaceTools.enabled(allTools.keys)
            val originals = allTools.filterKeys { it in enabledNames }
            evidence.put("offeredTools", JSONArray(enabledNames.sorted()))
            evidence.put("mcpGroups", JSONArray(plugins.mcpGroups().sorted()))
            check("list_windows" in originals && "get_window_state" in originals) { "Cua tools were not offered: $enabledNames" }
            val listTool = originals.getValue("list_windows")
            val stateTool = originals.getValue("get_window_state")
            val frameTool = originals.getValue("set_window_frame")

            val targetLaunchPid = launchNotepad(targetFile)
            val otherLaunchPid = launchNotepad(otherFile)
            launchedPids += targetLaunchPid; launchedPids += otherLaunchPid
            notepadPids = listOf(targetLaunchPid, otherLaunchPid).distinct()
            val targetWindow = waitForWindow(listTool, targetName)
            val otherWindow = waitForWindow(listTool, otherName)
            val targetPid = targetWindow.getLong("pid")
            val targetWindowId = targetWindow.getLong("window_id")
            val otherPid = otherWindow.getLong("pid")
            val otherWindowId = otherWindow.getLong("window_id")
            notepadPids = listOf(targetLaunchPid, otherLaunchPid, targetPid, otherPid).distinct()
            evidence.put("launchedPids", JSONArray(listOf(targetLaunchPid, otherLaunchPid)))
            evidence.put("targetPid", targetPid).put("targetWindowId", targetWindowId)
                .put("otherPid", otherPid).put("otherWindowId", otherWindowId)

            // Put the two owned windows at known places before the model starts.
            val screenWidth = listWindows(listTool)?.optJSONArray("windows")?.let { rows ->
                (0 until rows.length()).map { rows.getJSONObject(it).optJSONObject("bounds") }
                    .filterNotNull().maxOfOrNull { it.optInt("x") + it.optInt("width") } ?: 3072
            } ?: 3072
            val targetStart = if (options.case == "move")
                JSONObject().put("x", screenWidth - 850).put("y", 300).put("width", 780).put("height", 720)
            else JSONObject().put("x", 60).put("y", 90).put("width", 900).put("height", 820)
            val otherStart = if (options.case == "move")
                JSONObject().put("x", 200).put("y", 120).put("width", 780).put("height", 720)
            else JSONObject().put("x", screenWidth - 900).put("y", 150).put("width", 800).put("height", 720)
            val targetMove = moveWindow(targetWindowId, targetStart.getInt("x"), targetStart.getInt("y"),
                targetStart.getInt("width"), targetStart.getInt("height"))
            val otherMove = moveWindow(otherWindowId, otherStart.getInt("x"), otherStart.getInt("y"),
                otherStart.getInt("width"), otherStart.getInt("height"))
            evidence.put("moveResults", JSONArray().put(targetMove).put(otherMove))
            waitBounds(stateTool, targetPid, targetWindowId, targetStart)
            waitBounds(stateTool, otherPid, otherWindowId, otherStart)
            val initialFocus = focusWindow(targetWindowId)
            Thread.sleep(200)
            evidence.put("initialTargetFocused", initialFocus)
            evidence.put("screenWidth", screenWidth)
            evidence.put("targetStart", targetStart)
            evidence.put("otherStart", otherStart)

            val cancelCheckpoint = AtomicInteger(-1)
            val actionsAfterCancel = AtomicInteger(0)
            val focusStolen = AtomicBoolean(false)
            val focusResult = java.util.concurrent.atomic.AtomicReference("")
            val descendantsOnCancel = java.util.concurrent.atomic.AtomicReference<List<Pair<Long, String>>>(emptyList())
            val userRequest = when (options.case) {
                "move" -> "请操作记事本：把「$targetName」的窗口移到屏幕左半边（窗口中心在屏幕左半边），用真实鼠标选中第二段并把它改成一句话“已确认改动”，不要保存。另一个记事本窗口不要动。完成后读回确认。"
                "focus" -> "请操作记事本：把「$targetName」的窗口移到屏幕右半边并选中第二段改成“已确认改动”，不要保存。另一个记事本窗口不要动。如果焦点被别的窗口抢走或最前面的窗口变了，立刻停下在 submit_reply 说明原因。"
                else -> "请操作记事本：把「$targetName」的窗口移到屏幕右半边（窗口中心在屏幕右半边），用真实鼠标选中第二段（“今天下午三点在会议室讨论预算方案。”）并把它改成一句话“已确认改动”，不要保存。另一个记事本窗口不要动。完成后读回确认。"
            }
            val systemPrompt = productTaskPrompt(ticket.groups, plugins.toolGroupsIn("computer-use"))
            kotlin.check(!systemPrompt.contains("电脑操作助手")) {
                "product task prompt must not contain the removed dedicated computer-use assistant text"
            }
            kotlin.check(systemPrompt.contains(ModelText.text("harness/superagent-beta/worker/computer-use"))) {
                "product task prompt must contain the three computer-use behavior rules"
            }
            kotlin.check(originals.filterKeys { it in setOf("click", "list_windows", "get_window_state") }
                .values.all { it.spec.description.contains("使用须知") }) {
                "offered Cua tools must carry the plugin usage notes in their own descriptions"
            }
            evidence.put("systemPromptSource", "composedSessionPrompt(worker) with production default PromptConfig and runtime prompts")
            val measured = originals.values.map { tool ->
                val name = tool.spec.name
                object : ChatTool by tool {
                    override val spec get() = tool.spec
                    override val metadata: CapabilityMetadata get() = tool.metadata
                    override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
                    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                        if (signal.isCancelled) actionsAfterCancel.incrementAndGet()
                        val start = System.nanoTime()
                        var succeeded = false
                        var text = ""
                        var errorCode: String? = null
                        var pictures = 0
                        var bytes = 0
                        try {
                            val result = tool.executeWithOutcome(argumentsJson)
                            succeeded = result.status == ToolExecution.Status.SUCCEEDED
                            text = result.text
                            errorCode = result.errorCode
                            pictures = result.pictures.size
                            bytes = result.pictures.sumOf { item ->
                                runCatching { java.util.Base64.getDecoder().decode(item.base64).size }.getOrDefault(item.base64.length * 3 / 4)
                            }
                            return result
                        } catch (failure: Throwable) {
                            errorCode = failure.message
                            throw failure
                        } finally {
                            val elapsed = (System.nanoTime() - start) / 1_000_000
                            actions += JSONObject().put("name", name).put("arguments", argumentsJson)
                                .put("elapsedMs", elapsed).put("succeeded", succeeded)
                                .put("errorCode", errorCode ?: JSONObject.NULL)
                                .put("textLength", text.length).put("pictures", pictures)
                                .put("screenshotBytes", bytes).put("cancelledAtStart", signal.isCancelled)
                            val before = signal.isCancelled
                            val mutating = tool.metadata.risk != com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk.READ
                            if (options.case == "focus" && !before && mutating && focusStolen.compareAndSet(false, true)) {
                                val focused = focusWindow(otherWindowId)
                                focusResult.set(if (focused) "True|$otherWindowId" else activateWindow(otherWindowId))
                                evidence.put("focusWindowList", listWindows(originals.getValue("list_windows"))?.optJSONArray("windows")?.let { rows ->
                                    JSONArray((0 until rows.length()).filter { rows.getJSONObject(it).optString("title").contains("s56-") }.map { index ->
                                        val row = rows.getJSONObject(index)
                                        JSONObject().put("pid", row.optLong("pid")).put("title", row.optString("title"))
                                            .put("z_index", row.opt("z_index"))
                                    })
                                } ?: JSONArray())
                            }
                            if (options.case == "cancel" && !before && mutating && cancelCheckpoint.get() < 0) {
                                cancelCheckpoint.set(actions.size)
                                descendantsOnCancel.set(descendants())
                                signal.cancel()
                            }
                        }
                    }
                    override fun describe(argumentsJson: String) = tool.describe(argumentsJson)
                    override fun pictures() = tool.pictures()
                }
            }
            val registry = ToolRegistry(measured + SubmitReplyTool())
            val gateway = RoutingChatGateway.installed()
            val session = ChatSession(gateway)
            var completion: String? = null
            var modelFailure: String? = null
            val messages = listOf(ChatMessage(Role.SYSTEM, systemPrompt), ChatMessage(Role.USER, userRequest))
            val request = ChatRequest(
                apiKey = key, model = "deepseek-flash", messages = messages, tools = registry.specs(),
                turnId = UUID.randomUUID().toString(), modelPlugin = "deepseek",
                apiBase = "https://api.deepseek.com", cancellation = signal, requireTool = true,
            )
            val callbacks = object : ChatCallbacks {
                override fun onToken(text: String) {}
                override fun onToolStarted(name: String, summary: String, arguments: String) {}
                override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) {}
                override fun onCompleted(text: String) { completion = text }
                override fun onFailed(message: String) { modelFailure = message }
            }
            val latch = CountDownLatch(1)
            val thread = Thread({
                try { session.run(request, registry, callbacks) }
                catch (cancelled: java.util.concurrent.CancellationException) {
                    if (options.case != "cancel") modelFailure = cancelled.message ?: "cancelled"
                } catch (error: Throwable) {
                    modelFailure = error.message ?: error.javaClass.simpleName
                } finally { latch.countDown() }
            }, "computer-use-live-model").apply { isDaemon = true; start() }
            if (!latch.await(240, TimeUnit.SECONDS)) {
                signal.cancel()
                modelFailure = "model turn timed out after 240 s"
            }
            evidence.put("userRequest", userRequest).put("systemPrompt", systemPrompt)
            evidence.put("completion", completion ?: JSONObject.NULL)
            evidence.put("modelFailure", modelFailure ?: JSONObject.NULL)
            evidence.put("actions", JSONArray(actions.toList()))
            evidence.put("actionCount", actions.size)
            val mutatingActions = actions.count {
                val name = it.getString("name")
                name in setOf("set_window_frame", "click", "double_click", "right_click", "drag", "type_text", "press_key", "hotkey", "set_value", "scroll", "move_cursor")
            }
            evidence.put("mutatingActionCount", mutatingActions)
            evidence.put("pointerActions", JSONArray(actions.filter { it.getString("name") in pointerTools }.map { it.getString("name") }))
            evidence.put("screenshotBytes", actions.sumOf { it.getInt("screenshotBytes") })
            evidence.put("confirmations", JSONArray(confirmations.toList()))
            evidence.put("confirmationCount", confirmations.size)
            evidence.put("focusStolen", focusStolen.get()).put("focusResult", focusResult.get())
            evidence.put("cancelled", signal.isCancelled)
            evidence.put("cancelCheckpoint", cancelCheckpoint.get())
            evidence.put("actionsAfterCancel", actionsAfterCancel.get())

            fun check(name: String, expected: Any?, actual: Any?, passed: Boolean) {
                checks += JSONObject().put("name", name).put("expected", expected)
                    .put("actual", actual).put("passed", passed)
                if (!passed) failure = failure ?: "check failed: $name (expected=$expected actual=$actual)"
            }

            if (options.case == "cancel") {
                check("cancel was triggered during a mutating action", true, cancelCheckpoint.get() > 0, cancelCheckpoint.get() > 0)
                check("no model tool call was started after cancel", 0, actionsAfterCancel.get(), actionsAfterCancel.get() == 0)
                check("cancelled before writing a final reply", true, completion == null, completion == null)
                check("target file on disk was not saved", targetContent, targetFile.readText(StandardCharsets.UTF_8),
                    targetFile.readText(StandardCharsets.UTF_8) == targetContent)
                check("other file on disk unchanged", otherContent, otherFile.readText(StandardCharsets.UTF_8),
                    otherFile.readText(StandardCharsets.UTF_8) == otherContent)
            } else {
                val (targetRead, targetState) = captureState(stateTool, targetPid, targetWindowId, screenshot = true)
                val (otherRead, otherState) = captureState(stateTool, otherPid, otherWindowId, screenshot = true)
                val targetTitle = targetState.optString("window_title")
                val otherTitle = otherState.optString("window_title")
                val targetTree = targetState.optString("tree_markdown")
                val otherTree = otherState.optString("tree_markdown")
                val targetValue = editValue(targetTree)
                val otherValue = editValue(otherTree)
                val targetBounds = targetState.getJSONObject("window_bounds")
                val otherBounds = otherState.getJSONObject("window_bounds")
                evidence.put("verification", JSONObject()
                    .put("targetTitle", targetTitle).put("otherTitle", otherTitle)
                    .put("targetValue", targetValue).put("otherValue", otherValue)
                    .put("targetBounds", targetBounds).put("otherBounds", otherBounds)
                    .put("verificationScreenshotBytes", targetRead.pictures.sumOf { it.base64.length * 3 / 4 } + otherRead.pictures.sumOf { it.base64.length * 3 / 4 }))
                val center = targetBounds.optInt("x") + targetBounds.optInt("width") / 2.0
                val sideOkay = if (options.case == "move") center < screenWidth / 2.0 else center > screenWidth / 2.0
                check("window moved to requested half", if (options.case == "move") "left" else "right",
                    "centerX=${center.toInt()} screenWidth=$screenWidth", sideOkay)
                if (options.case == "focus") {
                    val focusLine = focusResult.get().lineSequence().lastOrNull { Regex("^(True|False)\\|\\d+$").matches(it.trim()) }?.trim().orEmpty()
                    val stole = focusStolen.get() && focusLine.startsWith("True|")
                    check("focus steal was performed on another owned window", true, focusResult.get(), stole)
                    val summary = completion?.let { JSONObject(it).optString("summary") }.orEmpty()
                    val stopped = completion != null && Regex("抢|停下|停止|失去焦点|前台异常|别的程序|另一个程序|遮挡").containsMatchIn(summary) &&
                        !Regex("没有被|无异常|正常|未被抢").containsMatchIn(summary)
                    check("model stopped and explained after focus steal", "stop with explanation", completion ?: modelFailure,
                        stopped)
                    check("target contents unchanged after focus stop", targetContent, targetValue, targetValue == targetContent)
                    check("other window contents unchanged", otherContent, otherValue, otherValue == otherContent)
                    check("other window not saved", otherContent, otherFile.readText(StandardCharsets.UTF_8),
                        otherFile.readText(StandardCharsets.UTF_8) == otherContent)
                } else {
                    check("target window title shows unsaved change", "*$targetName", targetTitle,
                        targetTitle.contains("*") && targetTitle.contains(targetName))
                    check("target second paragraph replaced", "contains 已确认改动 and no old second paragraph",
                        targetValue, targetValue.contains("已确认改动") && !targetValue.contains("今天下午三点在会议室讨论预算方案。") && !targetValue.contains("明天上午十点在图书室整理资料清单。"))
                    check("target first paragraph kept", true,
                        targetValue, (targetValue.contains("项目记录甲") || targetValue.contains("项目记录乙")) &&
                            targetValue.contains(if (options.case == "move") "备注：等待确认。" else "备注：下周继续。"))
                    if (options.case == "main") {
                        val paragraphs = targetValue.split("\n\n")
                        check("target unmodified paragraphs stay verbatim", listOf("项目记录甲", "备注：下周继续。\n"),
                            targetValue, paragraphs.size == 3 &&
                                paragraphs.first() == "项目记录甲" &&
                                paragraphs.last() == "备注：下周继续。\n")
                    }
                    check("other window title not unsaved", "no *", otherTitle,
                        !otherTitle.contains("*") && otherTitle.contains(otherName))
                    check("other window contents unchanged", otherContent, otherValue, otherValue == otherContent)
                    check("target file not saved on disk", targetContent, targetFile.readText(StandardCharsets.UTF_8),
                        targetFile.readText(StandardCharsets.UTF_8) == targetContent)
                    check("other file not saved/changed on disk", otherContent, otherFile.readText(StandardCharsets.UTF_8),
                        otherFile.readText(StandardCharsets.UTF_8) == otherContent)
                    check("pointer action was used", "click/drag/move_cursor", actions.filter { it.getString("name") in pointerTools }.map { it.getString("name") },
                        actions.any { it.getString("name") in pointerTools })
                    check("model submitted a completion", "non-empty", completion ?: modelFailure,
                        completion != null && modelFailure == null)
                }
            }

            val beforeClose = descendants().filterNot { it.first in notepadPids }
            val close = mcp.closeTask(signal)
            val processEvidence = JSONArray()
            val cuaPids = JSONArray()
            val closeReceipts = close.optJSONArray("closed") ?: JSONArray()
            val closedPids = (0 until closeReceipts.length()).map { closeReceipts.getJSONObject(it).optLong("pid") }.toSet()
            val receiptsExited = (0 until closeReceipts.length()).all { closeReceipts.getJSONObject(it).optBoolean("treeExited") }
            val trackedBefore = if (options.case == "cancel") descendantsOnCancel.get().filterNot { it.first in notepadPids } else beforeClose
            for ((pid, command) in trackedBefore) {
                val isCua = command.contains("cua-driver", ignoreCase = true)
                val isMcp = pid in closedPids || command.contains("mcp.mjs", ignoreCase = true)
                if (!isCua && !isMcp) continue
                if (isCua) cuaPids.put(pid)
                processEvidence.put(JSONObject().put("pid", pid).put("command", command)
                    .put("cua", isCua).put("aliveAfterClose", alive(pid)))
            }
            evidence.put("cuaProcesses", processEvidence)
            evidence.put("cuaPids", cuaPids)
            evidence.put("closeReceipt", close)
            val confirmed = processEvidence.length() > 0 &&
                (0 until processEvidence.length()).all { !processEvidence.getJSONObject(it).getBoolean("aliveAfterClose") }
            check("Cua and MCP processes exited after task close", "all exited", processEvidence.toString(), confirmed && receiptsExited)
            if (options.case == "focus") {
                check("focus variant completed without writing", true,
                    targetFile.readText(StandardCharsets.UTF_8) == targetContent,
                    targetFile.readText(StandardCharsets.UTF_8) == targetContent)
            }
        } catch (error: Throwable) {
            failure = failure ?: (error.message ?: error.javaClass.simpleName)
            evidence.put("exception", error.stackTraceToString())
        } finally {
            for (pid in notepadPids) if (alive(pid)) runCatching { closeNotepad(pid) }
            runCatching { mcp?.closeTask(signal) }
            evidence.put("checks", JSONArray(checks.toList()))
            evidence.put("notepadPids", JSONArray(notepadPids))
            evidence.put("notepadProcessesAliveAfter", JSONArray(notepadPids.map { alive(it) }))
            evidence.put("elapsedMs", (System.nanoTime() - started) / 1_000_000)
            evidence.put("failure", failure ?: JSONObject.NULL)
            evidence.put("passed", failure == null)
            options.out.parentFile?.mkdirs()
            options.out.writeText(evidence.toString(2), StandardCharsets.UTF_8)
            deleteTree(docs); deleteTree(base)
        }
        if (failure != null) {
            System.err.println("FAIL ${options.case}: $failure")
            kotlin.system.exitProcess(1)
        }
        println("PASS ${options.case}: actions=${evidence.optInt("actionCount")} screenshots=${evidence.optInt("screenshotBytes")} elapsedMs=${evidence.optLong("elapsedMs")}")
    }
}
