package com.mindtravel.reduction.runtime.chat.protocol

import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.model.toModelInput

import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.readModelContinuation
import com.mindtravel.reduction.runtime.api.model.writeModelContinuation

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelResponseCollector
import org.json.JSONArray
import org.json.JSONObject

/**
 * One model inference. Declared tools describe the caller's capabilities; the caller
 * executes a returned call and sends its result with the next request.
 */
object HarnessProtocol {
    @JvmOverloads fun respond(input: JSONObject, roles: RoleModels, gateway: ChatGateway, cancellation: CancelSignal,
                onText: (String) -> Unit = {}): JSONObject {
        input.only("version", "role", "messages", "tools", "tool_choice", "extensions")
        require(input.get("version") == 1) { "不支持的 harness 协议版本" }
        val profile = when (input.getString("role")) {
            "assistant" -> roles.assistant
            "orchestrator" -> roles.orchestrator
            "worker" -> roles.worker
            else -> throw IllegalArgumentException("未知模型角色")
        }
        val provider = checkNotNull(ModelPlugins.profile(profile.plugin)).provider.id
        val extensions = if (input.has("extensions")) input.getJSONObject("extensions") else JSONObject()
        extensions.only(provider)
        val rows = input.getJSONArray("messages").objects()
        val messages = rows.map(::message)
        require(messages.isNotEmpty()) { "缺少消息" }
        checkTranscript(messages)
        val tools = if (input.has("tools")) input.getJSONArray("tools").objects().map(ToolSpec::fromDeclaration) else emptyList()
        val names = tools.map { it.name }.toSet()
        require(names.size == tools.size) { "工具名重复" }
        val choice = if (input.has("tool_choice")) input.getString("tool_choice") else "auto"
        require(choice in setOf("auto", "required", "none") && (choice != "required" || tools.isNotEmpty()))
        val api = profile.api()
        require(!profile.missingApi()) { "请先配置所选角色的模型" }
        val defaults = api?.pluginOptions?.fieldsFor(provider) ?: JSONObject()
        if (extensions.has(provider)) {
            val fields = extensions.getJSONObject(provider)
            fields.keys().forEach { defaults.put(it, fields.get(it)) }
        }
        val request = ChatRequest(api?.key.orEmpty(), profile.model(), messages, if (choice == "none") emptyList() else tools,
            modelPlugin = profile.plugin, apiBase = api?.baseUrl.orEmpty(), cancellation = cancellation,
            requireTool = choice == "required", pluginOptions = ModelPluginOptions(provider, defaults),
            endpoint = api?.endpoint ?: com.mindtravel.reduction.runtime.api.settings.ModelEndpoint())
        return gateway.openModelSession(request).use { session ->
            for ((i, msg) in messages.withIndex()) {
                if (!rows[i].has("continuation")) continue
                require(msg.toolCalls.isNotEmpty()) { "只有模型工具调用可以携带续接信息" }
                session.importContinuation(readModelContinuation(rows[i].getJSONObject("continuation")))
            }
            invoke(session, provider, request, onText)
        }
    }

    private fun invoke(session: ModelSession, provider: String, request: ChatRequest, onText: (String) -> Unit): JSONObject {
        val cancellation = request.cancellation
        val response = ModelResponseCollector.collect(session, request.toModelInput(), onText)
        cancellation.ensureActive()
        val calls = response.calls
        if (request.requireTool && calls.isEmpty())
            throw com.mindtravel.reduction.runtime.api.ApiException("模型返回的工具调用与声明不一致")
        val result = JSONObject().put("role", "assistant").put("content", response.content)
        if (calls.isNotEmpty()) {
            result.put("tool_calls", JSONArray(calls.map { it.toJson() }))
            session.exportContinuation()?.let { result.put("continuation", writeModelContinuation(it)) }
        }
        return JSONObject().put("version", 1).put("provider", provider).put("model", request.model)
            .put("message", result).put("finish_reason", response.finishReason ?: if (calls.isEmpty()) "stop" else "tool_calls")
    }

    private fun message(row: JSONObject): ChatMessage {
        val role = Role.entries.firstOrNull { it.wire == row.getString("role") }
            ?: throw IllegalArgumentException("不支持的消息角色")
        return when (role) {
            Role.TOOL -> {
                row.only("role", "content", "tool_call_id")
                ChatMessage(role, row.getString("content"), toolCallId = row.getString("tool_call_id"))
            }
            Role.ASSISTANT -> {
                row.only("role", "content", "tool_calls", "continuation")
                val calls = if (!row.has("tool_calls")) emptyList() else row.getJSONArray("tool_calls").objects().map {
                    it.only("id", "type", "function")
                    require(it.getString("type") == "function")
                    val fn = it.getJSONObject("function")
                    fn.only("name", "arguments")
                    ToolCall(it.getString("id"), fn.getString("name"), fn.getString("arguments"))
                }
                val text = if (row.isNull("content")) null else row.getString("content")
                require(!text.isNullOrBlank() || calls.isNotEmpty())
                ChatMessage(role, text, calls)
            }
            Role.USER, Role.SYSTEM -> {
                row.only("role", "content", "images")
                val images = if (!row.has("images")) emptyList() else {
                    val data = row.getJSONArray("images")
                    require(role == Role.USER && data.length() <= ChatImage.MAX_PER_MESSAGE)
                    ChatImage.listFromJson(data.toString()).also { require(it.size == data.length()) { "图像格式无效" } }
                }
                val text = row.getString("content")
                require(text.isNotBlank() || images.isNotEmpty())
                ChatMessage(role, text, images = images)
            }
        }
    }

    private fun checkTranscript(messages: List<ChatMessage>) {
        val used = mutableSetOf<String>()
        val pending = mutableSetOf<String>()
        for (message in messages) {
            if (message.role == Role.TOOL) {
                require(pending.remove(message.toolCallId)) { "工具结果未关联到待处理调用" }
            } else {
                require(pending.isEmpty()) { "上一轮工具结果不完整" }
                for (call in message.toolCalls) {
                    require(used.add(call.id)) { "工具调用 ID 重复" }
                    pending.add(call.id)
                }
            }
        }
        require(pending.isEmpty()) { "缺少工具结果" }
    }

    private fun JSONObject.only(vararg names: String) =
        require(keys().asSequence().all { it in names }) { "存在未声明的协议字段" }

    private fun JSONArray.objects() = (0 until length()).map(::getJSONObject)
}
