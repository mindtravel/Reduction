package com.mindtravel.reduction.plugin.model.adapters.chat

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelTransport
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Responses wire logic shared by bound providers, with no role or application configuration. */
open class CodexModelSession(
    binding: ModelBinding,
    protected val send: ModelTransport,
    private val options: ModelPluginOptions = ModelPluginOptions(),
    private val label: String = "Codex"
) : BoundModelSession(binding) {
    protected fun validatedOptions(): JSONObject {
        val fields = options.fieldsFor(binding.provider)
        if (fields.keys().asSequence().any { it != "reasoning" }) throw ModelFailure(ModelFailureKind.UNSUPPORTED, "所选插件不支持该选项")
        if (fields.has("reasoning")) {
            val reasoning = fields.optJSONObject("reasoning")
            if (reasoning == null || reasoning.length() != 1 || reasoning.opt("effort") !in setOf("low", "medium", "high", "xhigh"))
                throw ModelFailure(ModelFailureKind.UNSUPPORTED, "reasoning.effort 无效")
        }
        return fields
    }
    protected open fun prepare(body: JSONObject, input: ModelInput) {
        val fields = validatedOptions()
        fields.keys().forEach { body.put(it, fields.get(it)) }
    }
    protected open fun received(input: ModelInput, response: JSONObject, output: JSONArray) = Unit
    protected open fun rejectedCandidate() = Unit
    protected open fun sendRequest(body: ByteArray, signal: CancelSignal, diagnostic: DiagnosticSpan?, delta: (String) -> Unit): ModelTransportResponse = send(body, signal, diagnostic)
    protected open fun busy(code: String?, message: String?) = code == "rate_limit_exceeded"
    protected open fun transient(code: String, message: String) = code in setOf("server_error", "overloaded")

    override fun negotiate(input: ModelInput): ModelPlan {
        validate(input)
        validatedOptions()
        return ModelPlan(when {
            input.requirement == ToolRequirement.NONE || input.tools.isEmpty() -> ToolEnforcement.NONE
            input.requirement == ToolRequirement.REQUIRED -> ToolEnforcement.NATIVE_REQUIRED
            else -> ToolEnforcement.AUTO
        })
    }

    final override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) = invocation(input) {
        val plan = negotiate(input)
        val rows = JSONArray()
        for (message in input.messages) {
            if (message.role == Role.TOOL) {
                rows.put(JSONObject().put("type", "function_call_output").put("call_id", message.toolCallId).put("output", message.content))
                continue
            }
            if (!message.content.isNullOrEmpty() || message.images.isNotEmpty()) {
                val parts = JSONArray()
                message.content?.let { parts.put(JSONObject().put("type", if (message.role == Role.ASSISTANT) "output_text" else "input_text").put("text", it)) }
                for (image in message.images) parts.put(JSONObject().put("type", "input_image").put("image_url", "data:" + image.mediaType + ";base64," + image.base64))
                rows.put(JSONObject().put("type", "message").put("role", message.role.wire).put("content", parts))
            }
            for (call in message.toolCalls) rows.put(JSONObject().put("type", "function_call").put("call_id", call.id).put("name", call.name).put("arguments", call.arguments))
        }
        val body = JSONObject().put("model", binding.model).put("stream", true).put("input", rows)
        if (plan.enforcement != ToolEnforcement.NONE) body.put("tools", JSONArray(input.tools.map(ToolSpec::toResponsesJson)))
        prepare(body, input)
        if (plan.enforcement == ToolEnforcement.NATIVE_REQUIRED) body.put("tool_choice", "required")
        input.cancellation.ensureActive()
        val streamed = StringBuilder()
        val wire = body.toString().toByteArray(Charsets.UTF_8)
        input.diagnostic?.let { diagnostic ->
            diagnostic.event("model.wire.request", JSONObject().put("boundary", "responses.transport.send").put("provider", binding.provider)
                .put("serializedBytes", wire.size).put("representation", "json_with_binary_evidence_and_hidden_reasoning_excluded")
                .put("body", com.mindtravel.reduction.runtime.http.DiagnosticModelData.visible(diagnostic, body)))
        }
        val decoder = ResponsesStreamDecoder(input.cancellation, input.diagnostic) { text ->
            streamed.append(text)
            if (text.isNotEmpty()) emit(ChatStreamEvent.Content(text))
        }
        var readComplete = false
        val response = try {
            sendRequest(wire, input.cancellation, input.diagnostic, decoder::accept).also {
                decoder.finish(); readComplete = true
            }
        } catch (error: Throwable) {
            input.diagnostic?.failure("model.wire.failure", error, JSONObject().put("boundary", "responses.transport")
                .put("partialText", streamed.toString()).put("rawResponseObserved", false))
            throw error
        } finally { decoder.close(readComplete) }
        input.cancellation.ensureActive()
        val raw = response.body
        val status = response.statusCode
        input.diagnostic?.let { diagnostic ->
            diagnostic.event("model.wire.response", JSONObject().put("boundary", "responses.transport.return")
                .putOpt("httpStatus", status).put("serializedBytes", raw.toByteArray(Charsets.UTF_8).size)
                .put("representation", "sse_public_fields").put("packets", com.mindtravel.reduction.runtime.http.DiagnosticModelData.response(diagnostic, raw)))
        }
        val payload = raw.trim()
        if (status !in 200..299) {
            val detail = runCatching { JSONObject(payload).optJSONObject("error") }.getOrNull()
            if (status == 429 || busy(detail?.optString("code"), detail?.optString("message"))) throw NetworkException(label + " 服务暂时繁忙，请稍后重试")
            if (status in setOf(0, 408, 500, 502, 503, 504)) throw NetworkException(label + " 连接失败（HTTP " + status + "）")
            throw com.mindtravel.reduction.runtime.api.HttpStatusException(status, label + " HTTP " + status + "：" + (detail?.optString("message")?.take(240) ?: "请求被拒绝"))
        }
        val terminal = responsesEvents(payload).lastOrNull {
            it.optString("type") in setOf("response.completed", "response.failed", "response.incomplete", "error")
        } ?: throw ModelFailure(ModelFailureKind.INCOMPLETE, label + " 响应流未完整结束")
        val completed = terminal.optJSONObject("response")
        if (terminal.optString("type") != "response.completed") {
            val failure = completed?.optJSONObject("error") ?: terminal.optJSONObject("error") ?: terminal
            val reason = completed?.optJSONObject("incomplete_details")?.optString("reason")
            val code = failure.optString("code")
            val message = failure.optString("message").take(240).ifBlank { reason ?: terminal.optString("type") }
            if (terminal.optString("type") == "response.incomplete")
                throw ModelFailure(ModelFailureKind.INCOMPLETE, label + "：" + message)
            if (code == "invalid_request_error" || failure.optString("type") == "invalid_request_error")
                throw ModelFailure(ModelFailureKind.INVALID_INPUT, label + "：" + message)
            if (busy(code, message)) throw NetworkException(label + " 服务暂时繁忙，请稍后重试")
            if (transient(code, message)) throw NetworkException(label + "：" + message)
            throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE, label + "：" + message)
        }
        val delivered = try { completeCandidate(input, completed, streamed) } catch (failure: Exception) {
            val error = if (failure is JSONException) ModelFailure(ModelFailureKind.INVALID_OUTPUT, label + " 响应结构无效", failure) else failure
            // A rejected completed candidate can still own a remote tool RPC. Retire it before
            // the caller's explicit correction; transport retries above retain their original state.
            try { rejectedCandidate() } catch (cleanup: Throwable) { error.addSuppressed(cleanup) }
            throw error
        }
        delivered.forEach(emit)
    }

    private fun completeCandidate(input: ModelInput, response: JSONObject?, streamed: StringBuilder): List<ChatStreamEvent> {
        val accepted = response ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, label + " 缺少完整响应")
        val output = accepted.optJSONArray("output") ?: throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, label + " 缺少输出")
        val validated = ModelOutput()
        val delivered = mutableListOf<ChatStreamEvent>()
        fun event(value: ChatStreamEvent) { validated.accept(value); delivered += value }
        if (streamed.isNotEmpty()) validated.accept(ChatStreamEvent.Content(streamed.toString()))
        var calls = 0
        var consumed = 0
        var confirmedCompletion = accepted.optString("status") == "completed" &&
            accepted.isNull("error") && accepted.isNull("incomplete_details")
        for (i in 0 until output.length()) {
            val item = output.getJSONObject(i)
            when (item.optString("type")) {
                "function_call" -> event(ChatStreamEvent.ToolCallDelta(calls++, item.getString("call_id"), item.getString("name"), item.getString("arguments")))
                "message" -> {
                    val parts = item.getJSONArray("content")
                    for (j in 0 until parts.length()) {
                        val part = parts.getJSONObject(j)
                        if (part.optString("type") == "output_text") {
                            val text = part.getString("text")
                            val prefix = minOf(text.length, streamed.length - consumed)
                            if (prefix < 0 || !text.regionMatches(0, streamed, consumed, prefix)) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, label + " 流式文本和结束回执不一致")
                            consumed += prefix
                            if (prefix < text.length) event(ChatStreamEvent.Content(text.substring(prefix)))
                        } else confirmedCompletion = false
                    }
                }
                "reasoning" -> Unit
                else -> confirmedCompletion = false
            }
        }
        if (consumed != streamed.length) throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, label + " 流式文本超出结束回执")
        event(ChatStreamEvent.Finished(if (calls > 0) "tool_calls" else "stop"))
        event(ChatStreamEvent.Done)
        validated.complete(input, confirmedCompletion)
        received(input, accepted, output)
        return delivered
    }
}
