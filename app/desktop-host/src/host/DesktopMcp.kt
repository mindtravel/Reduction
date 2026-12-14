package com.mindtravel.reduction.app.desktophost.host
import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.plugin.tool.workspace.*
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.workspace.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
internal data class McpReply(val text: String, val pictures: List<ChatImage> = emptyList())
internal class McpInstallFailure(message: String, val url: String? = null) : IllegalStateException(message)
/** The one MCP host object: paths, service processes, install, catalogue, account actions and read-only tools. */
internal class DesktopMcp(
    private val installCheck: ((String) -> Boolean)? = null,
    private val query: ((String, String, JSONObject, CancelSignal) -> McpReply)? = null,
    private val home: File? = null,
    private val accountRoot: File? = null,
    private val node: File? = null,
    private val draft: File? = null,
    private val sandbox: (() -> WorkspaceSandbox)? = null,
    private val env: Map<String, String> = System.getenv(),
    private val runScript: ((List<String>, File, Map<String, String>) -> Pair<Int, String>)? = null,
) {
    private var catalog: List<JSONObject> = emptyList()
    @Volatile internal var configuration: JSONObject = JSONObject().put("servers", JSONObject())
    private val ready = lazy {
        val target = requireNotNull(draft); Files.createDirectories(target.toPath())
        check(target.toPath().toRealPath() == target.toPath())
    }
    val keys: McpKeyStore? = accountRoot?.let { root ->
        McpKeyStore(root) { if (sandbox != null) isolation(CancelSignal()) }
    }
    val accounts: McpAccounts? = if (home != null) McpAccounts(::accountState) else null
    private data class Run(val code: Int, val json: JSONObject?, val cancelled: Boolean, val timedOut: Boolean, val exited: Boolean)
    fun configure(plugins: List<JSONObject>) { catalog = plugins; if (home != null) configuration = config(plugins) }
    private fun declaration(plugin: JSONObject): JSONObject? {
        val id = plugin.optString("id"); val declaration = plugin.optJSONObject("mcpServer") ?: return null
        if (!id.startsWith("mcp-")) return null
        val server = JSONObject(declaration.toString()).put("id", id.removePrefix("mcp-"))
        val directory = File(requireNotNull(accountRoot), id.removePrefix("mcp-"))
        declaration.optJSONObject("account")?.let { account ->
            val resolved = JSONObject(account.toString()).put("dir", directory.path)
            account.optJSONObject("files")?.let { files -> val paths = JSONObject(); for (key in files.keys()) paths.put(key, File(directory, files.getString(key)).path); resolved.put("files", paths) }
            server.put("account", resolved)
        }
        declaration.optJSONObject("key")?.let { key ->
            val header = key.optString("header").trim()
            val environment = key.optString("environment").trim()
            val format = key.optString("format")
            require(header.isNotEmpty() != environment.isNotEmpty()) {
                "服务密钥声明只能选择请求头或环境变量之一：$id"
            }
            if (header.isNotEmpty()) require(format.contains("{key}")) {
                "服务密钥请求头缺少格式占位符：$id"
            }
            server.put("key", JSONObject(key.toString()).put("path", File(directory, McpKeyStore.FILE).path))
        }
        declaration.optJSONArray("assets")?.let { assets ->
            val resolved = JSONObject()
            for (index in 0 until assets.length()) { val asset = assets.getJSONObject(index); resolved.put(asset.getString("name"), JSONObject(asset.toString()).put("path", File(home!!, asset.getString("file")).path)) }
            server.put("assets", resolved)
        }
        return server
    }
    private fun config(plugins: List<JSONObject>): JSONObject {
        val servers = JSONObject(); for (plugin in plugins) declaration(plugin)?.let { servers.put(it.getString("id"), it) }
        return JSONObject().put("home", home!!.path)
            .put("probe", JSONObject().put("path", File(requireNotNull(accountRoot), "probe").path).put("value", PROBE_VALUE))
            .put("servers", servers)
    }
    private fun keyRequired(plugin: JSONObject): Boolean =
        plugin.optJSONObject("mcpServer")?.optJSONObject("key") != null
    fun keyState(plugin: JSONObject): String = when {
        !keyRequired(plugin) -> ""
        keyConfigured(plugin.optString("id").removePrefix("mcp-")) -> "configured"
        else -> "required"
    }
    fun ready(plugin: JSONObject): Boolean = keyState(plugin) != "required"
    fun keyConfigured(server: String): Boolean = keys?.configured(server) == true
    fun saveKey(server: String, value: String) { requireNotNull(keys) { "插件密钥不可用" }.save(server, value) }
    fun clearKey(server: String) { requireNotNull(keys) { "插件密钥不可用" }.clear(server) }
    fun key(input: JSONObject): JSONObject {
        val id = input.getString("id")
        val plugin = requireNotNull(catalog.firstOrNull { it.optString("id") == id && it.has("mcp") }) { "未知插件" }
        require(installed(id.removePrefix("mcp-"))) { "插件尚未安装：$id" }
        require(keyRequired(plugin)) { "插件不需要密钥：$id" }
        val server = id.removePrefix("mcp-")
        when (val action = input.getString("action")) {
            "save" -> {
                require(input.keySet() == setOf("id", "action", "key")) { "请填写密钥" }
                val value = input.getString("key")
                require(value.isNotBlank()) { "请填写密钥" }
                saveKey(server, value)
            }
            "clear" -> {
                require(input.keySet() == setOf("id", "action")) { "清除密钥参数无效" }
                clearKey(server)
            }
            else -> error("不支持的操作：$action")
        }
        accounts?.invalidate(server)
        return JSONObject().put("configured", keyConfigured(server))
    }
    fun installed(server: String): Boolean {
        val declaration = catalog.firstOrNull { it.optString("id") == "mcp-$server" }?.optJSONObject("mcpServer") ?: return false
        installCheck?.let { return it(server) }
        val root = home ?: return false; val executable = node ?: return false
        if (!executable.isFile || !File(root, "mcp.mjs").isFile) return false
        if (!File(root, "node_modules/@modelcontextprotocol/sdk/package.json").isFile) return false
        val launch = declaration.optJSONObject("launch")
        if (launch?.optString("type") == "worker" && !File(root, "node_modules/" + launch.getString("module") + "/package.json").isFile) return false
        val assets = declaration.optJSONArray("assets") ?: JSONArray()
        for (index in 0 until assets.length()) if (!File(root, assets.getJSONObject(index).getString("file")).isFile) return false
        return true
    }
    private fun server(id: String): JSONObject? = configuration.optJSONObject("servers")?.optJSONObject(id)
    fun account(input: JSONObject): JSONObject {
        val id = input.getString("id")
        val plugin = requireNotNull(catalog.firstOrNull { it.optString("id") == id && it.has("mcp") }) { "未知插件" }
        require(installed(id.removePrefix("mcp-"))) { "插件尚未安装：$id" }
        val mode = plugin.optJSONObject("mcpServer")?.optJSONObject("account")?.optString("mode")
        require(!mode.isNullOrBlank()) { "插件不需要账号：$id" }
        val action = input.getString("action")
        val allowed = if (mode == "login") setOf("status", "cancel", "check", "login", "logout") else setOf("status", "cancel", "check")
        require(action in allowed) { "不支持的操作：$action" }
        return requireNotNull(accounts) { "插件账号不可用" }.action(id.removePrefix("mcp-"), action)
    }
    fun install(id: String) {
        val plugin = requireNotNull(catalog.firstOrNull { it.optString("id") == id && it.has("mcp") }) { "未知 MCP 插件：$id" }
        val declaration = plugin.optJSONObject("mcpServer") ?: throw McpInstallFailure("插件没有可安装的程序：$id")
        val root = requireNotNull(home) { "此平台暂不支持安装 MCP 插件" }
        val nodeExe = node?.takeIf(File::isFile) ?: findNode(env)
        if (nodeExe == null || findNpm(nodeExe, env) == null) throw McpInstallFailure("需要安装 Node.js", "https://nodejs.org/en/download")
        val list = DesktopMcp::class.java.getResourceAsStream("/mcp-files.txt")
            ?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readLines() } ?: throw McpInstallFailure("安装程序缺少插件文件")
        for (relative in list) {
            if (relative.isBlank()) continue
            val bytes = DesktopMcp::class.java.getResourceAsStream("/mcp/$relative")?.use { it.readBytes() } ?: throw McpInstallFailure("安装程序缺少文件：$relative")
            val target = File(root, relative); target.parentFile?.mkdirs(); Files.write(target.toPath(), bytes)
        }
        val folders = catalog.mapNotNull { item ->
            val name = item.optString("id")
            val declared = item.optJSONObject("mcpServer")
            if (name.startsWith("mcp-") && declared != null &&
                (declared.optJSONObject("account") != null || declared.optJSONObject("key") != null))
                name.removePrefix("mcp-") else null
        }.distinct().sorted().joinToString(",")
        val assets = JSONArray(); declaration.optJSONArray("assets")?.let { items -> for (index in 0 until items.length()) { val asset = items.getJSONObject(index)
            assets.put(JSONObject(asset.toString()).put("path", File(root, asset.getString("file")).path)) } }
        val manifest = File.createTempFile("reduction-mcp-install-", ".json")
        try {
            manifest.writeText(JSONObject().put("assets", assets).toString())
            val command = listOf(powershellPath(env), "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-File", File(root, "install.ps1").path,
                "-HomeDir", root.path, "-AccountsRoot", requireNotNull(accountRoot).path, "-AccountFolders", folders, "-ProbePath", File(requireNotNull(accountRoot), "probe").path,
                "-ProbeValue", PROBE_VALUE, "-ManifestPath", manifest.path, "-Node", nodeExe.path)
            val (exitCode, output) = (runScript ?: ::powershell)(command, root, env)
            val json = runCatching { output.trim().lineSequence().lastOrNull { it.isNotBlank() }?.let(::JSONObject) }.getOrNull()
            if (exitCode != 0 || json?.optBoolean("ok") != true) {
                when (json?.optString("code") ?: "install_failed") {
                    "node_required" -> throw McpInstallFailure("需要安装 Node.js", json?.optString("url")?.takeIf(String::isNotBlank) ?: "https://nodejs.org/en/download")
                    "download_failed" -> throw McpInstallFailure("下载或校验插件程序失败，请重试")
                    else -> throw McpInstallFailure("安装依赖失败，请检查网络后重试")
                }
            }
            if (!installed(id.removePrefix("mcp-"))) throw McpInstallFailure("安装结果无法确认，请重试")
        } finally { manifest.delete() }
    }
    fun tools(signal: CancelSignal, interactive: Boolean, guard: (ChatTool) -> ChatTool, permits: (String) -> Boolean): List<ChatTool> =
        catalog.filter { it.has("mcp") }.flatMap { plugin ->
            val id = plugin.optString("id")
            if (!installed(id.removePrefix("mcp-")) || !ready(plugin)) return@flatMap emptyList()
            val methods = plugin.optJSONObject("mcp") ?: return@flatMap emptyList()
            val names = plugin.getJSONArray("tools")
            (0 until names.length()).map { index -> val name = names.getString(index)
                guard(tool(id.removePrefix("mcp-"), name, methods.getJSONObject(name), signal, interactive) { permits(name) }) }
        }
    fun readGroups(): Set<String> = catalog.filter { it.has("mcp") && installed(it.optString("id").removePrefix("mcp-")) && ready(it) }
        .mapTo(linkedSetOf()) { ToolGroup.id(CapabilityProvider.MCP, CapabilityRisk.READ, it.optString("id").removePrefix("mcp-")) }
    fun closeAccounts() { accounts?.close() }
    fun localTurn() { accounts?.foreground() }
    private fun requiresAccount(server: String): Boolean = server(server)?.optJSONObject("account")?.optString("mode") == "login"
    fun tool(server: String, name: String, item: JSONObject, signal: CancelSignal, interactive: Boolean, allowed: () -> Boolean): ChatTool {
        val fields = item.getJSONObject("inputs"); val method = item.getString("method")
        val optional = strings(item.optJSONArray("optional")); val integers = strings(item.optJSONArray("integers"))
        return object : ChatTool {
            override val spec = ToolSpec(name, item.getString("description"), fields.keySet().sorted().map { key ->
                ToolParam(key, fields.getString(key), required = key !in optional, jsonType = if (key in integers) JsonType.Integer else JsonType.Text) })
            override val metadata = CapabilityMetadata(CapabilityRisk.READ, setOf(CapabilityResource.PROCESS, CapabilityResource.NETWORK), CapabilityProvider.MCP)
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val raw = JSONObject(argumentsJson); val input = JSONObject()
                for (key in fields.keySet()) {
                    if (!raw.has(key) || raw.isNull(key)) { require(key in optional) { "缺少参数：$key" }; continue }
                    if (key in integers) { val value = raw.getInt(key); require(value > 0) { "参数超出范围：$key" }; input.put(key, value) }
                    else { val value = raw.getString(key); require(value.isNotBlank() && value.length <= 2048); input.put(key, value) }
                }
                val declaration = catalog.firstOrNull { it.optString("id") == "mcp-$server" }
                if (declaration?.optJSONObject("mcpServer")?.optJSONObject("key") != null && !keyConfigured(server))
                    throw ToolProblem("not_configured", "需要填写密钥：请在插件设置中填写服务密钥")
                val manager = accounts ?: return deliver((query ?: ::readQuery)(server, method, input, signal))
                val secured = requiresAccount(server); val generation = manager.generation(server)
                fun checkAccess() { signal.ensureActive(); if (!allowed() || generation != manager.generation(server)) throw ToolProblem("permission", "插件不可用或账号已改变") }
                checkAccess(); if (secured) manager.ensure(server, interactive, signal); checkAccess()
                val reply = (query ?: ::readQuery)(server, method, input, signal); checkAccess(); return deliver(reply)
            }
            private fun deliver(reply: McpReply): ToolExecution {
                val pictures = reply.pictures
                require(pictures.size == ChatImage.listFromJson(JSONArray(pictures.map {
                    JSONObject().put("name", it.name).put("mediaType", it.mediaType).put("base64", it.base64) }).toString()).size) { "工具图片不完整或超限，请分批重试" }
                return ToolExecution(reply.text, pictures = pictures)
            }
        }
    }
    private fun strings(array: JSONArray?): Set<String> = if (array == null) emptySet() else (0 until array.length()).map { array.getString(it) }.toSet()
    private fun isolation(signal: CancelSignal) {
        ready.value; val probe = File(requireNotNull(accountRoot), "probe")
        check(probe.isFile && probe.readText().trim() == PROBE_VALUE)
        val code = """try{require('node:fs').readFileSync(process.argv[1]);process.exitCode=1}
            catch(e){process.exitCode=['EPERM','EACCES'].includes(e.code)?0:2}"""
        val runner = WorkspaceProcessRunner(sandbox!!(), {}); val target = requireNotNull(draft)
        val result = try {
            runner.executeShell("mcp-probe", listOf(WorkspaceMountRequest(target.path, target, true)), emptyList(),
                sandbox!!().commandDirectory(target), listOf(node().path, "-e", code, probe.path), emptyMap(),
                signal, 30, null, null, { signal.ensureActive() }, null)
        } catch (_: WorkspaceCommandCancelled) { throw ToolProblem("unavailable", "账号检查已取消") }
        check(result.exitCode == 0 && result.processTreeExited && !result.cancelled && !result.timedOut)
    }
    private fun node(): File = node?.takeIf(File::isFile) ?: throw ToolProblem("unavailable", "需要安装 Node.js")
    private fun execute(request: JSONObject, signal: CancelSignal, timeoutMillis: Long): Run {
        val input = JSONObject().put("config", configuration).put("request", request)
        val result = runProcess(listOf(node().path, File(requireNotNull(home), "mcp.mjs").path), home, input, signal, timeoutMillis)
        check(result.exited) { "MCP process tree has not exited" }; return result
    }
    private fun accountResult(state: String): JSONObject = JSONObject()
        .put("identity", when (state) { "ready", "completed" -> "ready"; "required" -> "required"; "cancelled" -> "cancelled"; "changed" -> "changed"; else -> "unknown" })
        .put("health", when (state) { "offline", "failed" -> "offline"; "ready", "completed", "required" -> "ready"; else -> "unknown" })
        .put("state", state)
    private fun accountState(id: String, action: String, signal: CancelSignal): JSONObject {
        val declaration = checkNotNull(server(id)) { "未知插件服务：$id" }
        val account = declaration.optJSONObject("account") ?: return accountResult("failed")
        if (account.optString("mode") == "login") isolation(signal)
        val result = execute(JSONObject().put("action", "account").put("server", id).put("operation", action), signal, if (action == "login") 120_000L else 45_000L)
        if (signal.isCancelled) return accountResult("cancelled")
        if (result.timedOut) return accountResult(if (action == "login") "cancelled" else "offline")
        val json = result.json ?: return accountResult("offline")
        return accountResult(json.optString("state").ifBlank { "offline" }).also {
            it.put("identity", json.optString("identity", it.getString("identity")))
            it.put("health", json.optString("health", it.getString("health")))
            for (key in listOf("initial", "loginStarted")) if (json.has(key)) it.put(key, json.get(key))
        }
    }
    private fun readQuery(id: String, method: String, input: JSONObject, signal: CancelSignal): McpReply {
        ready.value; val generation = requireNotNull(accounts).generation(id)
        fun active() { signal.ensureActive(); if (accounts.generation(id) != generation) throw ToolProblem("permission", "账号或授权已改变") }
        val result = AtomicReference<McpReply>(); val failure = AtomicReference<Throwable?>(); val used = AtomicBoolean()
        val target = requireNotNull(draft)
        val channel = WorkspaceCardChannel("mcp-card-" + UUID.randomUUID(), UUID.randomUUID().toString(), null) {
            if (!used.compareAndSet(false, true)) JSONObject().put("ok", false)
            else { runCatching { active(); result.set(runQuery(id, method, input, signal)); active() }.onFailure { failure.set(it) }; JSONObject().put("ok", failure.get() == null) }
        }
        val code = """fetch(process.env.REDUCTION_CARD_URL,{method:'POST',redirect:'error',body:JSON.stringify({token:process.env.REDUCTION_CARD_TOKEN})}).then(r=>r.json()).then(r=>{if(!r.ok)process.exitCode=1})"""
        val runner = WorkspaceProcessRunner(sandbox!!(), {})
        val command = try {
            runner.executeShell("mcp-query", listOf(WorkspaceMountRequest(target.path, target, true)), emptyList(),
                sandbox!!().commandDirectory(target), listOf(node().path, "-e", code), emptyMap(), signal, 45, null, channel, ::active, null)
        } catch (cancelled: WorkspaceCommandCancelled) {
            signal.ensureActive(); if (cancelled.result.timedOut) throw ToolProblem("unavailable", "插件查询超时，请检查连接")
            throw ToolProblem("unavailable", "插件查询已取消")
        }
        failure.get()?.let { throw it }; active()
        val reply = result.get() ?: throw ToolProblem("unavailable", "插件查询失败，请检查连接")
        if (command.exitCode != 0 || command.stdoutTruncated || command.stderrTruncated || command.cancelled || command.timedOut || !command.processTreeExited)
            throw ToolProblem("unavailable", "插件查询失败，请检查连接")
        return reply
    }
    private fun runQuery(id: String, method: String, input: JSONObject, signal: CancelSignal): McpReply {
        val result = execute(JSONObject().put("action", "query").put("server", id).put("method", method).put("arguments", input), signal, 45_000L)
        if (signal.isCancelled) signal.ensureActive()
        if (result.timedOut) throw ToolProblem("unavailable", "服务连接超时，请检查连接")
        val json = result.json
        if (result.code == 0 && json?.optBoolean("ok") == true) {
            val pictures = json.optJSONArray("pictures") ?: JSONArray(); val received = ChatImage.listFromJson(pictures.toString())
            require(received.size == pictures.length()) { "工具图片不完整或超限，请分批重试" }
            return McpReply(json.optString("text"), received)
        }
        return when (json?.optString("code")) {
            "M03" -> throw ToolProblem("permission", "当前工作区未授权该工具")
            "M06" -> throw ToolProblem("not_configured", "需要填写密钥：请在插件设置中填写服务密钥")
            "M04" -> throw ToolProblem("unavailable", "插件连接失败，请检查服务")
            else -> throw ToolProblem("unavailable", "插件查询失败，登录状态未改变")
        }
    }
    private fun runProcess(command: List<String>, directory: File, input: JSONObject, signal: CancelSignal, timeoutMillis: Long): Run {
        signal.ensureActive(); val process = ProcessBuilder(command).directory(directory).start(); val output = StringBuilder()
        val stdout = Thread({ runCatching { process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { output.append(it.readText()) } } },
            "mcp-process-stdout").apply { isDaemon = true; start() }
        val stderr = Thread({ runCatching { process.errorStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() } } },
            "mcp-process-stderr").apply { isDaemon = true; start() }
        val lock = Any(); var stopped: Boolean? = null
        fun stop(): Boolean = synchronized(lock) {
            stopped?.let { return it }
            val descendants = process.descendants().toList().reversed()
            descendants.forEach { runCatching { it.destroyForcibly() } }; runCatching { process.destroyForcibly() }
            val exited = runCatching { process.waitFor(30, TimeUnit.SECONDS) }.getOrDefault(false)
            val descendantsExited = descendants.all { handle -> runCatching { handle.onExit().get(10, TimeUnit.SECONDS); !handle.isAlive }.getOrDefault(!handle.isAlive) }
            val value = exited && descendantsExited && process.toHandle().descendants().noneMatch { it.isAlive }; stopped = value; value
        }
        val hook = signal.onCancel { stop() }; var cancelled = false; var timedOut = false; var treeExited = true
        try {
            runCatching { process.outputStream.bufferedWriter(StandardCharsets.UTF_8).use { it.write(input.toString()) } }
            if (!process.waitFor(timeoutMillis.coerceAtLeast(1), TimeUnit.MILLISECONDS)) { timedOut = true; treeExited = stop() }
            if (signal.isCancelled) { cancelled = true; treeExited = stop() && treeExited }
        } finally { hook.close(); if (process.isAlive) treeExited = stop() && treeExited; stdout.join(5000); stderr.join(5000) }
        val exit = if (process.isAlive) -1 else process.exitValue()
        val parsed = runCatching { output.toString().trim().lineSequence().lastOrNull { it.isNotBlank() }?.let(::JSONObject) }.getOrNull()
        return Run(exit, parsed, cancelled || timedOut, timedOut, treeExited)
    }
    companion object {
        const val PROBE_VALUE = "account-isolation"
        fun windows(data: File, sandbox: () -> WorkspaceSandbox): DesktopMcp? {
            if (File.separatorChar != '\\') return null
            val env = System.getenv(); val local = env["LOCALAPPDATA"] ?: return null
            val profile = env["USERPROFILE"] ?: env["HOME"] ?: return null
            return DesktopMcp(home = File(local, "ReductionMCP"), accountRoot = File(profile, ".reduction-mcp-accounts"),
                node = findNode(env), draft = File(DesktopBetaWorkspace(data).stateDirectory, "work/mcp-queries"), sandbox = sandbox, env = env)
        }
        fun findNode(env: Map<String, String> = System.getenv()): File? {
            env["REDUCTION_NODE"]?.let { configured -> File(configured).takeIf(File::isFile)?.let { return it } }
            runCatching {
                val jar = File(DesktopMcp::class.java.protectionDomain.codeSource.location.toURI())
                File(jar.parentFile?.parentFile, "card-runtime/node/node.exe")
            }.getOrNull()?.takeIf(File::isFile)?.let { return it }
            return env["PATH"].orEmpty().split(File.pathSeparator).map { File(it, "node.exe") }.firstOrNull(File::isFile)
        }
        fun findNpm(node: File?, env: Map<String, String> = System.getenv()): File? {
            node?.parentFile?.let { File(it, "npm.cmd") }?.takeIf(File::isFile)?.let { return it }
            return env["PATH"].orEmpty().split(File.pathSeparator).map { File(it, "npm.cmd") }.firstOrNull(File::isFile)
        }
        private fun powershellPath(env: Map<String, String>): String {
            val root = env["SystemRoot"] ?: return "powershell.exe"
            val bundled = File(root, "System32/WindowsPowerShell/v1.0/powershell.exe")
            return if (bundled.isFile) bundled.path else "powershell.exe"
        }
        private fun powershell(command: List<String>, directory: File, env: Map<String, String>): Pair<Int, String> {
            val process = ProcessBuilder(command).directory(directory).redirectErrorStream(true).apply { environment().putAll(env) }.start()
            process.outputStream.close(); val output = StringBuilder()
            val reader = Thread({ runCatching { process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { output.append(it.readText()) } } }, "mcp-install-output").apply { isDaemon = true; start() }
            if (!process.waitFor(300, TimeUnit.SECONDS)) {
                process.descendants().toList().reversed().forEach { runCatching { it.destroyForcibly() } }; process.destroyForcibly(); process.waitFor(10, TimeUnit.SECONDS)
            }
            reader.join(5000); return (if (process.isAlive) -1 else process.exitValue()) to output.toString()
        }
    }
}
