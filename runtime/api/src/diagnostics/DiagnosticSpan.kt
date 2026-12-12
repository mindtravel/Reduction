package com.mindtravel.reduction.runtime.api.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CancellationException

/** A span remains bound to the recorder, trace and causal links that produced it. */
interface DiagnosticSpan {
    val traceId: String
    val spanId: String
    val parentSpanId: String?
    val component: String
    val businessRefs: JSONObject
    val links: JSONArray

    fun child(component: String, refs: JSONObject = JSONObject()): DiagnosticSpan
    fun withLinks(links: JSONArray): DiagnosticSpan
    fun relatedTrace(traceId: String = UUID.randomUUID().toString(), component: String,
                     refs: JSONObject = JSONObject(), relation: String = "related"): DiagnosticSpan
    fun registerSecrets(vararg values: String)
    fun event(type: String, data: JSONObject = JSONObject(), outcome: String = "",
              eventId: String? = null, occurredAtUtc: String? = null): JSONObject?
    fun prepare(type: String, data: JSONObject = JSONObject(), outcome: String = "",
                eventId: String = UUID.randomUUID().toString(), occurredAtUtc: String? = null): JSONObject
    fun text(value: String, mimeType: String = "text/plain", name: String = ""): JSONObject
    fun json(value: Any, name: String = ""): JSONObject
    fun blob(bytes: ByteArray, mimeType: String, name: String = ""): JSONObject
    fun openTextCapture(name: String, mimeType: String = "text/plain"): DiagnosticCapture
    fun failure(type: String, error: Throwable, data: JSONObject = JSONObject(),
                outcome: String = if (error is CancellationException) "cancelled" else "failed"): JSONObject?
}

interface DiagnosticCapture {
    fun append(chunk: String)
    fun interrupted(reason: String)
    fun finish(): JSONObject
}

/** Publication and inspection required by a transactional diagnostic outbox. */
interface DiagnosticRecorder {
    fun context(traceId: String = UUID.randomUUID().toString(), component: String,
                businessRefs: JSONObject = JSONObject(), parentSpanId: String? = null,
                links: JSONArray = JSONArray(), spanId: String = UUID.randomUUID().toString()): DiagnosticSpan
    fun publish(prepared: JSONObject): JSONObject?
    fun readTrace(traceId: String): JSONArray
    fun readEvidence(reference: JSONObject): ByteArray
    fun hasStoredTrace(traceId: String): Boolean
}
