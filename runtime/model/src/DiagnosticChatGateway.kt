package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.http.DiagnosticModelData

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.ToolSpec

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CancellationException

private fun JSONArray.referencesCopy(): JSONArray = JSONArray().also { copy ->
    for (index in 0 until length()) copy.put(get(index))
}

/** Observes one actual model invocation, including partial output when its transport fails. */
class DiagnosticChatGateway(private val delegate: ChatGateway) : ModelSessionGateway {
    private class MessageKey(val message: com.mindtravel.reduction.runtime.api.model.ChatMessage) {
        override fun hashCode() = System.identityHashCode(message)
        override fun equals(other: Any?) = other is MessageKey && other.message === message
    }
    private val messageJson = java.util.concurrent.ConcurrentHashMap<MessageKey, org.json.JSONObject>()
    private fun diagnosticMessage(message: com.mindtravel.reduction.runtime.api.model.ChatMessage): org.json.JSONObject {
        val key = MessageKey(message)
        messageJson[key]?.let { return it }
        val value = message.toJson()
        if (messageJson.size < 8192) messageJson[key] = value
        return value
    }
    override fun openModelSession(request: ChatRequest): ModelSession {
        val session = delegate.openModelSession(request)
        return object : ModelSession by session {
            override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                observe(request.fromModelInput(input), emit) { observed, callback ->
                    session.stream(observed.toModelInput(), callback)
                }
            }
        }
    }

    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) =
        observe(request, onEvent, delegate::stream)

    private fun observe(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit,
                        invoke: (ChatRequest, (ChatStreamEvent) -> Unit) -> Unit) {
        val parent = request.diagnostic ?: DiagnosticLog.current?.span(request.turnId.ifBlank { UUID.randomUUID().toString() },
            "model.unlinked", JSONObject().put("originKnown", false).put("turnId", request.turnId))
        if (parent == null) { invoke(request, onEvent); return }
        val requestId = request.diagnosticRequestId?.takeIf(String::isNotBlank) ?: UUID.randomUUID().toString()
        val attempt = parent.businessRefs.optInt("attempt", 1)
        val identity = JSONObject().put("model", request.model).put("provider", request.modelPlugin)
            .put("turnId", request.turnId).put("requestId", requestId).put("attempt", attempt)
        val plan = parent.child("execution.model", identity)
        plan.registerSecrets(request.apiKey)
        plan.event("execution.model.planned", JSONObject().put("requestId", requestId)
            .put("model", request.model).put("provider", request.modelPlugin).put("attempt", attempt)
            .put("boundary", "gateway.prepare"))
        val start = System.nanoTime()
        var first: Long? = null
        var finished: String? = null
        var done = false
        var failed = false
        val events = JSONArray()
        val content = StringBuilder()
        val context = try {
            request.cancellation.ensureActive()
            val adapter = adapterIdentity(((delegate as? RoutingChatGateway)?.gatewayFor(request.modelPlugin, request.endpoint) ?: delegate).javaClass)
            val preparedContext = parent.child("model", JSONObject(identity.toString())
                .put("providerVersion", "unknown").put("versionStatus", "not_observed")
                .put("adapterVersion", adapter.getString("version")).put("adapterVersionScope", adapter.getString("scope"))
                .put("adapterVersionStatus", adapter.getString("status")))
            val messages = JSONArray(request.messages.map { message ->
                if (message.images.isEmpty()) diagnosticMessage(message)
                else message.copy(images = emptyList()).toJson().apply {
                    put("images", JSONArray(message.images.map { image ->
                        JSONObject().put("name", image.name).put("mediaType", image.mediaType)
                            .put("evidence", DiagnosticModelData.image(preparedContext, image.base64, image.mediaType, image.name))
                    }))
                }
            })
            preparedContext.event("model.request", JSONObject().put("boundary", "gateway.input").put("model", request.model)
                .put("provider", request.modelPlugin).put("apiBase", request.apiBase).put("temperature", request.temperature)
                .put("requireTool", request.requireTool).put("messages", messages)
                .put("materials", if (request.diagnosticSources.length() > 0) request.diagnosticSources.referencesCopy() else JSONArray(request.messages.mapIndexed { index, message ->
                    JSONObject().put("source", message.role.name.lowercase()).put("messageIndex", index)
                        .put("status", "not_instrumented")
                        .put("reason", "Message bytes are retained; source identity, revision and assembly decisions are not supplied by this caller")
                }))
                .put("tools", JSONArray(request.tools.map(ToolSpec::toJson)))
                .put("pluginOptions", JSONObject().putOpt("provider", request.pluginOptions.provider)
                    .put("fields", request.pluginOptions.fieldsFor(request.pluginOptions.provider.orEmpty()))))
            preparedContext
        } catch (error: Throwable) {
            plan.failure("execution.model.aborted", error, JSONObject().put("requestId", requestId)
                .put("model", request.model).put("provider", request.modelPlugin).put("attempt", attempt)
                .put("boundary", "gateway.prepare").put("invocationStarted", false),
                outcome = if (error is CancellationException || request.cancellation.isCancelled) "cancelled" else "failed")
            throw error
        }
        var thrown: Throwable? = null
        val cancellationId = UUID.randomUUID().toString()
        val cancellation = request.cancellation.onCancel {
            context.event("cancellation.requested", JSONObject().put("requestId", cancellationId)
                .put("targetSpanId", context.spanId).put("boundary", "model.gateway"))
        }
        try {
            request.cancellation.ensureActive()
            invoke(request.copy(diagnostic = context)) { event ->
                val elapsed = System.nanoTime() - start
                if (first == null && (event is ChatStreamEvent.Content || event is ChatStreamEvent.ToolCallDelta)) {
                    first = elapsed
                    context.event("model.first_output", JSONObject().put("elapsedNs", elapsed))
                }
                val row = JSONObject().put("sequence", events.length() + 1).put("elapsedNs", elapsed)
                when (event) {
                    is ChatStreamEvent.Content -> { row.put("type", "content").put("text", event.text); content.append(event.text) }
                    is ChatStreamEvent.ToolCallDelta -> row.put("type", "tool_call_delta").put("index", event.index)
                        .putOpt("callId", event.id).putOpt("name", event.name).putOpt("arguments", event.arguments)
                    is ChatStreamEvent.Failure -> { failed = true; row.put("type", "failure").put("message", event.message) }
                    is ChatStreamEvent.Finished -> { finished = event.reason; row.put("type", "finished").putOpt("reason", event.reason) }
                    ChatStreamEvent.Done -> { done = true; row.put("type", "done") }
                }
                events.put(row)
                onEvent(event)
            }
        } catch (error: Throwable) {
            thrown = error
            context.failure("model.exception", error, JSONObject().put("cancelled", error is CancellationException || request.cancellation.isCancelled),
                outcome = if (error is CancellationException || request.cancellation.isCancelled) "cancelled" else "failed")
            throw error
        } finally {
            cancellation.close()
            val cancelled = thrown is CancellationException || request.cancellation.isCancelled
            val complete = thrown == null && !failed && done && finished in setOf("stop", "tool_calls")
            val outcome = when {
                cancelled -> "cancelled"
                thrown != null || failed -> "failed"
                complete -> "ok"
                else -> "incomplete"
            }
            context.event("model.response", JSONObject().put("boundary", "gateway.output").put("events", events)
                .put("content", content.toString()).put("streamComplete", complete).put("doneObserved", done)
                .put("lastSequence", events.length()).put("localExecutionEnded", true)
                .putOpt("finishReason", finished).putOpt("firstOutputNs", first).put("elapsedNs", System.nanoTime() - start), outcome)
            if (cancelled) context.event("cancellation.observed", JSONObject().put("requestId", cancellationId)
                .put("targetSpanId", context.spanId).put("stopped", true).put("effectKnown", true)
                .put("scope", "local_gateway_invocation").put("remoteExecution", "not_observed")
                .put("evidence", JSONObject().put("boundary", "gateway.finally").put("localExecutionEnded", true)), "cancelled")
        }
    }
}

/** Which build of the adapter code handled a request: the source build, else a digest of the gateway class. */
private fun adapterIdentity(type: Class<*>): JSONObject {
    val build = type.getResourceAsStream("/reduction-source-version.txt")?.bufferedReader()?.use { it.readText().trim() }
    if (!build.isNullOrBlank()) return JSONObject().put("version", build).put("scope", "source_build").put("status", "observed")
    val compiled = type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class")?.use { it.readBytes() }
    return if (compiled != null) JSONObject().put("version", java.security.MessageDigest.getInstance("SHA-256")
        .digest(compiled).joinToString("") { "%02x".format(it) }).put("scope", "adapter_class_sha256:" + type.name).put("status", "observed")
    else JSONObject().put("version", "unknown").put("scope", "adapter_class").put("status", "not_observed")
}
