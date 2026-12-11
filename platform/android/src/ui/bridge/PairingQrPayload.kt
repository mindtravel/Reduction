package com.mindtravel.reduction.platform.android.ui.bridge

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

internal object PairingQrPayload {
    data class Direct(val host: String, val port: Int, val user: String, val hostKey: String)
    data class Value(val code: String, val library: String, val relay: String, val direct: Direct? = null)
    sealed interface Result {
        data class Parsed(val value: Value) : Result
        /** A code made before the relay protocol; the desktop must be updated and issue a new one. */
        data object Outdated : Result
        data object Invalid : Result
    }

    private val envelope = Regex("reduction:pair:v(\\d+):([A-Za-z0-9_-]+)")
    private val codePattern = Regex("[0-9a-f]{32}")
    private val libraryPattern = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
    private val hostKeyPattern = Regex("SHA256:[A-Za-z0-9+/]{43}=?")
    private val controls = Regex("[\\x00-\\x1f\\x7f-\\x9f]")

    fun parseResult(value: String?): Result {
        if (value == null) return Result.Invalid
        val match = envelope.matchEntire(value) ?: return Result.Invalid
        val declared = match.groupValues[1].toIntOrNull() ?: return Result.Invalid
        val json = try {
            val encoded = match.groupValues[2]
            val padding = "=".repeat((4 - encoded.length % 4) % 4)
            JSONObject(String(Base64.getUrlDecoder().decode(encoded + padding), StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return Result.Invalid
        }
        val version = json.optInt("version", 0)
        if (version < 3 || declared < 3) return Result.Outdated
        if (version != 3) return Result.Invalid
        val code = json.optString("code")
        if (!codePattern.matches(code)) return Result.Invalid
        val library = json.optString("library")
        val relay = json.optString("relay").trim().trimEnd('/')
        if (!libraryPattern.matches(library) || !httpsBase(relay)) return Result.Invalid
        val keys = json.keys().asSequence().toSet()
        val direct = if (json.has("direct")) parseDirect(json.optJSONObject("direct") ?: return Result.Invalid)
            else null
        val expected = if (direct == null) setOf("version", "code", "library", "relay")
            else setOf("version", "code", "library", "relay", "direct")
        if (keys != expected) return Result.Invalid
        return Result.Parsed(Value(code, library, relay, direct))
    }

    private fun parseDirect(json: JSONObject): Direct? {
        val host = json.optString("host").trim()
        val user = json.optString("user").trim()
        val key = json.optString("hostKey").trim()
        val port = json.optInt("port", 0)
        if (json.keys().asSequence().toSet() != setOf("host", "port", "user", "hostKey") ||
            host.isEmpty() || host.length > 253 || controls.containsMatchIn(host) ||
            user.isEmpty() || user.length > 128 || controls.containsMatchIn(user) ||
            port !in 1..65535 || !hostKeyPattern.matches(key)) return null
        return Direct(host, port, user, key)
    }

    private fun httpsBase(value: String): Boolean =
        value.startsWith("https://") && value.length in 9..512 && value.none { it.isWhitespace() || it.isISOControl() }

    fun parse(value: String?): Value? = (parseResult(value) as? Result.Parsed)?.value
    fun code(value: String?): String? = parse(value)?.code
}
