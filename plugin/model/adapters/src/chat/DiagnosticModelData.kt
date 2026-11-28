package com.mindtravel.reduction.model.chat

import com.mindtravel.reduction.diagnostics.DiagnosticContext
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** Preserve visible protocol data; hidden reasoning is deliberately outside the diagnostic record. */
object DiagnosticModelData {
    /** Safe text projection for a host observer of raw provider fragments. Incomplete JSON is withheld. */
    fun responseText(raw: String): String = responsesEvents(raw).filter {
        it.optString("type") == "response.output_text.delta"
    }.joinToString("") { it.optString("delta") }

    fun adapterIdentity(plugin: String?, fallback: Class<*>): JSONObject {
        val type = when (plugin) {
            "codex" -> CodexModelSession::class.java
            "gpt-dot" -> GptDotModelSession::class.java
            "completions" -> DeepSeekModelSession::class.java
            else -> fallback
        }
        val build = type.getResourceAsStream("/reduction-source-version.txt")?.bufferedReader()?.use { it.readText().trim() }
        if (!build.isNullOrBlank()) return JSONObject().put("version", build).put("scope", "source_build").put("status", "observed")
        val compiled = type.getResourceAsStream("/" + type.name.replace('.', '/') + ".class")?.use { it.readBytes() }
        return if (compiled != null) JSONObject().put("version", java.security.MessageDigest.getInstance("SHA-256")
            .digest(compiled).joinToString("") { "%02x".format(it) }).put("scope", "adapter_class_sha256:" + type.name).put("status", "observed")
        else JSONObject().put("version", "unknown").put("scope", "adapter_class").put("status", "not_observed")
    }
    /** Stable across Android's insertion-ordered JSONObject and the JVM implementation. */
    fun requestDigest(value: Any): String {
        fun canonical(item: Any?): String = when (item) {
            null, JSONObject.NULL -> "null"
            is JSONObject -> item.keys().asSequence().toList().sorted().joinToString(",", "{", "}") {
                JSONObject.quote(it) + ":" + canonical(item.get(it))
            }
            is JSONArray -> (0 until item.length()).joinToString(",", "[", "]") { canonical(item.get(it)) }
            is String -> JSONObject.quote(item)
            else -> item.toString()
        }
        return java.security.MessageDigest.getInstance("SHA-256").digest(canonical(value).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }
    private val excluded = setOf("reasoning_content", "encrypted_content", "reasoning_text", "continuation")
    fun image(context: DiagnosticContext, base64: String, mediaType: String, name: String): JSONObject = try {
        context.blob(Base64.getDecoder().decode(base64), mediaType, name)
    } catch (error: IllegalArgumentException) {
        context.failure("model.invalid_image", error, JSONObject().put("name", name))
        context.text(base64, "text/plain", name + ".invalid-base64")
    }

    fun visible(context: DiagnosticContext, value: Any): Any = when (value) {
        is JSONObject -> if (value.optString("type") == "reasoning" || value.optString("type").startsWith("response.reasoning")) {
            JSONObject().put("type", value.optString("type")).put("diagnosticOmission", "hidden_reasoning")
        } else JSONObject().apply {
            for (key in value.keys()) put(key, if (key in excluded) JSONObject().put("diagnosticOmission", "hidden_reasoning") else visible(context, value.get(key)))
        }
        is JSONArray -> JSONArray().apply { for (i in 0 until value.length()) put(visible(context, value.get(i))) }
        is String -> if (value.startsWith("data:image/") && value.contains(";base64,")) {
            val mediaType = value.substringAfter("data:").substringBefore(";base64,")
            JSONObject().put("diagnosticImage", image(context, value.substringAfter(";base64,"), mediaType, "model-input"))
        } else value
        else -> value
    }

    fun packet(context: DiagnosticContext, packet: String): Any {
        val trimmed = packet.trim()
        return when {
            trimmed.startsWith("{") -> runCatching { visible(context, JSONObject(trimmed)) }.getOrElse { packet }
            trimmed.startsWith("[") -> runCatching { visible(context, JSONArray(trimmed)) }.getOrElse { packet }
            else -> packet
        }
    }

    fun response(context: DiagnosticContext, raw: String): JSONArray = JSONArray().apply {
        for (line in raw.lineSequence()) {
            if (line.startsWith("data:")) put(JSONObject().put("data", packet(context, line.substringAfter(':').trim())))
            else if (line.isNotEmpty()) put(JSONObject().put("line", packet(context, line)))
        }
    }
}

/** Batches disk work while flushing every received public frame on transport failure or closure. */
class DiagnosticWireCapture(private val context: DiagnosticContext?, private val boundary: String) {
    private val start = System.nanoTime()
    private var frames = JSONArray()
    private var size = 0
    private var sequence = 0
    private var closed = false
    fun accept(line: String) {
        val diagnostic = context ?: return
        check(!closed)
        frames.put(JSONObject().put("sequence", ++sequence).put("elapsedNs", System.nanoTime() - start)
            .put("data", DiagnosticModelData.packet(diagnostic, if (line.startsWith("data:")) line.substringAfter(':').trim() else line)))
        size += line.length
        if (size >= 64 * 1024 || frames.length() >= 128) flush()
    }
    private fun flush() {
        if (frames.length() == 0) return
        context?.event("model.wire.response_batch", JSONObject().put("boundary", boundary).put("frames", frames)
            .put("firstSequence", sequence - frames.length() + 1).put("lastSequence", sequence))
        frames = JSONArray(); size = 0
    }
    fun close(bodyReadComplete: Boolean) {
        if (closed) return
        flush(); closed = true
        context?.event("model.wire.capture_closed", JSONObject().put("boundary", boundary).put("frameCount", sequence)
            .put("bodyReadComplete", bodyReadComplete), if (bodyReadComplete) "ok" else "incomplete")
    }
}
