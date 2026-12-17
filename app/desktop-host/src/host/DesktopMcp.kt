package com.mindtravel.reduction.app.desktophost.host
import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.plugin.tool.workspace.*
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.api.model.*
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.workspace.*
import com.mindtravel.reduction.runtime.process.ChildProcesses
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
internal data class McpReply(val text: String, val pictures: List<ChatImage> = emptyList())
internal enum class McpApproval { DENY, ALLOW, ALLOW_TASK }
internal data class McpApprovalRequest(
    val id: String,
    val title: String,
    val message: String,
    val taskId: String?,
    val taskTitle: String,
    val tool: String,
    val description: String,
    val scopeParameter: String?,
    val scopeValue: String?,
    val commits: Boolean,
    /** The step cannot be undone: it commits, or the tool is declared irreversible. */
    val irreversible: Boolean = false,
    /** The text this step would type or send, when it has one; shortened. */
    val content: String = "",
)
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
    private val approval: ((McpApprovalRequest, (McpApproval) -> Unit) -> Unit)? = null,
    private val approvalResolved: ((String, String) -> Unit)? = null,
    private val confirmationsChanged: (() -> Unit)? = null,
    private val approvalTimeoutMillis: Long = 300_000L,
    private val queryTimeoutMillis: Long = 45_000L,
    private val closeTimeoutMillis: Long = 5_000L,
    private val direct: ((List<String>) -> JSONObject?)? = null,
    private val words: ((List<String>) -> String?)? = null,
    private val runScript: ((List<String>, File, Map<String, String>) -> Pair<Int, String>)? = null,
) {
    private var catalog: List<JSONObject> = emptyList()
    @Volatile internal var configuration: JSONObject = JSONObject().put("servers", JSONObject())
    private val toolCache = ConcurrentHashMap<String, Map<String, JSONObject>>()
    private val sessions = McpSessions()
    private inner class Consent {
        val scopes = linkedSetOf<String>()
        var taskWide = false
        var hook: AutoCloseable? = null
    }
    private val consents = object {
        private val lock = Any()
        private val tasks = java.util.IdentityHashMap<CancelSignal, Consent>()
        fun get(signal: CancelSignal): Consent {
            signal.ensureActive()
            val consent = synchronized(lock) {
                tasks[signal] ?: Consent().also { consent ->
                    tasks[signal] = consent
                    consent.hook = signal.onCancel { clear(signal) }
                }
            }
            if (signal.isCancelled) { clear(signal); signal.ensureActive() }
            return consent
        }
        fun clear(signal: CancelSignal) {
            val hook = synchronized(lock) { tasks.remove(signal)?.hook }
            runCatching { hook?.close() }
        }
        fun clearAll() {
            val hooks = synchronized(lock) {
                val list = tasks.values.mapNotNull { it.hook }
                tasks.clear(); list
            }
            hooks.forEach { runCatching { it.close() } }
        }
    }
    private inner class Confirmation(val request: McpApprovalRequest, val signal: CancelSignal) {
        private val lock = Any()
        private var state = "pending"
        private var hook: AutoCloseable? = null
        val outcome = CompletableFuture<McpApproval>()

        fun state(): String = synchronized(lock) { state }

        fun attach(close: AutoCloseable) {
            val keep = synchronized(lock) {
                if (state == "pending") { hook = close; true } else false
            }
            if (!keep) runCatching { close.close() }
        }

        fun closeHook() {
            val close = synchronized(lock) { hook.also { hook = null } }
            runCatching { close?.close() }
        }

        fun settle(next: String, decision: McpApproval): Boolean {
            val removed = synchronized(lock) {
                if (state != "pending") return false
                state = next
                hook?.let { runCatching { it.close() } }
                hook = null
                synchronized(confirmations) { confirmations.remove(request.id, this) }
            }
            outcome.complete(decision)
            runCatching { approvalResolved?.invoke(request.id, next) }
            if (removed) notifyConfirmationsChanged()
            return true
        }
    }

    private val confirmations = LinkedHashMap<String, Confirmation>()
    private val confirmationIds = AtomicLong()

    private fun notifyConfirmationsChanged() {
        runCatching { confirmationsChanged?.invoke() }
    }

    private fun clearConfirmations(signal: CancelSignal? = null) {
        val pending = synchronized(confirmations) {
            confirmations.values.filter { signal == null || it.signal === signal }
        }
        for (confirmation in pending) confirmation.settle("cancelled", McpApproval.DENY)
    }

    internal fun pendingConfirmations(): JSONArray = synchronized(confirmations) {
        JSONArray(confirmations.values.map { pending ->
            val request = pending.request
            JSONObject()
                .put("kind", "confirmation")
                .put("id", request.id)
                .apply { request.taskId?.let { put("ticket_id", it) } }
                .put("title", request.taskTitle)
                .put("tool", request.tool)
                .put("description", request.description)
                .apply {
                    request.scopeParameter?.let { put("scope_parameter", it) }
                    request.scopeValue?.let { put("scope_value", it) }
                }
                .put("commits", request.commits)
        })
    }

    internal fun answerConfirmation(id: String, decision: String): JSONObject {
        val answer = when (decision) {
            "allow" -> McpApproval.ALLOW
            "deny" -> McpApproval.DENY
            else -> throw IllegalArgumentException("确认结果只能是 allow 或 deny")
        }
        val pending = synchronized(confirmations) { confirmations[id] }
        if (pending != null) {
            val next = if (answer == McpApproval.DENY) "denied" else "approved"
            if (pending.settle(next, answer)) return JSONObject().put("ok", true).put("outcome", next)
        }
        return JSONObject().put("ok", true).put("outcome", "handled")
    }

    private val ready = lazy {
        val target = requireNotNull(draft); Files.createDirectories(target.toPath())
        check(target.toPath().toRealPath() == target.toPath())
    }
    val keys: McpKeyStore? = accountRoot?.let { root ->
        McpKeyStore(root) { if (sandbox != null) isolation(CancelSignal()) }
    }
    val accounts: McpAccounts? = if (home != null) McpAccounts(::accountState, onInvalidate = { id -> sessions.closeServer(id) }) else null
    private data class Run(val code: Int, val json: JSONObject?, val cancelled: Boolean, val timedOut: Boolean, val exited: Boolean)
    fun configure(plugins: List<JSONObject>) {
        catalog = plugins
        toolCache.clear()
        consents.clearAll()
        clearConfirmations()
        if (home != null) { refreshProgramFiles(); configuration = config(plugins); sessions.closeAll() }
    }
    @Volatile private var programFiles = McpProgramFiles.State.ABSENT
    /** An application update brings the installed helper along; a failed refresh leaves the old files. */
    private fun refreshProgramFiles() {
        val root = home ?: return
        if (installCheck != null) return
        programFiles = runCatching { McpProgramFiles.refresh(root) }.getOrElse {
            System.err.println("MCP program files could not be refreshed: " + it.javaClass.simpleName)
            programFiles
        }
        if (programFiles != McpProgramFiles.State.CURRENT) System.err.println("MCP program files: $programFiles in $root")
    }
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
        declaration.optString("cleanupTool").takeIf(String::isNotBlank)?.let { cleanup ->
            val methods = server.optJSONArray("methods")?.let { JSONArray(it.toString()) } ?: JSONArray()
            if ((0 until methods.length()).none { methods.optString(it) == cleanup }) methods.put(cleanup)
            server.put("methods", methods)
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
        if (programFiles == McpProgramFiles.State.NEEDS_INSTALL) return false
        if (!File(root, "node_modules/@modelcontextprotocol/sdk/package.json").isFile) return false
        val launch = declaration.optJSONObject("launch")
        if (launch?.optString("type") == "worker" && !File(root, "node_modules/" + launch.getString("module") + "/package.json").isFile) return false
        if (launch?.optString("type") == "stdio") {
            val declared = launch.optString("file")
            val program = if (File(declared).isAbsolute) File(declared) else File(root, declared)
            if (!program.isFile) return false
            if (File.separatorChar != '\\' && !program.canExecute()) return false
        }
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
        val list = McpProgramFiles.bundled() ?: throw McpInstallFailure("安装程序缺少插件文件")
        for (relative in list) {
            if (relative.isBlank()) continue
            val bytes = DesktopMcp::class.java.getResourceAsStream("/mcp/$relative")?.use { it.readBytes() } ?: throw McpInstallFailure("安装程序缺少文件：$relative")
            val target = File(root, relative); target.parentFile?.mkdirs(); Files.write(target.toPath(), bytes)
        }
        programFiles = McpProgramFiles.State.CURRENT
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
    private data class DeclaredTool(val risk: CapabilityRisk, val idempotent: Boolean)
    private fun catalogRisk(item: JSONObject): CapabilityRisk? {
        val value = item.optString("risk").trim().lowercase().takeIf { it.isNotEmpty() } ?: return null
        return when (value) {
            "read" -> CapabilityRisk.READ
            "mutate" -> CapabilityRisk.MUTATE
            "irreversible" -> CapabilityRisk.IRREVERSIBLE
            else -> error("未知工具风险声明：$value")
        }
    }
    private fun catalogIdempotent(item: JSONObject): Boolean? =
        if (item.has("idempotent")) item.getBoolean("idempotent") else null
    private fun emptySchema() = JSONObject().put("type", "object").put("properties", JSONObject())
    private fun mayCommit(item: JSONObject): Boolean = item.optBoolean("mayCommit", false)
    /**
     * The manifest may name the parameters the model is told about (`params`: name to description). The
     * service's other parameters keep their defaults and are not sent to the model; required ones always stay.
     * An empty description drops the service's own text for that parameter.
     */
    private fun offered(item: JSONObject, schema: JSONObject): JSONObject {
        val params = item.optJSONObject("params") ?: return schema
        val properties = schema.optJSONObject("properties") ?: return schema
        val required = schema.optJSONArray("required")?.let { list -> (0 until list.length()).map(list::optString) }.orEmpty()
        val kept = JSONObject()
        for (name in properties.keySet().sorted()) {
            if (!params.has(name) && name !in required) continue
            val entry = JSONObject(properties.get(name).toString())
            if (params.has(name)) params.optString(name).trim().let { if (it.isEmpty()) entry.remove("description") else entry.put("description", it) }
            kept.put(name, entry)
        }
        return JSONObject(schema.toString()).put("properties", kept)
    }
    private fun schemaFor(plugin: JSONObject, item: JSONObject, schema: JSONObject, risk: CapabilityRisk): JSONObject {
        val scope = plugin.optJSONObject("mcpServer")?.optString("consentScope")?.trim().orEmpty()
        if (!mayCommit(item) && (scope.isEmpty() || risk == CapabilityRisk.READ)) return schema
        val declared = JSONObject(schema.toString())
        val properties = declared.optJSONObject("properties") ?: JSONObject().also { declared.put("properties", it) }
        fun addDescription(name: String, text: String, create: Boolean = false) {
            val existing = properties.optJSONObject(name)
            if (existing == null) {
                if (create) properties.put(name, JSONObject().put("type", "string").put("description", text))
                return
            }
            val previous = existing.optString("description").trimEnd()
            val merged = if (previous.isEmpty()) text else previous + (if (previous.endsWith("。") || previous.endsWith(".")) "" else "。") + text
            properties.put(name, JSONObject(existing.toString()).put("description", merged))
        }
        if (scope.isNotEmpty() && risk != CapabilityRisk.READ) addDescription(scope, CONSENT_SCOPE_DESCRIPTION, create = true)
        if (mayCommit(item)) {
            addDescription("commits", COMMITS_DESCRIPTION, create = true)
            properties.put("commits", JSONObject(properties.getJSONObject("commits").toString()).put("type", "boolean"))
            val required = declared.optJSONArray("required") ?: JSONArray().also { declared.put("required", it) }
            if ((0 until required.length()).none { required.optString(it) == "commits" }) required.put("commits")
        }
        return declared
    }
    private fun serviceTools(server: String, signal: CancelSignal): Map<String, JSONObject> {
        val root = home ?: return emptyMap()
        val executable = node?.takeIf(File::isFile) ?: return emptyMap()
        if (!File(root, "mcp.mjs").isFile) return emptyMap()
        toolCache[server]?.let { return it }
        val result = runCatching {
            execute(JSONObject().put("action", "list").put("server", server), signal, 15_000L)
        }.getOrNull()
        val map = linkedMapOf<String, JSONObject>()
        val json = result?.json
        if (result != null && result.exited && !result.cancelled && !result.timedOut && result.code == 0 && json?.optBoolean("ok") == true) {
            val tools = json.optJSONArray("tools") ?: JSONArray()
            for (index in 0 until tools.length()) {
                val tool = tools.optJSONObject(index) ?: continue
                val name = tool.optString("name")
                if (name.isNotEmpty()) map[name] = JSONObject()
                    .put("inputSchema", tool.optJSONObject("inputSchema") ?: emptySchema())
                    .put("annotations", tool.optJSONObject("annotations") ?: JSONObject())
            }
        }
        if (!signal.isCancelled) toolCache[server] = map
        return map
    }
    private fun declared(server: String, name: String, item: JSONObject, serviceTools: Map<String, JSONObject>): DeclaredTool {
        val notes = serviceTools[name]?.optJSONObject("annotations")
        val risk = catalogRisk(item) ?: when {
            notes == null -> CapabilityRisk.MUTATE
            notes.optBoolean("destructiveHint", false) -> CapabilityRisk.IRREVERSIBLE
            notes.optBoolean("readOnlyHint", false) -> CapabilityRisk.READ
            else -> CapabilityRisk.MUTATE
        }
        val idempotent = catalogIdempotent(item) ?: when {
            notes == null -> false
            notes.optBoolean("idempotentHint", false) -> true
            notes.optBoolean("readOnlyHint", false) && !notes.optBoolean("destructiveHint", false) -> true
            else -> false
        }
        return DeclaredTool(risk, idempotent)
    }
    fun tools(signal: CancelSignal, interactive: Boolean, guard: (ChatTool) -> ChatTool, permits: (String) -> Boolean,
              task: ToolTask? = null): List<ChatTool> {
        val each = pluginTools(signal, interactive, guard, permits, task)
        val reachable = each.filter { permits(it.spec.name) }
        return if (reachable.isEmpty() || home == null) each else each + guard(program(reachable, signal))
    }
    /**
     * One call that does several steps: the model writes a short program, the program calls the
     * plugin tools it could have called one by one, and only what it shows comes back. Each call
     * inside runs as that tool always runs, with its own checks.
     */
    private fun program(reachable: List<ChatTool>, signal: CancelSignal): ChatTool = object : ChatTool {
        private val schema = JSONObject().put("type", "object").put("additionalProperties", false)
            .put("required", JSONArray().put("code"))
            .put("properties", JSONObject().put("code", JSONObject().put("type", "string").put("description", PROGRAM_CODE)))
        override val spec = ToolSpec.fromDeclaration(JSONObject().put("type", "function").put("function",
            JSONObject().put("name", "run_program").put("description", PROGRAM_DESCRIPTION).put("parameters", schema)))
        override val metadata = CapabilityMetadata(risk = CapabilityRisk.MUTATE,
            resources = setOf(CapabilityResource.PROCESS, CapabilityResource.NETWORK), provider = CapabilityProvider.MCP,
            idempotent = false)
        override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
        override fun executeWithOutcome(argumentsJson: String): ToolExecution {
            val raw = JSONObject(argumentsJson)
            ToolArguments.validate(schema, raw, "run_program")
            val request = JSONObject().put("action", "program").put("owner", "program").put("code", raw.getString("code")).put("timeout", 170)
            val reply = sessions.request(signal, "program", request, JSONObject(), 180_000L) { name, given ->
                val tool = reachable.firstOrNull { it.spec.name == name }
                    ?: return@request JSONObject().put("error", "没有 $name 这个工具")
                JSONObject().put("result", JSONObject().put("text", tool.executeWithOutcome(given.toString()).text))
            }
            val shown = reply.optJSONArray("shown")?.let { list -> (0 until list.length()).joinToString("\n") { list.optString(it) } }.orEmpty()
            val failed = reply.optString("error")
            return ToolExecution(listOf(shown, if (reply.optBoolean("cut")) PROGRAM_CUT else "",
                if (failed.isEmpty()) "" else PROGRAM_FAILED + failed).filter(String::isNotEmpty).joinToString("\n").ifEmpty { PROGRAM_SILENT })
        }
    }
    private fun pluginTools(signal: CancelSignal, interactive: Boolean, guard: (ChatTool) -> ChatTool, permits: (String) -> Boolean,
              task: ToolTask?): List<ChatTool> =
        catalog.filter { it.has("mcp") }.flatMap { plugin ->
            val id = plugin.optString("id")
            if (!installed(id.removePrefix("mcp-")) || !ready(plugin)) return@flatMap emptyList()
            val methods = plugin.optJSONObject("mcp") ?: return@flatMap emptyList()
            val names = plugin.getJSONArray("tools")
            val server = id.removePrefix("mcp-")
            val serviceTools = serviceTools(server, signal)
            // The plugin's usage notes are sent once, on the first tool the model may call, not on every tool.
            val all = (0 until names.length()).map(names::getString)
            val carrier = all.firstOrNull(permits) ?: all.firstOrNull()
            (0 until names.length()).map { index ->
                val name = names.getString(index)
                val item = methods.getJSONObject(name)
                val declaration = declared(server, item.getString("method"), item, serviceTools)
                val schema = schemaFor(plugin, item, offered(item, serviceTools[name]?.optJSONObject("inputSchema") ?: emptySchema()), declaration.risk)
                guard(tool(server, name, item, schema, declaration, signal, interactive, task, name == carrier) { permits(name) })
            }
        }
    fun groups(filter: (JSONObject) -> Boolean = { true }): Set<String> =
        catalog.filter { it.has("mcp") && filter(it) && installed(it.optString("id").removePrefix("mcp-")) && ready(it) }
        .flatMapTo(linkedSetOf()) { plugin ->
            val server = plugin.optString("id").removePrefix("mcp-")
            listOf(ToolGroup.id(CapabilityProvider.MCP, CapabilityRisk.READ, server),
                ToolGroup.id(CapabilityProvider.MCP, CapabilityRisk.MUTATE, server))
        }
    fun holders(): List<JSONObject> = sessions.holders()
    fun closeTask(signal: CancelSignal): JSONObject {
        consents.clear(signal)
        clearConfirmations(signal)
        return sessions.closeTask(signal)
    }
    fun closeAccounts() { consents.clearAll(); clearConfirmations(); sessions.closeAll(); accounts?.close() }
    fun localTurn() { accounts?.foreground(); takenOver = false }

    /** When a tool that yields to the person last acted on the desktop. */
    private val actedNs = AtomicLong(0)
    /** Desktop actions running this moment; a long batch keeps the stop key up for as long as it runs. */
    private val acting = java.util.concurrent.atomic.AtomicInteger()
    /** The person pressed stop; desktop actions stay stopped until they speak again. */
    @Volatile private var takenOver = false

    /** The assistant is operating the desktop just now, so the stop key is worth showing. */
    fun desktopActing(): Boolean {
        val acted = actedNs.get()
        if (takenOver) return false
        return acting.get() > 0 || acted != 0L && System.nanoTime() - acted < TimeUnit.SECONDS.toNanos(ACTING_WINDOW_SECONDS)
    }

    /**
     * The brake. The assistant never takes the person's mouse, so the person and the assistant work
     * side by side; this is how the person stops it. A waiting confirmation is refused, the running
     * desktop connection is closed so a batch in progress ends, and nothing more acts until the
     * person speaks again. Returns whether anything was stopped.
     */
    fun stopDesktop(): Boolean {
        val waiting = synchronized(confirmations) { confirmations.values.toList() }
        if (!desktopActing() && waiting.isEmpty()) return false
        takenOver = true
        for (confirmation in waiting) confirmation.settle("denied", McpApproval.DENY)
        val servers = configuration.optJSONObject("servers") ?: JSONObject()
        for (id in servers.keySet()) if (servers.optJSONObject(id)?.optBoolean("yieldsToUser") == true)
            runCatching { sessions.closeServer(id) }
        return true
    }
    private fun requiresAccount(server: String): Boolean = server(server)?.optJSONObject("account")?.optString("mode") == "login"
    private fun tool(server: String, name: String, item: JSONObject, schema: JSONObject, declared: DeclaredTool,
             signal: CancelSignal, interactive: Boolean, task: ToolTask?, carriesUsage: Boolean = true,
             allowed: () -> Boolean): ChatTool {
        val method = item.getString("method")
        return object : ChatTool {
            val usage = if (!carriesUsage) "" else catalog.firstOrNull { it.optString("id") == "mcp-$server" }?.optString("usage")?.trim().orEmpty()
            override val spec = ToolSpec.fromDeclaration(JSONObject().put("type", "function").put("function",
                JSONObject().put("name", name)
                    .put("description", item.getString("description") + if (usage.isEmpty()) "" else "\n" + usage)
                    .put("parameters", schema)))
            override val metadata = CapabilityMetadata(risk = declared.risk,
                resources = setOf(CapabilityResource.PROCESS, CapabilityResource.NETWORK), provider = CapabilityProvider.MCP,
                idempotent = declared.idempotent)
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val raw = JSONObject(argumentsJson)
                ToolArguments.validate(schema, raw, name)
                val input = JSONObject(raw.toString())
                // A batch may repeat the declaration on its inner steps; the service does not know that field.
                fun inner(value: Any?, top: Boolean): Boolean = when (value) {
                    is JSONObject -> {
                        var any = !top && value.remove("commits") == true
                        for (key in value.keySet().toList()) if (inner(value.opt(key), false)) any = true
                        any
                    }
                    is JSONArray -> (0 until value.length()).map { inner(value.opt(it), false) }.any { it }
                    else -> false
                }
                val commits = mayCommit(item) && (inner(input, true) or raw.getBoolean("commits"))
                val declaration = catalog.firstOrNull { it.optString("id") == "mcp-$server" }
                val keyRequired = declaration?.optJSONObject("mcpServer")?.optJSONObject("key") != null
                fun ensureKey() {
                    if (keyRequired && !keyConfigured(server))
                        throw ToolProblem("not_configured", "需要填写密钥：请在插件设置中填写服务密钥")
                }
                ensureKey()
                val manager = accounts
                val secured = requiresAccount(server)
                val generation = manager?.generation(server)
                fun active() {
                    signal.ensureActive()
                    if (!allowed() || (manager != null && generation != manager.generation(server))) {
                        sessions.dropOwnerServer(signal, server)
                        throw ToolProblem("permission", "插件不可用或账号已改变")
                    }
                }
                active()
                if (manager != null && secured) manager.ensure(server, interactive, signal)
                active()
                val risk = if (declared.risk == CapabilityRisk.IRREVERSIBLE || commits) CapabilityRisk.IRREVERSIBLE else declared.risk
                if (takenOver && risk != CapabilityRisk.READ && server(server)?.optBoolean("yieldsToUser") == true)
                    throw ToolProblem("denied", TAKEN_OVER)
                if (risk != CapabilityRisk.READ) {
                    val declarationText = server(server)?.toString()
                    confirm(server, name, method, item, input, risk, commits, signal, task)
                    active()
                    ensureKey()
                    if (server(server)?.toString() != declarationText)
                        throw ToolProblem("denied", "已停止 $name：确认已失效，工具或目标已改变")
                }
                if (mayCommit(item)) input.remove("commits")
                // A tool that can observe by itself is asked to: its own fields, where the call left them out.
                server(server)?.optJSONObject("observeAfter")?.optJSONObject("own")?.optJSONObject(method)?.let { own ->
                    for (key in own.keySet()) if (!input.has(key)) input.put(key, JSONObject(own.toString()).get(key))
                }
                val yields = risk != CapabilityRisk.READ && server(server)?.optBoolean("yieldsToUser") == true
                if (!yields) {
                    val reply = (query ?: ::readQuery)(server, method, input, signal)
                    active()
                    return deliver(raw, reply)
                }
                if (takenOver) throw ToolProblem("denied", TAKEN_OVER)
                actedNs.set(System.nanoTime()); acting.incrementAndGet()
                var straight = false
                val reply = try {
                    directly(server, method, input)?.also { straight = true } ?: (query ?: ::readQuery)(server, method, input, signal)
                } catch (error: Exception) {
                    // The stop key closes the connection under a running batch; say why it ended.
                    if (takenOver) throw ToolProblem("denied", TAKEN_OVER)
                    throw error
                } finally {
                    acting.decrementAndGet(); actedNs.set(System.nanoTime())
                }
                active()
                val after = observedAfter(server, input, signal, always = straight) ?: return deliver(raw, reply)
                return deliver(raw, McpReply(reply.text + "\n\n" + OBSERVED_AFTER + "\n" + after.text, reply.pictures + after.pictures))
            }
            private fun deliver(raw: JSONObject, given: McpReply): ToolExecution {
                // A window that describes no controls is given as its words and where they are; its picture
                // goes along only when this call asked for one.
                val window = rememberShown(server, given.text)
                val read = window?.takeIf { "$server/$it" in bare }?.let { wordsOn(server, it) }
                val asked = server(server)?.optJSONObject("direct")?.optJSONObject("frame")?.optString("picture").orEmpty()
                fun wanted(value: Any?): Boolean = when (value) {
                    is JSONObject -> value.keySet().any { (it == asked && value.opt(it) == true) || wanted(value.opt(it)) }
                    is JSONArray -> (0 until value.length()).any { wanted(value.opt(it)) }
                    else -> false
                }
                val reply = if (read == null) given else McpReply(given.text + "\n\n" + WORDS_SHOWN + "\n" + read.lines().take(400).joinToString("\n"),
                    if (asked.isNotEmpty() && wanted(raw)) given.pictures else emptyList())
                val pictures = reply.pictures
                require(pictures.size == ChatImage.listFromJson(JSONArray(pictures.map {
                    JSONObject().put("name", it.name).put("mediaType", it.mediaType).put("base64", it.base64) }).toString()).size) { "工具图片不完整或超限，请分批重试" }
                return ToolExecution(reply.text, pictures = pictures)
            }
        }
    }
    /**
     * A service may declare `observeAfter`: one read that shows the target after an action. Its result
     * rides on the action's own result, so the model does not spend a second call to look. Skipped when
     * the call observes by itself (`own` fills that in per tool), when the target is not named, or when the read fails.
     */
    /**
     * Input a service would take the person's keyboard and pointer for is first handed straight to the
     * window. Each action is sent once. When the window's picture did not change, the same request made
     * again goes to the service as asked.
     */
    private val sentStraight = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val shownAt = java.util.concurrent.ConcurrentHashMap<String, List<Pair<String, String>>>()
    /** Remembers, from what the service last said about a window, where its picture sat and how much it was shrunk. */
    private fun rememberShown(server: String, text: String): String? {
        val frame = server(server)?.optJSONObject("direct")?.optJSONObject("frame") ?: return null
        fun number(name: String, within: String = text) =
            Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*(-?[0-9.]+)").find(within)?.groupValues?.get(1)
        val window = number(frame.optString("window")) ?: return null
        val scale = number(frame.optString("scale")) ?: return null
        val bounds = Regex("\"" + Regex.escape(frame.optString("bounds")) + "\"\\s*:\\s*\\{[^}]*\\}").find(text)?.value ?: return null
        shownAt["$server/$window"] = listOf("scale" to scale, "left" to (number("x", bounds) ?: return null), "top" to (number("y", bounds) ?: return null))
        // The last count of controls the service gave for this window says whether it describes any.
        frame.optString("controls").takeIf(String::isNotEmpty)?.let { name ->
            Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*([0-9]+)").findAll(text).lastOrNull()?.groupValues?.get(1)?.let { count ->
                if (count == "0") bare += "$server/$window" else bare -= "$server/$window"
            }
        }
        return window
    }
    private fun directly(server: String, method: String, input: JSONObject): McpReply? {
        val rule = server(server)?.optJSONObject("direct") ?: return null
        val asked = rule.optJSONObject("when") ?: return null
        val window = input.opt(rule.optString("window"))?.toString() ?: return null
        // A window that describes none of its controls takes nothing the service sends in the background either.
        if ("$server/$window" !in bare && asked.keySet().any { input.opt(it)?.toString() != asked.get(it).toString() }) return null
        val actions = rule.optJSONObject("methods") ?: return null
        fun names(from: JSONObject, key: String) = from.optJSONArray(key)?.let { list -> (0 until list.length()).map(list::getString) }.orEmpty()
        fun call(method: String, given: JSONObject): List<String>? {
            val action = actions.optJSONObject(method) ?: return null
            if (names(action, "unless").any(given::has)) return null
            // A place in the picture means nothing without knowing where the picture sat and how much it was shrunk.
            val place = names(action, "placed").filter(given::has)
            val shown = if (place.isEmpty()) emptyList() else shownAt["$server/$window"] ?: return null
            val encoder = java.util.Base64.getEncoder()
            fun value(text: String) = encoder.encodeToString(text.toByteArray(Charsets.UTF_8))
            return listOf("--deliver", action.getString("action"), "--window", value(window)) +
                (names(action, "pass") + place).filter(given::has).flatMap { listOf("--$it", value(given.get(it).toString())) } +
                shown.flatMap { (name, number) -> listOf("--$name", value(number)) }
        }
        val batch = rule.optJSONObject("batch")?.takeIf { it.optString("method") == method }
        val calls = if (batch == null) listOf(call(method, input) ?: return null) else {
            val steps = input.optJSONArray(batch.getString("steps")) ?: return null
            (0 until steps.length()).map { index ->
                val step = steps.optJSONObject(index) ?: return null
                call(step.optString(batch.getString("tool")), step.optJSONObject(batch.getString("arguments")) ?: JSONObject()) ?: return null
            }.ifEmpty { return null }
        }
        val key = "$server/$window/$method"
        if (sentStraight.remove(key)) return null
        var changed = false
        // In a batch, what came into view after each step is kept, so many screens are read in one call.
        val seen = LinkedHashSet<String>()
        for ((index, arguments) in calls.withIndex()) {
            if (index > 0) Thread.sleep(batch?.let { input.optLong(it.optString("delay"), 150L) }?.coerceIn(0L, 2_000L) ?: 0L)
            val answer = (direct ?: ::sendStraight)(arguments)?.takeIf { it.optBoolean("delivered") }
                ?: return if (index == 0) null else McpReply(SENT_STRAIGHT + "只送出了前 $index 步。")
            if (answer.optDouble("changed", 0.0) >= 0.002) changed = true
            if (calls.size > 1 && index < calls.lastIndex && "$server/$window" in bare)
                wordsOn(server, window)?.lineSequence()?.mapTo(seen) { it.substringAfter(' ').substringAfter(' ') }
        }
        val passed = seen.filter(String::isNotBlank).take(600).takeIf { it.isNotEmpty() }
            ?.joinToString("\n", "\n" + WORDS_PASSED + "\n").orEmpty()
        if (changed) return McpReply(SENT_STRAIGHT + passed)
        sentStraight += key
        return McpReply(SENT_STRAIGHT + STRAIGHT_UNCHANGED)
    }
    private fun helper(arguments: List<String>): String? {
        val program = env["REDUCTION_WORKSPACE_HELPER"]?.takeIf(String::isNotBlank)?.let { File(File(it).parentFile, "ReductionPet.exe") }
            ?.takeIf(File::isFile) ?: return null
        return try {
            val process = ProcessBuilder(listOf(program.path) + arguments).redirectErrorStream(true).start()
            process.outputStream.close()
            val text = process.inputStream.bufferedReader(Charsets.UTF_8).readText()
            if (!process.waitFor(15, TimeUnit.SECONDS)) { process.destroyForcibly(); return null }
            text.takeIf { process.exitValue() == 0 }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt(); null
        } catch (_: Exception) { null }
    }
    private fun sendStraight(arguments: List<String>): JSONObject? =
        helper(arguments)?.trim()?.lines()?.lastOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }
    /** The words a window shows, one line each as "x y words", placed in the picture the service last described. */
    private fun wordsOn(server: String, window: String): String? {
        val shown = shownAt["$server/$window"] ?: return null
        val encoder = java.util.Base64.getEncoder()
        fun value(text: String) = encoder.encodeToString(text.toByteArray(Charsets.UTF_8))
        val arguments = listOf("--read", "--window", value(window)) + shown.flatMap { (name, number) -> listOf("--$name", value(number)) }
        return (words ?: ::helper)(arguments)?.trim()?.takeIf(String::isNotEmpty)
    }
    private val bare = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private fun observedAfter(server: String, input: JSONObject, signal: CancelSignal, always: Boolean = false): McpReply? {
        val rule = server(server)?.optJSONObject("observeAfter") ?: return null
        fun names(key: String) = rule.optJSONArray(key)?.let { list -> (0 until list.length()).map(list::getString) }.orEmpty()
        if ((!always && names("unless").any(input::has)) || names("require").any { !input.has(it) }) return null
        val arguments = JSONObject(rule.optJSONObject("arguments")?.toString() ?: "{}")
        for (name in names("carry")) if (input.has(name)) arguments.put(name, input.get(name))
        return try {
            Thread.sleep(rule.optLong("settleMillis", 0L).coerceIn(0L, 2_000L))
            (query ?: ::readQuery)(server, rule.getString("method"), arguments, signal)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt(); null
        } catch (_: Exception) { null }
    }
    private fun consentScope(server: String, input: JSONObject): Pair<String, String>? {
        val parameter = server(server)?.optString("consentScope")?.trim().orEmpty()
        if (parameter.isEmpty()) return null
        val value = input.opt(parameter) ?: return null
        val text = when (value) { is String -> value; is Number -> value.toString(); else -> return null }
        if (text.isBlank()) return null
        return parameter to text
    }
    private fun confirm(server: String, name: String, method: String, item: JSONObject, input: JSONObject,
                        risk: CapabilityRisk, commits: Boolean, signal: CancelSignal, task: ToolTask?) {
        // Work the person can watch and stop with one key is not asked about step by step: the model
        // says which call sends, saves or deletes, and only that one waits for a yes.
        if (risk != CapabilityRisk.IRREVERSIBLE && server(server)?.optBoolean("yieldsToUser") == true) return
        val scope = consentScope(server, input)
        val remembered = if (risk != CapabilityRisk.IRREVERSIBLE && scope != null) consents.get(signal) else null
        if (scope != null && remembered != null && (remembered.taskWide || scope.second in remembered.scopes)) return
        val ask = approval ?: throw ToolProblem("denied", "已停止 $name：需要用户确认后才能执行")
        val description = item.optString("description").lineSequence().firstOrNull()?.trim().orEmpty()
        val title = if (risk == CapabilityRisk.IRREVERSIBLE) "确认执行不可逆的工具" else "确认执行会修改的工具"
        val riskLabel = if (risk == CapabilityRisk.IRREVERSIBLE) "这是不可逆操作，执行后无法撤销。" else "这会修改外部状态。"
        val previous = if (risk == CapabilityRisk.IRREVERSIBLE) emptyList() else remembered?.scopes?.toList().orEmpty()
        val scopeLine = when {
            scope == null -> ""
            previous.isNotEmpty() && scope.second !in previous ->
                "\n同意范围：${scope.first}=${scope.second}（范围已变化：之前同意的是 ${previous.joinToString("、")}，需要重新确认）"
            else -> "\n同意范围：${scope.first}=${scope.second}"
        }
        val taskTitle = task?.title?.takeIf(String::isNotBlank) ?: "当前对话"
        val message = "任务：$taskTitle\n工具：$name\n服务：$server\n操作：$method" +
            (if (description.isNotEmpty()) "（$description）" else "") +
            "\n内容：${input.toString().take(4000)}$scopeLine\n是否会提交：${if (commits) "是" else "否"}\n$riskLabel"
        val request = McpApprovalRequest(
            id = "confirm-" + confirmationIds.incrementAndGet(),
            title = title,
            message = message,
            taskId = task?.id?.takeIf(String::isNotBlank),
            taskTitle = taskTitle,
            tool = name,
            description = description,
            scopeParameter = scope?.first,
            scopeValue = scope?.second,
            commits = commits,
            irreversible = risk == CapabilityRisk.IRREVERSIBLE,
            content = input.optString("text").take(60),
        )
        val pending = Confirmation(request, signal)
        synchronized(confirmations) { confirmations[request.id] = pending }
        notifyConfirmationsChanged()
        val hook = signal.onCancel { pending.settle("cancelled", McpApproval.DENY) }
        pending.attach(hook)
        try {
            if (pending.state() == "pending") {
                ask(request) { decision ->
                    pending.settle(if (decision == McpApproval.DENY) "denied" else "approved", decision)
                }
            }
            var timedOut = false
            var decision: McpApproval? = try {
                pending.outcome.get(approvalTimeoutMillis, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                timedOut = true; null
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                pending.settle("cancelled", McpApproval.DENY)
                null
            } catch (_: Exception) { null }
            if (timedOut) {
                if (pending.settle("expired", McpApproval.DENY)) {
                    throw ToolProblem("expired", "已停止 $name：确认已过期，未执行")
                }
                decision = pending.outcome.getNow(McpApproval.DENY)
            }
            signal.ensureActive()
            when (pending.state()) {
                "expired" -> throw ToolProblem("expired", "已停止 $name：确认已过期，未执行")
                "approved" -> {
                    if (decision == null || decision == McpApproval.DENY)
                        throw ToolProblem("denied", "已停止 $name：需要用户确认后才能执行")
                    if (risk != CapabilityRisk.IRREVERSIBLE && scope != null) {
                        val consent = consents.get(signal)
                        consent.scopes += scope.second
                        if (decision == McpApproval.ALLOW_TASK) consent.taskWide = true
                    }
                }
                else -> throw ToolProblem("denied", "已停止 $name：需要用户确认后才能执行")
            }
        } finally {
            if (pending.state() == "pending") pending.settle("cancelled", McpApproval.DENY)
            pending.closeHook()
        }
    }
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
        ready.value
        val manager = requireNotNull(accounts)
        val generation = manager.generation(id)
        fun active() {
            signal.ensureActive()
            if (manager.generation(id) != generation) {
                sessions.dropOwnerServer(signal, id)
                throw ToolProblem("permission", "账号或授权已改变")
            }
        }
        active()
        val reply = runQuery(id, method, input, signal)
        active()
        return reply
    }
    private fun runQuery(id: String, method: String, input: JSONObject, signal: CancelSignal): McpReply {
        val request = JSONObject().put("action", "query").put("server", id).put("method", method).put("arguments", input)
        node(); requireNotNull(home)
        // A tool that runs a whole batch declares how long one call may take; the wait here outlasts it a little.
        val declared = server(id)?.optJSONObject("timeouts")?.optLong(method, 0L) ?: 0L
        val wait = if (declared > 0) maxOf(queryTimeoutMillis, declared * 1000 + 5_000L) else queryTimeoutMillis
        val json = sessions.request(signal, id, request, configuration, wait)
        if (json.optBoolean("ok") == true) {
            val pictures = json.optJSONArray("pictures") ?: JSONArray(); val received = ChatImage.listFromJson(pictures.toString())
            require(received.size == pictures.length()) { "工具图片不完整或超限，请分批重试" }
            return McpReply(json.optString("text"), received)
        }
        return when (json.optString("code")) {
            "M03" -> throw ToolProblem("permission", "当前工作区未授权该工具")
            "M06" -> throw ToolProblem("not_configured", "需要填写密钥：请在插件设置中填写服务密钥")
            "M07" -> throw ToolProblem("not_installed", "插件没装好：本机程序不存在或无法启动")
            "M04" -> throw ToolProblem("unavailable", "插件连接失败，请检查服务")
            "M05" -> {
                val detail = json.optString("detail").trim()
                throw ToolProblem("unavailable", when {
                    detail == "timeout" -> "工具在限定时间内没有返回"
                    detail.isNotEmpty() -> detail
                    else -> "工具没有返回内容"
                })
            }
            else -> throw ToolProblem("unavailable", "插件查询失败，登录状态未改变")
        }
    }
    private class McpTimeout : RuntimeException()
    private class McpSession(val serverId: String, val process: Process, val startedAt: Long) {
        private val writeLock = Any()
        private val ids = AtomicLong()
        private val pending = ConcurrentHashMap<Long, CompletableFuture<JSONObject>>()
        /** While a program runs, each tool it reaches for is answered here, by the request that started it. */
        private val needs = ConcurrentHashMap<Long, (String, JSONObject) -> JSONObject>()
        @Volatile var lastUsedAt = startedAt
        @Volatile var requests = 0L
        val pid: Long get() = process.pid()
        init {
            val stdout = process.inputStream.bufferedReader(StandardCharsets.UTF_8)
            val stderr = process.errorStream.bufferedReader(StandardCharsets.UTF_8)
            Thread({
                try {
                    while (true) {
                        val line = stdout.readLine() ?: break
                        val reply = runCatching { JSONObject(line) }.getOrNull() ?: continue
                        if (reply.has("need")) {
                            val answer = needs[reply.optLong("for", -1)]
                            Thread({
                                val told = runCatching {
                                    (answer ?: throw ToolProblem("unavailable", "程序已经结束"))(
                                        reply.optString("tool"), reply.optJSONObject("arguments") ?: JSONObject())
                                }.getOrElse { JSONObject().put("error", it.message ?: it.javaClass.simpleName) }
                                runCatching { write(told.put("answer", reply.getLong("need")).toString()) }
                            }, "mcp-session-$serverId-need").apply { isDaemon = true; start() }
                            continue
                        }
                        pending.remove(reply.optLong("id", -1))?.complete(reply)
                    }
                } catch (_: Exception) {
                } finally {
                    val waiting = pending.values.toList(); pending.clear()
                    waiting.forEach { it.completeExceptionally(ToolProblem("unavailable", "插件连接已断开，请检查服务")) }
                }
            }, "mcp-session-$serverId-reader").apply { isDaemon = true; start() }
            Thread({ runCatching { stderr.use { it.readText() } } }, "mcp-session-$serverId-stderr")
                .apply { isDaemon = true; start() }
        }
        private fun write(line: String) = synchronized(writeLock) {
            process.outputStream.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
            process.outputStream.flush()
        }
        fun request(configuration: JSONObject, request: JSONObject, timeoutMillis: Long, signal: CancelSignal,
                    needed: ((String, JSONObject) -> JSONObject)? = null): JSONObject {
            signal.ensureActive()
            val id = ids.incrementAndGet()
            val future = CompletableFuture<JSONObject>()
            pending[id] = future
            needed?.let { needs[id] = it }
            val hook = signal.onCancel { future.completeExceptionally(CancellationException("回复已取消")) }
            try {
                val line = JSONObject().put("id", id).put("config", configuration).put("request", request).toString()
                write(line)
                requests++
                lastUsedAt = System.currentTimeMillis()
                return try {
                    future.get(timeoutMillis, TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    throw McpTimeout()
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException("回复已取消")
                } catch (failed: ExecutionException) {
                    signal.ensureActive()
                    val cause = failed.cause
                    if (cause is CancellationException) throw cause
                    throw ToolProblem("unavailable", "插件连接已断开，请检查服务")
                }
            } finally { hook.close(); pending.remove(id); needs.remove(id) }
        }
        fun cleanup(configuration: JSONObject, tool: String, timeoutMillis: Long): JSONObject {
            val id = ids.incrementAndGet()
            val future = CompletableFuture<JSONObject>()
            pending[id] = future
            return try {
                val request = JSONObject().put("action", "query").put("server", serverId)
                    .put("method", tool).put("arguments", JSONObject())
                val line = JSONObject().put("id", id).put("config", configuration).put("request", request).toString()
                synchronized(writeLock) {
                    process.outputStream.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                    process.outputStream.flush()
                }
                val reply = future.get(timeoutMillis, TimeUnit.MILLISECONDS)
                JSONObject().put("tool", tool).put("ok", reply.optBoolean("ok", false))
                    .apply { if (reply.has("code")) put("code", reply.optString("code")) }
            } catch (_: Exception) {
                JSONObject().put("tool", tool).put("ok", false)
            } finally { pending.remove(id) }
        }
        fun close(gracefulMillis: Long, cleanup: JSONObject? = null): JSONObject {
            val started = System.nanoTime()
            val alive = process.isAlive
            val captured = runCatching { process.toHandle().descendants().toList() }.getOrDefault(emptyList())
            if (alive) {
                runCatching {
                    synchronized(writeLock) {
                        process.outputStream.write((JSONObject().put("request", JSONObject().put("action", "close")).toString() + "\n")
                            .toByteArray(StandardCharsets.UTF_8))
                        process.outputStream.flush()
                    }
                }
            } else runCatching { process.outputStream.close() }
            val graceful = !alive || runCatching { process.waitFor(gracefulMillis, TimeUnit.MILLISECONDS) }.getOrDefault(false)
            var forced = false
            if (!graceful) {
                forced = true
                captured.reversed().forEach { runCatching { it.destroyForcibly() } }
                runCatching { process.destroyForcibly() }
                runCatching { process.waitFor(10, TimeUnit.SECONDS) }
            }
            val handles = (captured + runCatching { process.toHandle().descendants().toList() }.getOrDefault(emptyList()))
                .distinctBy { it.pid() }
            val living = handles.filter { runCatching { it.isAlive }.getOrDefault(false) }
            if (living.isNotEmpty()) {
                forced = true
                living.reversed().forEach { runCatching { it.destroyForcibly() } }
                living.forEach { runCatching { it.onExit().get(10, TimeUnit.SECONDS) } }
            }
            val treeExited = !process.isAlive && handles.none { runCatching { it.isAlive }.getOrDefault(false) }
            if (treeExited) ChildProcesses.unregister(process)
            val exit = if (process.isAlive) null else process.exitValue()
            return JSONObject().put("server", serverId).put("pid", pid)
                .put("exitCode", exit ?: JSONObject.NULL).put("treeExited", treeExited).put("forced", forced)
                .put("elapsedMs", (System.nanoTime() - started) / 1_000_000)
                .apply { if (cleanup != null) put("cleanup", cleanup) }
        }
    }
    private class McpOwner(val id: Long, val signal: CancelSignal) {
        val sessions = linkedMapOf<String, McpSession>()
        val receipts = mutableListOf<JSONObject>()
        var hook: AutoCloseable? = null
    }
    private inner class McpSessions {
        private val lock = Any()
        private val ids = AtomicLong()
        private val owners = java.util.IdentityHashMap<CancelSignal, McpOwner>()
        private val completed = java.util.WeakHashMap<CancelSignal, List<JSONObject>>()
        private fun owner(signal: CancelSignal): McpOwner {
            signal.ensureActive()
            val owner: McpOwner; val fresh: Boolean
            synchronized(lock) {
                val existing = owners[signal]
                if (existing == null) { owner = McpOwner(ids.incrementAndGet(), signal); owners[signal] = owner; fresh = true }
                else { owner = existing; fresh = false }
            }
            if (fresh) {
                val hook = signal.onCancel { closeOwner(owner) }
                var closeNow = false
                synchronized(lock) {
                    if (owners[signal] === owner && !signal.isCancelled) owner.hook = hook else closeNow = true
                }
                if (closeNow) { runCatching { hook.close() }; closeOwner(owner); signal.ensureActive() }
            }
            return owner
        }
        private fun closeSession(owner: McpOwner, serverId: String, session: McpSession, cleanup: JSONObject? = null): JSONObject {
            val evidence = session.close(closeTimeoutMillis, cleanup)
            synchronized(owner) { owner.receipts += evidence }
            return evidence
        }
        private fun drop(owner: McpOwner, serverId: String): JSONObject? {
            val session = synchronized(lock) { owner.sessions.remove(serverId) } ?: return null
            return closeSession(owner, serverId, session)
        }
        private fun start(serverId: String): McpSession {
            val root = home ?: throw ToolProblem("unavailable", "插件连接失败，请检查服务")
            val process = try {
                ChildProcesses.register(ProcessBuilder(node().path, File(root, "mcp.mjs").path, "--session").directory(root).start())
            } catch (_: Exception) { throw ToolProblem("unavailable", "插件连接失败，请检查服务") }
            return McpSession(serverId, process, System.currentTimeMillis())
        }
        fun request(signal: CancelSignal, serverId: String, request: JSONObject, configuration: JSONObject,
                    timeoutMillis: Long, needed: ((String, JSONObject) -> JSONObject)? = null): JSONObject {
            val owner = owner(signal)
            val session = synchronized(lock) {
                owner.sessions.getOrPut(serverId) { start(serverId) }
            }
            return try {
                session.request(configuration, request, timeoutMillis, signal, needed)
            } catch (timeout: McpTimeout) {
                drop(owner, serverId)
                throw ToolProblem("unavailable", "插件查询超时，请检查连接")
            } catch (cancelled: CancellationException) {
                drop(owner, serverId)
                throw cancelled
            } catch (problem: ToolProblem) {
                drop(owner, serverId)
                throw problem
            }
        }
        fun dropOwnerServer(signal: CancelSignal, serverId: String) {
            val owner = synchronized(lock) { owners[signal] } ?: return
            runCatching { drop(owner, serverId) }
        }
        fun closeServer(serverId: String) {
            val targets = synchronized(lock) {
                owners.values.mapNotNull { owner -> owner.sessions[serverId]?.let { owner to it } }
            }
            for ((owner, _) in targets) runCatching { drop(owner, serverId) }
        }
        private fun closeOwner(owner: McpOwner): List<JSONObject> {
            val sessions: List<Pair<String, McpSession>>
            val hook: AutoCloseable?
            synchronized(lock) {
                val present = owners.entries.any { it.value === owner }
                if (!present) return synchronized(owner) { owner.receipts.toList() }
                owners.entries.removeAll { it.value === owner }
                sessions = owner.sessions.toList()
                owner.sessions.clear()
                hook = owner.hook
                owner.hook = null
            }
            runCatching { hook?.close() }
            for ((serverId, session) in sessions) runCatching {
                val cleanup = if (owner.signal.isCancelled)
                    server(serverId)?.optString("cleanupTool")?.takeIf(String::isNotBlank)?.let { tool ->
                        session.cleanup(configuration, tool, closeTimeoutMillis)
                    } else null
                closeSession(owner, serverId, session, cleanup)
            }
            val receipts = synchronized(owner) { owner.receipts.toList() }
            if (owner.signal.isCancelled) synchronized(lock) { completed[owner.signal] = receipts }
            return receipts
        }
        fun closeTask(signal: CancelSignal): JSONObject {
            val owner = synchronized(lock) { owners[signal] }
            if (owner != null) {
                val receipts = closeOwner(owner)
                return JSONObject().put("closed", JSONArray(receipts))
            }
            val receipts = synchronized(lock) { completed.remove(signal) } ?: emptyList()
            return JSONObject().put("closed", JSONArray(receipts))
        }
        fun closeAll() {
            val all = synchronized(lock) { owners.values.toList() }
            all.forEach { runCatching { closeOwner(it) } }
        }
        fun holders(): List<JSONObject> = synchronized(lock) {
            owners.values.flatMap { owner ->
                owner.sessions.map { (serverId, session) ->
                    JSONObject().put("owner", owner.id).put("server", serverId).put("pid", session.pid)
                        .put("startedAt", session.startedAt).put("lastUsedAt", session.lastUsedAt)
                        .put("requests", session.requests).put("alive", session.process.isAlive)
                }
            }
        }
    }
    private fun runProcess(command: List<String>, directory: File, input: JSONObject, signal: CancelSignal, timeoutMillis: Long): Run {
        signal.ensureActive(); val process = ChildProcesses.register(ProcessBuilder(command).directory(directory).start()); val output = StringBuilder()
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
        } finally { hook.close(); if (process.isAlive) treeExited = stop() && treeExited; stdout.join(5000); stderr.join(5000); if (!process.isAlive) ChildProcesses.unregister(process) }
        val exit = if (process.isAlive) -1 else process.exitValue()
        val parsed = runCatching { output.toString().trim().lineSequence().lastOrNull { it.isNotBlank() }?.let(::JSONObject) }.getOrNull()
        return Run(exit, parsed, cancelled || timedOut, timedOut, treeExited)
    }
    companion object {
        const val PROBE_VALUE = "account-isolation"
        const val ACTING_WINDOW_SECONDS = 30L
        const val OBSERVED_AFTER = "动作后的画面："
        const val SENT_STRAIGHT = "已直接送到窗口，没有占用键鼠。"
        const val WORDS_SHOWN = "这个窗口不提供控件，下面是画面上的文字（每行：x y 文字；x y 是这行字的中心，可直接用来点）："
        const val WORDS_PASSED = "各步之间出现过的文字："
        const val STRAIGHT_UNCHANGED = "画面没有变化；确认没生效的话，原样再调用一次，会改用键鼠。"
        const val PROGRAM_DESCRIPTION = "一次调用里连着做多步：写一小段 JavaScript，用 await tools.工具名({参数}) 调用你本来就能调用的插件工具（返回 {text}），用 show(...) 给出你要看的内容；没 show 的不会回来。多步操作优先用它，少看图。"
        const val PROGRAM_CODE = "程序正文，可用 await。memo 对象里的值留到下一次调用；wait(毫秒) 可以等一下。"
        const val PROGRAM_CUT = "（输出太长，后面的没有给出；筛一下再 show。）"
        const val PROGRAM_FAILED = "程序中断："
        const val PROGRAM_SILENT = "程序跑完了，没有 show 任何内容。"
        const val TAKEN_OVER = "用户按了停止，已停下。等用户再开口后继续，这之前不要用任何办法操作界面。"
        const val CONSENT_SCOPE_DESCRIPTION = "同意范围：填这次要操作的目标（例如目标程序或窗口所属程序的进程号）。同一任务里同意过同一个值后，这个值范围内会修改的调用不再询问；换一个值会重新确认。"
        const val COMMITS_DESCRIPTION = "只有这一次调用本身会发送消息、保存文件、删除内容或关闭未保存的窗口时填 true（会先向用户预告）；点选、打开、输入文字都填 false。"
        fun windows(data: File, sandbox: () -> WorkspaceSandbox,
                    approval: ((McpApprovalRequest, (McpApproval) -> Unit) -> Unit)? = null,
                    approvalResolved: ((String, String) -> Unit)? = null,
                    confirmationsChanged: (() -> Unit)? = null): DesktopMcp? {
            if (File.separatorChar != '\\') return null
            val env = System.getenv(); val local = env["LOCALAPPDATA"] ?: return null
            val profile = env["USERPROFILE"] ?: env["HOME"] ?: return null
            return DesktopMcp(home = File(local, "ReductionMCP"), accountRoot = File(profile, ".reduction-mcp-accounts"),
                node = findNode(env), draft = DesktopBetaWorkspace(data).mcpQueriesRoot,
                sandbox = sandbox, env = env, approval = approval, approvalResolved = approvalResolved,
                confirmationsChanged = confirmationsChanged)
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
            val process = ChildProcesses.register(ProcessBuilder(command).directory(directory).redirectErrorStream(true).apply { environment().putAll(env) }.start())
            process.outputStream.close(); val output = StringBuilder()
            val reader = Thread({ runCatching { process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { output.append(it.readText()) } } }, "mcp-install-output").apply { isDaemon = true; start() }
            if (!process.waitFor(300, TimeUnit.SECONDS)) {
                process.descendants().toList().reversed().forEach { runCatching { it.destroyForcibly() } }; process.destroyForcibly(); process.waitFor(10, TimeUnit.SECONDS)
            }
            reader.join(5000); val exited = !process.isAlive; if (exited) ChildProcesses.unregister(process); return (if (exited) process.exitValue() else -1) to output.toString()
        }
    }
}
