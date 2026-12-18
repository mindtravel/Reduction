package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.plugin.model.support.BoundModelSession
import com.mindtravel.reduction.plugin.model.support.ModelOutput
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec

import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.http.ModelHttp
import org.json.JSONArray
import org.json.JSONObject

/** A configured completion session. It owns reasoning continuation, never tools or host settings. */
class CompletionsModelSession(
    binding: ModelBinding,
    private val http: ModelHttp,
    private val apiKey: String,
    private val options: ModelPluginOptions = ModelPluginOptions(),
    private val parser: ChatStreamParser = ChatStreamParser(),
    private val capabilities: com.mindtravel.reduction.runtime.model.ModelCapabilities
) : BoundModelSession(binding) {
    internal var wireMessages: WireMessageCache = WireMessageCache()
    private data class Reasoning(val call: ToolCall, val text: String)
    private var reasoning = linkedMapOf<String, Reasoning>()
    private var imported = emptySet<String>()

    private val provider = ModelPlugins.provider(binding.provider)

    override fun negotiate(input: ModelInput): ModelPlan {
        validate(input)
        capabilities.check(input)
        val fields = validatedCompletionOptions(binding.provider, options)
        if (input.requirement == ToolRequirement.NONE || input.tools.isEmpty()) return ModelPlan(ToolEnforcement.NONE)
        if (input.requirement == ToolRequirement.AUTO) return ModelPlan(ToolEnforcement.AUTO)
        val thinking = thinkingMode(fields)
        return if (thinking) ModelPlan(ToolEnforcement.HOST_VALIDATED, "当前思考模式使用普通工具选择，由宿主核验必需调用")
        else ModelPlan(ToolEnforcement.NATIVE_REQUIRED)
    }

    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = invocation(input) {
        val plan = negotiate(input)
        val transcriptCalls = input.messages.flatMap { it.toolCalls }.associateBy { it.id }
        // A session may send only the recent part of its history. A call that is not among the
        // messages sent has nowhere to carry its reasoning, so it is forgotten instead of refused.
        if (reasoning.keys.any { it !in transcriptCalls }) {
            reasoning = LinkedHashMap(reasoning.filterKeys { it in transcriptCalls })
            imported = imported.filterTo(linkedSetOf()) { it in transcriptCalls }
        }
        for ((id, known) in reasoning) {
            val actual = transcriptCalls[id] ?: continue
            if (actual != known.call) throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "续接信息的工具调用已改变")
        }
        val body = validatedCompletionOptions(binding.provider, options)
        body.put("model", binding.model).put("stream", true).put("temperature", input.temperature)
        val encodedMessages = ArrayList<String>(input.messages.size)
        val messageArray = JSONArray()
        for (message in input.messages) {
            val json = message.toJson()
            var encoded: String? = null
            if (message.role == Role.ASSISTANT && replaysReasoning(body)) {
                val values = message.toolCalls.mapNotNull { reasoning[it.id]?.text }.distinct()
                if (values.size > 1) throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "同一回复包含不一致的续接状态")
                val value = values.firstOrNull()
                if (value != null) {
                    json.put("reasoning_content", value)
                    encoded = json.toString()
                }
            }
            messageArray.put(json)
            encodedMessages += encoded ?: wireMessages.text(message) { json.toString() }
        }
        body.put("messages", messageArray)
        if (plan.enforcement != ToolEnforcement.NONE) {
            body.put("tools", JSONArray(input.tools.map(ToolSpec::toJson)))
            body.put("tool_choice", if (plan.enforcement == ToolEnforcement.NATIVE_REQUIRED) "required" else "auto")
        }
        val payload = encodeBody(body, encodedMessages)
        val candidateReasoning = StringBuilder()
        val output = ModelOutput()
        try {
            http.stream("/chat/completions", apiKey, body, payload, input.cancellation, input.diagnostic) { line ->
                parser.parse(line) { candidateReasoning.append(it) }.forEach { event ->
                    output.accept(event)
                    if (event != ChatStreamEvent.Done) emit(event)
                }
            }
        } catch (failure: com.mindtravel.reduction.runtime.api.HttpStatusException) {
            throw quotaFailure(failure, binding.provider, http.host)
        }
        input.cancellation.ensureActive()
        val calls = output.complete(input)
        val next = LinkedHashMap(reasoning)
        for (call in calls) {
            if (call.id in transcriptCalls || call.id in reasoning) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型复用了已有工具调用身份")
            next[call.id] = Reasoning(call, candidateReasoning.toString())
        }
        reasoning = next
        imported = emptySet()
        emit(ChatStreamEvent.Done)
    }

    override fun exportContinuation(): ModelContinuation? = state {
        if (reasoning.isEmpty()) null else ModelContinuation(binding, JSONObject().put("version", 1)
            .put("calls", JSONArray(reasoning.values.map { value -> JSONObject().put("call", value.call.toJson()).put("state", value.text) })).toString())
    }

    override fun importContinuation(value: ModelContinuation) = state {
        requireBinding(value)
        val next = try {
            val data = JSONObject(value.payload)
            require(data.getInt("version") == 1)
            val calls = data.getJSONArray("calls")
            linkedMapOf<String, Reasoning>().apply {
                for (i in 0 until calls.length()) {
                    val row = calls.getJSONObject(i)
                    val call = row.getJSONObject("call")
                    require(call.getString("type") == "function")
                    val fn = call.getJSONObject("function")
                    val parsed = ToolCall(call.getString("id"), fn.getString("name"), fn.getString("arguments"))
                    require(put(parsed.id, Reasoning(parsed, row.getString("state"))) == null)
                }
            }
        } catch (error: Exception) { throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "模型续接信息格式无效", error) }
        val combined = LinkedHashMap(reasoning)
        for ((id, state) in next) {
            val previous = combined[id]
            if (previous != null && previous != state)
                throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "同一调用存在不一致的模型续接信息")
            combined[id] = state
        }
        reasoning = combined
        imported = imported + next.keys
    }

    override fun release() { reasoning.clear(); imported = emptySet() }

    /** Thinking mode cannot force a tool choice, so the host verifies the required call. */
    private fun thinkingMode(fields: JSONObject): Boolean = provider?.thinking == true &&
        fields.optJSONObject("thinking")?.optString("type") != "disabled"

    private fun replaysReasoning(fields: JSONObject): Boolean = provider?.reasoningContent == true &&
        fields.optJSONObject("thinking")?.optString("type") != "disabled"
}

/** Writes the same compact JSON as [JSONObject.toString], reusing the encoded message fragments in order. */
private fun encodeBody(body: JSONObject, encodedMessages: List<String>): ByteArray {
    val text = StringBuilder()
    text.append('{')
    var first = true
    val keys = body.keys()
    while (keys.hasNext()) {
        val key = keys.next()
        if (!first) text.append(',')
        first = false
        text.append(JSONObject.quote(key)).append(':')
        if (key == "messages") {
            text.append('[')
            for ((index, message) in encodedMessages.withIndex()) {
                if (index > 0) text.append(',')
                text.append(message)
            }
            text.append(']')
        } else {
            text.append(jsonValue(body.get(key)))
        }
    }
    text.append('}')
    return text.toString().toByteArray(Charsets.UTF_8)
}

/**
 * One JSON value as [JSONObject.toString] writes it. Android's built-in org.json has no
 * `JSONObject.valueToString`, so only methods both runtimes share are used here.
 */
private fun jsonValue(value: Any?): String = when (value) {
    null, JSONObject.NULL -> "null"
    is JSONObject, is JSONArray -> value.toString()
    is String -> JSONObject.quote(value)
    is Number -> JSONObject.numberToString(value)
    is Boolean -> value.toString()
    else -> JSONObject.quote(value.toString())
}

/** Options are checked per provider before any transport is opened. */
fun validatedCompletionOptions(provider: String, options: ModelPluginOptions): JSONObject {
    val fields = options.fieldsFor(provider)
    val declared = ModelPlugins.provider(provider)
    fun single(value: Any, key: String): Any? = (value as? JSONObject)?.takeIf { it.length() == 1 && it.has(key) }?.get(key)
    fun sequence(value: Any?) = value is String && value.isNotEmpty() && value.toByteArray(Charsets.UTF_8).size <= 512
    for (key in fields.keys()) {
        val value = fields.get(key)
        val valid = when (key) {
            "max_tokens" -> value is Number && value.toDouble() in 1.0..Int.MAX_VALUE.toDouble() && value.toDouble() == value.toInt().toDouble()
            "top_p" -> value is Number && value.toDouble() > 0.0 && value.toDouble() <= 1.0
            "stop" -> sequence(value) || value is JSONArray && value.length() in 1..16 && (0 until value.length()).all { sequence(value.get(it)) }
            "stream_options" -> single(value, "include_usage") is Boolean
            "response_format" -> single(value, "type") in setOf("json_object", "text")
            "thinking" -> declared?.thinking == true && single(value, "type") in setOf("enabled", "disabled")
            "reasoning_effort" -> value in declared?.reasoningEfforts.orEmpty()
            else -> false
        }
        if (!valid) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "$provider 不支持该插件参数或参数值：$key")
    }
    return fields
}
