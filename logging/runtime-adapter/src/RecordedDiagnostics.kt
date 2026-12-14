package com.mindtravel.reduction.logging.runtimeadapter

import com.mindtravel.reduction.logging.diagnostics.DiagnosticContext
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.diagnostics.DiagnosticTextCapture
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticCapture
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Bind a runtime span to the actual recorder that owns all of its evidence. */
fun DiagnosticLog.span(traceId: String = UUID.randomUUID().toString(), component: String,
                       businessRefs: JSONObject = JSONObject(), parentSpanId: String? = null,
                       links: JSONArray = JSONArray(), spanId: String = UUID.randomUUID().toString()): DiagnosticSpan =
    RecordedSpan(context(traceId, component, businessRefs, parentSpanId, links, spanId))

private class RecordedSpan(private val context: DiagnosticContext) : DiagnosticSpan {
    override val traceId get() = context.traceId
    override val spanId get() = context.spanId
    override val parentSpanId get() = context.parentSpanId
    override val component get() = context.component
    override val businessRefs get() = context.businessRefs
    override val links get() = context.links

    override fun child(component: String, refs: JSONObject): DiagnosticSpan = RecordedSpan(context.child(component, refs))
    override fun withLinks(links: JSONArray): DiagnosticSpan = RecordedSpan(context.withLinks(links))
    override fun relatedTrace(traceId: String, component: String, refs: JSONObject, relation: String): DiagnosticSpan =
        RecordedSpan(context.relatedTrace(traceId, component, refs, relation))
    override fun registerSecrets(vararg values: String) = context.registerSecrets(*values)
    override fun event(type: String, data: JSONObject, outcome: String, eventId: String?, occurredAtUtc: String?) =
        context.event(type, data, outcome, eventId, occurredAtUtc)
    override fun prepare(type: String, data: JSONObject, outcome: String, eventId: String, occurredAtUtc: String?) =
        context.prepare(type, data, outcome, eventId, occurredAtUtc)
    override fun text(value: String, mimeType: String, name: String) = context.text(value, mimeType, name)
    override fun json(value: Any, name: String) = context.json(value, name)
    override fun blob(bytes: ByteArray, mimeType: String, name: String) = context.blob(bytes, mimeType, name)
    override fun openTextCapture(name: String, mimeType: String): DiagnosticCapture =
        RecordedCapture(context.openTextCapture(name, mimeType))
    override fun failure(type: String, error: Throwable, data: JSONObject, outcome: String) =
        context.failure(type, error, data, outcome)
}

private class RecordedCapture(private val capture: DiagnosticTextCapture) : DiagnosticCapture {
    override fun append(chunk: String) = capture.append(chunk)
    override fun interrupted(reason: String) = capture.interrupted(reason)
    override fun finish() = capture.finish()
}
