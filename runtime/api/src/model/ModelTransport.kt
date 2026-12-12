package com.mindtravel.reduction.runtime.api.model

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections

/** A complete response. The host has closed its stream/process before returning it. */
class ModelTransportResponse(val statusCode: Int, headers: Map<String, List<String>> = emptyMap(), val body: String) {
    init {
        require(statusCode in 200..599) { "Invalid final model transport status" }
        require(headers.keys.all { it.isNotBlank() && '\r' !in it && '\n' !in it })
        require(headers.values.flatten().none { '\r' in it || '\n' in it })
    }
    val headers: Map<String, List<String>> = Collections.unmodifiableMap(headers.mapValues {
        Collections.unmodifiableList(it.value.toList())
    })
    fun headerValues(name: String): List<String> = headers.filterKeys { it.equals(name, true) }.values.flatten()
    fun withBody(value: String) = ModelTransportResponse(statusCode, headers, value)
    fun toJson(): JSONObject = JSONObject().put("version", 1).put("statusCode", statusCode)
        .put("headers", JSONObject().apply { headers.forEach { (name, values) -> put(name, JSONArray(values)) } }).put("body", body)
    companion object {
        const val FORMAT = "model-transport-v1"
        fun fromJson(value: JSONObject): ModelTransportResponse {
            require(value.keys().asSequence().toSet() == setOf("version", "statusCode", "headers", "body") && value.get("version") == 1) {
                "模型传输格式不匹配，请更新配对两端"
            }
            val status = value.get("statusCode") as? Int ?: error("Invalid model transport status")
            val headers = value.getJSONObject("headers")
            val fields = headers.keys().asSequence().associateWith { name ->
                val entries = headers.getJSONArray(name)
                List(entries.length()) { entries.get(it) as? String ?: error("Invalid model response header") }
            }
            return ModelTransportResponse(status, fields, value.get("body") as? String ?: error("Invalid model response body"))
        }
    }
}

/** Addresses, HTTP clients, process commands and credentials stay with the host adapter. */
typealias ModelTransport = (ByteArray, CancelSignal, DiagnosticSpan?) -> ModelTransportResponse
/**
 * Synchronous response-body streaming: callbacks run during the host read and before this call returns.
 * Fragments are raw text, never decoded provider tokens; frame/chunk boundaries are not guaranteed.
 * The host owns the response/process and cancellation registration throughout the call. It must close
 * them on success, failure or cancellation, and stop callbacks before returning or throwing.
 * Returning a complete response confirms transport completion, not provider-terminal validity.
 * Buffered ModelTransport adapters retain their original behavior: no content is delivered before return.
 */
typealias ModelStreamingTransport = (ByteArray, CancelSignal, DiagnosticSpan?, (String) -> Unit) -> ModelTransportResponse
