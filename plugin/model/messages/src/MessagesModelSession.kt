package com.mindtravel.reduction.plugin.model.messages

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
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import org.json.JSONArray
import org.json.JSONObject

/**
 * A configured Messages session. It sends no thinking option, so the model keeps its own default;
 * when a reply that calls tools arrives with thinking blocks, the session keeps that reply's
 * content and sends it back unchanged with the tool results, as the protocol requires. Thinking
 * is never surfaced to the host.
 */
class MessagesModelSession(
    binding: ModelBinding,
    private val http: ModelHttp,
    private val apiKey: String,
    private val options: ModelPluginOptions = ModelPluginOptions(),
    private val capabilities: ModelCapabilities
) : BoundModelSession(binding) {
    /** One assistant reply as received, keyed by its first tool call. */
    private data class Turn(val calls: List<ToolCall>, val content: String)
    private var turns = linkedMapOf<String, Turn>()

    override fun negotiate(input: ModelInput): ModelPlan {
        validate(input)
        capabilities.check(input)
        validatedMessagesOptions(binding.provider, options)
        if (input.requirement == ToolRequirement.NONE || input.tools.isEmpty()) return ModelPlan(ToolEnforcement.NONE)
        if (input.requirement == ToolRequirement.AUTO) return ModelPlan(ToolEnforcement.AUTO)
        // A forced tool choice is refused by models that think by default, and the session cannot tell which.
        return ModelPlan(ToolEnforcement.HOST_VALIDATED, "Messages 接口使用普通工具选择，由宿主核验必需调用")
    }

    override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = invocation(input) {
        val plan = negotiate(input)
        val sent = input.messages.filter { it.toolCalls.isNotEmpty() }.associateBy { it.toolCalls.first().id }
        // A session may send only the recent part of its history; a reply that is no longer sent is forgotten.
        if (turns.keys.any { it !in sent }) turns = LinkedHashMap(turns.filterKeys { it in sent })
        for ((id, turn) in turns) if (sent.getValue(id).toolCalls != turn.calls)
            throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "续接信息的工具调用已改变")
        val fields = validatedMessagesOptions(binding.provider, options)
        // Sampling parameters are left to the endpoint: the current protocol version refuses them.
        val body = JSONObject().put("model", binding.model).put("stream", true)
            .put("max_tokens", if (fields.has("max_tokens")) fields.getInt("max_tokens") else DEFAULT_MAX_TOKENS)
        val wire = messagesWire(input.messages) { message ->
            message.toolCalls.firstOrNull()?.let { turns[it.id] }?.let { JSONArray(it.content) }
        }
        wire.system?.let { body.put("system", it) }
        body.put("messages", wire.messages)
        if (plan.enforcement != ToolEnforcement.NONE) body.put("tools", JSONArray(input.tools.map(::toolWire)))
        val parser = MessagesStreamParser()
        val output = ModelOutput()
        http.stream("/messages", apiKey, body, input.cancellation, input.diagnostic) { line ->
            parser.parse(line).forEach { event ->
                output.accept(event)
                if (event != ChatStreamEvent.Done) emit(event)
            }
        }
        input.cancellation.ensureActive()
        val calls = output.complete(input)
        if (calls.isNotEmpty()) {
            if (calls.first().id in sent) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "模型复用了已有工具调用身份")
            if (parser.hasThinking) turns[calls.first().id] = Turn(calls, parser.content().toString())
        }
        emit(ChatStreamEvent.Done)
    }

    override fun exportContinuation(): ModelContinuation? = state {
        if (turns.isEmpty()) null else ModelContinuation(binding, JSONObject().put("version", 1)
            .put("turns", JSONArray(turns.values.map { turn ->
                JSONObject().put("calls", JSONArray(turn.calls.map(ToolCall::toJson))).put("content", JSONArray(turn.content))
            })).toString())
    }

    override fun importContinuation(value: ModelContinuation) = state {
        requireBinding(value)
        val next = try {
            val data = JSONObject(value.payload)
            require(data.getInt("version") == 1)
            val rows = data.getJSONArray("turns")
            linkedMapOf<String, Turn>().apply {
                for (i in 0 until rows.length()) {
                    val row = rows.getJSONObject(i)
                    val calls = row.getJSONArray("calls")
                    val parsed = (0 until calls.length()).map { index ->
                        val function = calls.getJSONObject(index).getJSONObject("function")
                        ToolCall(calls.getJSONObject(index).getString("id"), function.getString("name"), function.getString("arguments"))
                    }
                    require(parsed.isNotEmpty() && put(parsed.first().id, Turn(parsed, row.getJSONArray("content").toString())) == null)
                }
            }
        } catch (error: Exception) { throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "模型续接信息格式无效", error) }
        val combined = LinkedHashMap(turns)
        for ((id, turn) in next) {
            val previous = combined[id]
            if (previous != null && previous != turn)
                throw ModelFailure(ModelFailureKind.CONTINUATION_MISMATCH, "同一调用存在不一致的模型续接信息")
            combined[id] = turn
        }
        turns = combined
    }

    override fun release() { turns.clear() }

    companion object {
        /** The protocol requires a limit; this one fits the output ceiling of every current model. */
        const val DEFAULT_MAX_TOKENS = 16384
    }
}

/** Options are checked before any transport is opened; the output limit is the only one this protocol takes here. */
fun validatedMessagesOptions(provider: String, options: ModelPluginOptions): JSONObject {
    val fields = options.fieldsFor(provider)
    for (key in fields.keys()) {
        val value = fields.get(key)
        val valid = key == "max_tokens" && value is Number && value.toDouble() >= 1.0 &&
            value.toDouble() <= Int.MAX_VALUE.toDouble() && value.toDouble() == value.toInt().toDouble()
        if (!valid) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "$provider 不支持该插件参数或参数值：$key")
    }
    return fields
}
