package com.mindtravel.reduction.platform.android.ui.bridge

import org.json.JSONObject
import java.nio.charset.StandardCharsets
import java.util.Base64

internal object PairingQrPayload {
    data class Route(val host: String, val port: Int, val user: String, val hostKey: String)
    data class Value(val code: String, val route: Route? = null)

    private val v1 = Regex("reduction:pair:v1:([0-9a-f]{32})")
    private val v2 = Regex("reduction:pair:v2:([A-Za-z0-9_-]+)")
    private val hostKey = Regex("SHA256:[A-Za-z0-9+/]{43}=?")
    private val controls = Regex("[\\x00-\\x1f\\x7f-\\x9f]")

    fun parse(value: String?): Value? {
        if (value == null) return null
        v1.matchEntire(value)?.let { return Value(it.groupValues[1]) }
        val encoded = v2.matchEntire(value)?.groupValues?.get(1) ?: return null
        val json = try {
            val padding = "=".repeat((4 - encoded.length % 4) % 4)
            JSONObject(String(Base64.getUrlDecoder().decode(encoded + padding), StandardCharsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        val code = json.optString("code")
        if (!Regex("[0-9a-f]{32}").matches(code)) return null
        if (json.optString("transport") != "ssh") return Value(code)
        val host = json.optString("host").trim()
        val user = json.optString("user").trim()
        val key = json.optString("hostKey").trim()
        val port = json.optInt("port", 0)
        if (host.isEmpty() || host.length > 253 || controls.containsMatchIn(host) ||
            user.isEmpty() || user.length > 128 || controls.containsMatchIn(user) ||
            port !in 1..65535 || !hostKey.matches(key)) return null
        return Value(code, Route(host, port, user, key))
    }

    fun code(value: String?): String? = parse(value)?.code
}
