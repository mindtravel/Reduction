package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.http.DiagnosticWireCapture

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONObject

/** Provider SSE decoding belongs to the adapter, including arbitrary transport chunk boundaries. */
class ResponsesStreamDecoder(private val cancellation: CancelSignal, diagnostic: DiagnosticSpan?,
    private val onEvent: (JSONObject) -> Unit = {}, private val onText: (String) -> Unit) {
    private val pending = StringBuilder()
    private val data = mutableListOf<String>()
    private val capture = DiagnosticWireCapture(diagnostic, "responses.adapter.receive")
    fun accept(chunk: String) {
        cancellation.ensureActive()
        pending.append(chunk)
        require(pending.length <= 8 * 1024 * 1024) { "Model response frame is too large" }
        while (true) {
            val end = pending.indexOf("\n")
            if (end < 0) return
            val line = pending.substring(0, end).removeSuffix("\r")
            pending.delete(0, end + 1)
            line(line)
        }
    }
    private fun line(value: String) {
        cancellation.ensureActive()
        capture.accept(value)
        when {
            value.isEmpty() -> dispatch()
            value.startsWith("data:") -> data += value.substringAfter(':').removePrefix(" ")
        }
    }
    private fun dispatch() {
        if (data.isEmpty()) return
        val payload = data.joinToString("\n"); data.clear()
        val event = runCatching { JSONObject(payload) }.getOrNull() ?: return
        onEvent(event)
        if (event.optString("type") == "response.output_text.delta") onText(event.getString("delta"))
    }
    fun finish() {
        if (pending.isNotEmpty()) { line(pending.toString()); pending.clear() }
        dispatch()
    }
    fun close(complete: Boolean) = capture.close(complete)
}

fun responsesEvents(body: String): List<JSONObject> {
    val events = mutableListOf<JSONObject>()
    val decoder = ResponsesStreamDecoder(CancelSignal(), null, { events += it }) {}
    try { decoder.accept(body); decoder.finish() } finally { decoder.close(true) }
    return events
}

/** Safe text projection for a host observer of raw Responses fragments. Incomplete JSON is withheld. */
fun responsesText(raw: String): String = responsesEvents(raw).filter {
    it.optString("type") == "response.output_text.delta"
}.joinToString("") { it.optString("delta") }
