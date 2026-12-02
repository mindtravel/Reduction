package com.mindtravel.reduction.plugin.model.adapters.chat

import com.mindtravel.reduction.plugin.model.support.CodexModelSession
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelStreamingTransport
import com.mindtravel.reduction.runtime.api.model.ModelTransport
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONArray
import org.json.JSONObject

/** Dot-specific lease ownership stays inside this adapter, including tool-free completion. */
class GptDotModelSession(
    binding: ModelBinding,
    send: ModelTransport,
    options: ModelPluginOptions = ModelPluginOptions(),
    private val streamResponse: ModelStreamingTransport? = null,
    private val retainToolLease: Boolean = true
) : CodexModelSession(binding, send, options, "GPT-Dot") {
    private var lease = newLease()
    private var leasePending = false
    private var lastDiagnostic: DiagnosticSpan? = null
    private var cleanupFailure: Throwable? = null

    override fun negotiate(input: ModelInput): ModelPlan {
        requireOpen()
        cleanupFailure?.let { throw ModelFailure(ModelFailureKind.CLEANUP_FAILED, "上次远端工具会话释放失败，不能继续使用此会话", it) }
        return super.negotiate(input)
    }

    override fun sendRequest(body: ByteArray, signal: CancelSignal, diagnostic: DiagnosticSpan?, delta: (String) -> Unit): ModelTransportResponse =
        streamResponse?.invoke(body, signal, diagnostic, delta) ?: send(body, signal, diagnostic)

    override fun prepare(body: JSONObject, input: ModelInput) {
        super.prepare(body, input)
        body.put("instructions", GptDotHostPermissions.instructions)
        lastDiagnostic = input.diagnostic
        if (!body.has("tools")) { releaseLease(); return }
        if (retainToolLease) {
            leasePending = true
            body.put("metadata", JSONObject().put("dots_tool_lease", lease))
        } else body.put("metadata", JSONObject().put("dots_tool_lifetime", "response"))
    }

    override fun received(input: ModelInput, response: JSONObject, output: JSONArray) {
        if (!retainToolLease) return
        val pending = (0 until output.length()).any { output.getJSONObject(it).optString("type") == "function_call" }
        if (pending && response.optJSONObject("metadata")?.optString("dots_tool_lease") != lease)
            throw ModelFailure(ModelFailureKind.INVALID_OUTPUT, "GPT-Dot 工具会话回执与请求不匹配")
        leasePending = pending
    }

    override fun rejectedCandidate() {
        releaseLease()
        lease = newLease()
    }

    override fun busy(code: String?, message: String?) = super.busy(code, message) ||
        message == "Too many active Codex tool sessions" ||
        (code == "dot_upstream_error" && message == "Concurrent model requests for the same Codex turn")
    override fun transient(code: String, message: String): Boolean = super.transient(code, message) ||
        message.equals("Upstream WebSocket closed", ignoreCase = true) || code in setOf("ECONNRESET", "ECONNABORTED") ||
        code == "UPSTREAM_RPC_TIMEOUT" && message == "Upstream RPC timeout: thread/start" ||
        code in setOf("", "dot_upstream_error") && message in setOf("read ECONNRESET", "write ECONNABORTED", "WebSocket handshake timeout", "Local proxy connection timed out")

    override fun release() = releaseLease()

    private fun newLease() = java.util.UUID.randomUUID().toString().replace("-", "")

    private fun releaseLease() {
        if (!leasePending) return
        val packet = JSONObject().put("dots_release_tool_lease", lease)
        val trace = lastDiagnostic?.child("model.lease", JSONObject().put("requestId", java.util.UUID.randomUUID().toString()))
        trace?.event("model.lease.release_requested", JSONObject().put("leaseId", lease))
        try {
            trace?.event("model.wire.request", JSONObject().put("boundary", "dot.lease.release").put("body", packet))
            val raw = send(packet.toString().toByteArray(Charsets.UTF_8), CancelSignal(), trace)
            if (raw.statusCode !in 200..299) throw ModelFailure(ModelFailureKind.CLEANUP_FAILED, "GPT-Dot 工具会话清理未获确认")
            leasePending = false
            cleanupFailure = null
            trace?.event("model.lease.released", JSONObject().put("leaseId", lease).put("httpStatus", raw.statusCode), "ok")
        } catch (error: Exception) {
            cleanupFailure = error
            trace?.failure("model.lease.release_failed", error, JSONObject().put("leaseId", lease))
            throw if (error is ModelFailure && error.kind == ModelFailureKind.CLEANUP_FAILED) error
                else ModelFailure(ModelFailureKind.CLEANUP_FAILED, "GPT-Dot 工具会话释放失败", error)
        }
    }
}
