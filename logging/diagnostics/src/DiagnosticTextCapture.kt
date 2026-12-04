package com.mindtravel.reduction.logging.diagnostics

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

/** Bounded streaming redaction before persistence, independent of output line length. */
class DiagnosticTextCapture internal constructor(
    private val log: DiagnosticLog,
    private val context: DiagnosticContext,
    private val name: String,
    private val mimeType: String
) {
    private val id = UUID.randomUUID().toString()
    private val redactor = log.streamRedactor()
    private val output = StringBuilder()
    private val segments = JSONArray()
    private val digest = MessageDigest.getInstance("SHA-256")
    private var bytes = 0L
    private var complete = true
    private var interruption: String? = null
    private var finished: JSONObject? = null

    init { context.event("evidence.capture.started", JSONObject().put("captureId", id).put("name", name).put("mimeType", mimeType)) }

    @Synchronized fun append(chunk: String) {
        check(finished == null) { "Diagnostic capture is already finished" }
        redactor.append(chunk, ::acceptText)
    }

    @Synchronized fun interrupted(reason: String) {
        check(finished == null) { "Diagnostic capture is already finished" }
        complete = false
        interruption = reason
        context.event("evidence.capture.interrupted",JSONObject().put("captureId",id).put("reason",reason),"incomplete")
    }

    private fun acceptText(text: String) {
        output.append(text)
        if (output.length >= SEGMENT_CHARS) flush()
    }

    private fun flush() {
        if (output.isEmpty()) return
        val trailing = if (output.last().isHighSurrogate()) output.last().toString() else ""
        val text = if (trailing.isEmpty()) output.toString() else output.substring(0, output.length - 1)
        if (text.isEmpty()) return
        val data = text.toByteArray(Charsets.UTF_8)
        digest.update(data)
        bytes += data.size
        val ref = log.capturedText(context.traceId, text, mimeType, name)
        complete = complete && ref.optBoolean("complete")
        val number = segments.length()
        segments.put(ref)
        if (context.event("evidence.capture.segment", JSONObject().put("captureId", id).put("sequence", number).put("evidence", ref)) == null) complete = false
        output.setLength(0)
        output.append(trailing)
    }

    @Synchronized fun finish(): JSONObject {
        finished?.let { return JSONObject(it.toString()) }
        redactor.finish(::acceptText)
        if (output.isNotEmpty() && output.last().isHighSurrogate()) output.append('\uFFFD')
        flush()
        val result = JSONObject().put("schemaVersion", DiagnosticLog.VERSION).put("kind", "text_capture")
            .put("captureId", id).put("mimeType", mimeType).put("name", log.redactText(name))
            .put("sha256", digest.digest().joinToString("") { "%02x".format(it) }).put("bytes", bytes)
            .put("segments", segments).put("redacted", true).put("complete", complete)
            .put("completeness", if (complete) "redacted" else if (interruption != null) "source_interrupted" else "write_failed")
            .putOpt("interruption",interruption)
        if (context.event("evidence.capture.finished", JSONObject().put("captureId", id).put("evidence", result)) == null) {
            result.put("complete", false).put("completeness", "write_failed")
        }
        finished = JSONObject(result.toString())
        return result
    }

    companion object {
        private const val SEGMENT_CHARS = 64 * 1024
    }
}
