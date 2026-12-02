package com.mindtravel.reduction.plugin.model.adapters.chat

import com.mindtravel.reduction.plugin.model.support.CodexModelSession
import com.mindtravel.reduction.plugin.model.support.responsesEvents
import org.json.JSONObject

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
}
