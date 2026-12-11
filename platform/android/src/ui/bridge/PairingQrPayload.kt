package com.mindtravel.reduction.platform.android.ui.bridge

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

internal object PairingQrPayload {
    data class Route(val host: String, val port: Int, val user: String, val hostKey: String)
    data class Value(val code: String, val transport: String, val route: Route? = null)

    private val v2 = Regex("reduction:pair:v2:([A-Za-z0-9_-]+)")
    private val codePattern = Regex("[0-9a-f]{32}")
    private val hostKeyPattern = Regex("SHA256:[A-Za-z0-9+/]{43}=?")
    private val controls = Regex("[\\x00-\\x1f\\x7f-\\x9f]")

    fun parse(value: String?): Value? {
        if (value == null) return null
        val encoded = v2.matchEntire(value)?.groupValues?.get(1) ?: return null
        val json = try {
            val padding = "=".repeat((4 - encoded.length % 4) % 4)
            JSONObject(String(Base64.getUrlDecoder().decode(encoded + padding), StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        if (json.optInt("version", 0) != 2) return null
        val code = json.optString("code")
        if (!codePattern.matches(code)) return null
        return when (json.optString("transport")) {
            "cloud" -> if (json.keys().asSequence().toSet() == setOf("version", "code", "transport")) Value(code, "cloud") else null
            "tailscale" -> {
                val host = json.optString("host").trim()
                val user = json.optString("user").trim()
                val key = json.optString("hostKey").trim()
                val port = json.optInt("port", 0)
                if (json.keys().asSequence().toSet() != setOf("version", "code", "transport", "host", "port", "user", "hostKey") ||
                    host.isEmpty() || host.length > 253 || controls.containsMatchIn(host) ||
                    user.isEmpty() || user.length > 128 || controls.containsMatchIn(user) ||
                    port !in 1..65535 || !hostKeyPattern.matches(key)) null
                else Value(code, "tailscale", Route(host, port, user, key))
            }
            else -> null
        }
    }

    fun code(value: String?): String? = parse(value)?.code
}
