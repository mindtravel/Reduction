package com.mindtravel.reduction.plugin.model.support.codex

import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.model.CodexSubscription
import com.mindtravel.reduction.runtime.model.DiscoveredModels
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter

/** Newline-delimited JSON-RPC for one Codex App Server process. */
class CodexWire internal constructor(
    private val readLine: () -> String?,
    private val writeLine: (JSONObject) -> Unit,
) {
    constructor(input: BufferedReader, output: BufferedWriter) : this(
        { input.readLine() },
        { value -> output.write(value.toString()); output.newLine(); output.flush() }
    )

    sealed interface Action {
        data class ToolCall(val requestId: Any, val callId: String, val tool: String, val arguments: String) : Action
        data class Answer(val text: String) : Action
    }

    private var nextId = 1
    private var initialized = false

    companion object {
        val disabled = setOf(
            "shell_tool", "unified_exec", "unified_exec_tty", "view_image", "sleep_tool",
            "web_search_request", "web_search_cached", "web_search_indexed_default", "standalone_web_search",
            "hooks", "memories", "memory_tool", "chronicle", "remote_control",
            "browser_use", "computer_use", "image_generation", "apps", "plugins",
            "remote_plugin", "plugin_hooks", "multi_agent", "multi_agent_v2", "multi_agent_mode",
            "js_repl", "js_repl_tools_only", "code_mode", "code_mode_only", "config_tools",
            "request_permissions_tool", "exec_permission_approvals", "write_stdin_approval",
            "goals", "token_budget", "current_time_reminder", "tool_suggest", "recommended_plugins",
            "default_mode_request_user_input", "send_async_message", "send_message_to_user_async",
            "defer_async_user_messaging", "defer_environment_context", "per_environment_context",
            "stable_environment_tools", "deferred_executor", "multi_agent_v2_dynamic_tools",
            "agent_message_board", "agent_message_board_mcp", "skill_mcp_dependency_install"
        )
        val flags = disabled.map { "features.$it=false" } + listOf(
            "model_provider=\"openai\"", "web_search=\"disabled\"", "notify=[]",
            "include_permissions_instructions=false",
            "include_apps_instructions=false",
            "include_collaboration_mode_instructions=false",
            "skills.include_instructions=false",
            "include_environment_context=false",
            "include_environment_context_time=false",
            "project_doc_max_bytes=0",
            "memories.generate_memories=false",
            "memories.use_memories=false",
            "tools.experimental_request_user_input.enabled=false",
            "tools.update_plan.enabled=false",
        )
    }

    private fun readMessage(): JSONObject {
        val line = readLine() ?: throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 会话连接已断开")
        return try {
            JSONObject(line)
        } catch (failure: Exception) {
            throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 返回了无法识别的消息", failure)
        }
    }

    private fun write(message: JSONObject) = writeLine(message)

    private fun request(method: String, params: JSONObject): Int {
        val id = nextId++
        write(JSONObject().put("method", method).put("id", id).put("params", params))
        return id
    }

    private fun result(id: Int): JSONObject {
        while (true) {
            val message = readMessage()
            val messageId = message.opt("id")
            val messageMethod = message.optString("method")
            if (messageId != null && messageId !== JSONObject.NULL && messageMethod.isNotBlank()) {
                // A server request before the response means native activity we did not enable.
                write(JSONObject().put("id", messageId).put("error", JSONObject().put("code", -32601)
                    .put("message", "Unsupported request")))
                throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 请求了未启用的本机操作")
            }
            if (messageId == null || messageId === JSONObject.NULL) {
                if (messageMethod.isNotBlank()) {
                    if (messageMethod == "account/updated") requireChatgptAccount(message.optJSONObject("params"))
                    continue
                }
                throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 返回了无效响应")
            }
            if (messageId.toString() != id.toString()) continue
            if (message.has("error")) throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 请求失败")
            return message.optJSONObject("result")
                ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 响应缺少结果")
        }
    }

    private fun requireChatgptAccount(params: JSONObject?) {
        val mode = params?.optString("authMode").orEmpty()
        if (mode.isNotBlank() && mode != "chatgpt") {
            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "ChatGPT 登录已失效，请重新登录")
        }
    }

    fun initialize(): CodexSubscription.Identity {
        check(!initialized) { "Already initialized" }
        val initializeId = request("initialize", JSONObject()
            .put("clientInfo", JSONObject().put("name", "reduction").put("version", "1"))
            .put("capabilities", JSONObject().put("experimentalApi", true)))
        val initialize = result(initializeId)
        write(JSONObject().put("method", "initialized"))
        val accountId = request("account/read", JSONObject().put("refreshToken", false))
        val account = result(accountId)
        initialized = true
        return CodexSubscription.fromAccount(initialize.optString("userAgent"), account.opt("account"))
    }

    fun verifyAccount() {
        val account = call("account/read", JSONObject().put("refreshToken", false))
        if (account.optJSONObject("account")?.optString("type") != "chatgpt")
            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "ChatGPT 登录已失效，请重新登录")
    }

    fun isolatedConfig(): JSONObject {
        val config = call("config/read", JSONObject().put("includeLayers", false)).getJSONObject("config")
        fun require(condition: Boolean, message: String) {
            if (!condition) throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, message)
        }
        require(config.getString("model_provider") == "openai" && config.isNull("openai_base_url"), "Codex 提供方不是官方订阅")
        require(config.getString("chatgpt_base_url").trimEnd('/') == "https://chatgpt.com/backend-api", "Codex 订阅地址不符")
        require(config.getString("web_search") == "disabled" && config.getJSONArray("notify").length() == 0, "Codex 联网或通知未关闭")
        val features = (config.opt("features") as? JSONObject)
            ?: throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 未返回功能开关")
        val stillEnabled = disabled.filter { features.opt(it) != false }
        require(stillEnabled.isEmpty(), "Codex 功能未停用：" + stillEnabled.joinToString(","))
        if (config.has("include_permissions_instructions")) require(config.opt("include_permissions_instructions") == false, "Codex 权限说明未关闭")
        if (config.has("include_apps_instructions")) require(config.opt("include_apps_instructions") == false, "Codex 应用说明未关闭")
        if (config.has("include_collaboration_mode_instructions")) require(config.opt("include_collaboration_mode_instructions") == false, "Codex 协作说明未关闭")
        if (config.has("include_environment_context")) require(config.opt("include_environment_context") == false, "Codex 环境说明未关闭")
        if (config.has("include_environment_context_time")) require(config.opt("include_environment_context_time") == false, "Codex 时间说明未关闭")
        if (config.has("project_doc_max_bytes")) require(config.optInt("project_doc_max_bytes") == 0, "Codex 项目说明未关闭")
        if (config.has("skills")) require(config.optJSONObject("skills")?.opt("include_instructions") != true, "Codex 技能说明未关闭")
        if (config.has("memories")) {
            val memories = config.optJSONObject("memories")
            require(memories?.opt("generate_memories") != true && memories?.opt("use_memories") != true, "Codex 记忆未关闭")
        }
        if (config.has("tools")) {
            val tools = config.optJSONObject("tools")
            require(tools?.optJSONObject("experimental_request_user_input")?.opt("enabled") != true, "Codex 提问工具未关闭")
            require(tools?.optJSONObject("update_plan")?.opt("enabled") != true, "Codex 计划工具未关闭")
        }
        return config
    }

    /** Thread overrides keep enabled user MCP servers and plugins out of this session. */
    fun threadConfigOverrides(config: JSONObject): JSONObject {
        val overrides = JSONObject()
        for (group in listOf("mcp_servers", "plugins")) {
            val entries = config.optJSONObject(group) ?: continue
            val disabledEntries = JSONObject()
            for (name in entries.keys()) {
                val entry = entries.optJSONObject(name) ?: continue
                if (entry.opt("enabled") != false) {
                    require(name.matches(Regex("[a-zA-Z0-9_@-]{1,120}")))
                    disabledEntries.put(name, JSONObject().put("enabled", false))
                }
            }
            if (disabledEntries.length() > 0) overrides.put(group, disabledEntries)
        }
        return overrides
    }

    /** Called only for explicit discovery or for a request needing native non-text input. */
    fun models(includeHidden: Boolean = false): Map<String, ModelCapabilities> {
        val rows = linkedMapOf<String, ModelCapabilities>()
        var cursor: String? = null
        val seen = mutableSetOf<String>()
        do {
            val result = call("model/list", JSONObject().putOpt("cursor", cursor).put("includeHidden", includeHidden))
            val entries = result.getJSONArray("data")
            for (i in 0 until entries.length()) {
                val item = entries.getJSONObject(i)
                val name = item.getString("model")
                if (!name.matches(Regex("[a-zA-Z0-9][a-zA-Z0-9._-]{0,99}"))) continue
                val kinds = item.optJSONArray("inputModalities")
                rows[name] = if (kinds == null) ModelCapabilities.unknown else
                    ModelCapabilities.received((0 until kinds.length()).map { kinds.getString(it) }, "discovered")
            }
            cursor = result.optString("nextCursor").takeIf(String::isNotBlank)
            check(cursor == null || seen.add(cursor))
        } while (cursor != null)
        return rows
    }

    fun discover(verifyVersion: (String) -> Unit): DiscoveredModels {
        val identity = initialize()
        verifyVersion(identity.version)
        val login = when (identity.status) {
            CodexSubscription.Status.Ready -> "ready"
            CodexSubscription.Status.WrongAuth -> "wrong_auth"
            CodexSubscription.Status.SignedOut -> "signed_out"
            CodexSubscription.Status.Unavailable -> "unknown"
        }
        val rows = if (identity.status == CodexSubscription.Status.Ready) models() else emptyMap()
        return DiscoveredModels(login, rows, identity.account, identity.version)
    }

    private fun restrictions(): JSONObject = JSONObject().put("environments", JSONArray()).put("approvalPolicy", "never")

    private fun call(method: String, params: JSONObject): JSONObject = result(request(method, params))

    fun prepareThread(model: String, baseInstructions: String, dynamicTools: JSONArray,
                      configOverrides: JSONObject): String {
        val params = restrictions()
            .put("modelProvider", "openai").put("allowProviderModelFallback", false)
            .put("sandbox", "read-only").put("ephemeral", true)
            .put("baseInstructions", baseInstructions)
            .put("developerInstructions", "")
            .put("config", configOverrides)
        model.takeUnless { it == "default" }?.let { params.put("model", it) }
        if (dynamicTools.length() > 0) params.put("dynamicTools", dynamicTools)
        val response = call("thread/start", params)
        fun require(condition: Boolean, message: String) {
            if (!condition) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, message)
        }
        require(response.getString("modelProvider") == "openai", "Codex 提供方不是官方订阅")
        val thread = response.getJSONObject("thread")
        val actualModel = thread.optString("model").ifBlank { response.optString("model") }
        require(model == "default" || actualModel == model, "Codex 未使用指定模型")
        val sandbox = response.getJSONObject("sandbox")
        require(sandbox.getString("type") == "readOnly" && (!sandbox.has("networkAccess") || sandbox.get("networkAccess") == false), "Codex 未使用只读沙箱")
        val instructionSources = response.optJSONArray("instructionSources")
        require(instructionSources == null || instructionSources.length() == 0, "Codex 加载了项目说明")
        require(thread.opt("ephemeral") != false, "Codex 线程不是临时线程")
        val account = call("account/read", JSONObject().put("refreshToken", false))
        require(account.optJSONObject("account")?.optString("type") == "chatgpt", "请使用 ChatGPT 登录")
        return thread.getString("id").also { require(it.isNotBlank(), "Codex 线程缺少编号") }
    }

    fun injectItems(threadId: String, items: JSONArray) {
        if (items.length() == 0) return
        call("thread/inject_items", JSONObject().put("threadId", threadId).put("items", items))
    }

    fun startTurn(threadId: String, input: JSONArray): String {
        val response = call("turn/start", restrictions().put("threadId", threadId).put("input", input))
        val id = response.getJSONObject("turn").getString("id")
        check(id.isNotBlank())
        return id
    }

    fun respondTool(requestId: Any, success: Boolean, contentItems: JSONArray) {
        write(JSONObject().put("id", requestId).put("result",
            JSONObject().put("contentItems", contentItems).put("success", success)))
    }

    /** Continue observing the active turn until the model asks for a declared tool or finishes. */
    fun awaitTurnAction(threadId: String, turnId: String, declaredTools: Set<String>): Action {
        var reply: String? = null
        while (true) {
            val message = readMessage()
            val method = message.optString("method")
            val id = message.opt("id")
            if (method.isNotBlank() && id != null && id !== JSONObject.NULL) {
                if (method == "item/tool/call") {
                    val params = message.optJSONObject("params") ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 工具请求缺少参数")
                    check(params.getString("threadId") == threadId && params.getString("turnId") == turnId)
                    val namespace = params.opt("namespace")
                    if (namespace != null && namespace !== JSONObject.NULL && namespace.toString().isNotBlank()) {
                        write(JSONObject().put("id", id).put("error", JSONObject().put("code", -32601)
                            .put("message", "Unsupported namespace")))
                        throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 调用了未声明的工具")
                    }
                    val callId = params.getString("callId")
                    val tool = params.getString("tool")
                    if (tool !in declaredTools) {
                        write(JSONObject().put("id", id).put("error", JSONObject().put("code", -32601)
                            .put("message", "Undeclared tool")))
                        throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 调用了未声明的工具")
                    }
                    val arguments = params.opt("arguments")?.takeUnless { it === JSONObject.NULL } ?: JSONObject()
                    return Action.ToolCall(id, callId, tool, arguments.toString())
                }
                write(JSONObject().put("id", id).put("error", JSONObject().put("code", -32601)
                    .put("message", "Unsupported request")))
                throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 请求了未启用的本机操作")
            }
            if (method.isBlank()) continue
            when (method) {
                "account/updated" -> requireChatgptAccount(message.optJSONObject("params"))
                "model/rerouted" -> throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 改用了其他模型")
                "error" -> {
                    val params = message.optJSONObject("params")
                    if (params?.optBoolean("willRetry") != true) {
                        throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 请求失败")
                    }
                }
                "item/started", "item/completed" -> {
                    val params = message.optJSONObject("params") ?: continue
                    if (params.optString("threadId") != threadId) continue
                    if (params.optString("turnId") != turnId) continue
                    val item = params.optJSONObject("item") ?: continue
                    when (item.optString("type")) {
                        "agentMessage" -> if (method == "item/completed" &&
                            item.optString("phase") != "commentary") {
                            if (reply != null) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 返回了多条最终回复")
                            reply = item.getString("text")
                        }
                        "reasoning", "userMessage", "dynamicToolCall", "functionCallOutput",
                        "plan", "contextCompaction" -> Unit
                        "commandExecution", "fileChange", "mcpToolCall", "webSearch", "functionCall",
                        "customToolCall", "collabAgentToolCall", "imageGeneration", "localShellCall" ->
                            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 请求了未启用的内置工具")
                        else -> throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 返回了未识别的本机操作")
                    }
                }
                "turn/completed" -> {
                    val params = message.optJSONObject("params") ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "Codex 完成消息缺少参数")
                    if (params.optString("threadId") != threadId) continue
                    val turn = params.getJSONObject("turn")
                    if (turn.optString("id") != turnId) continue
                    if (turn.getString("status") != "completed" || turn.opt("error")?.takeUnless { it === JSONObject.NULL } != null) {
                        throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, "Codex 请求失败")
                    }
                    val text = reply ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型未返回内容")
                    return Action.Answer(text)
                }
            }
        }
    }
}
