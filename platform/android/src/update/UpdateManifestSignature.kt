package com.mindtravel.reduction.platform.android.update

import org.json.JSONArray
import org.json.JSONObject
import java.nio.charset.StandardCharsets
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * The signed update manifest shared by the direct and relay transports.
 * `signature = HMAC-SHA256(key, "reduction-update-v1\0" + canonical(manifest))`.
 */
object UpdateManifestSignature {
    private const val CONTEXT = "reduction-update-v1\u0000"
    private val HEX = Regex("[a-fA-F0-9]{64}")

    fun canonical(value: Any?): String = when (value) {
        is JSONObject -> value.keys().asSequence().sorted()
            .joinToString(",", "{", "}") { key -> JSONObject.quote(key) + ":" + canonical(value.get(key)) }
        is JSONArray -> (0 until value.length()).joinToString(",", "[", "]") { index -> canonical(value.get(index)) }
        is String -> JSONObject.quote(value)
        is Number, is Boolean -> value.toString()
        JSONObject.NULL, null -> "null"
        else -> JSONObject.quote(value.toString())
    }

    fun verify(key: ByteArray, manifest: JSONObject, signature: String): Boolean {
        if (!HEX.matches(signature)) return false
        val expected = sign(key, manifest).lowercase()
        return java.security.MessageDigest.isEqual(
            expected.toByteArray(StandardCharsets.US_ASCII),
            signature.lowercase().toByteArray(StandardCharsets.US_ASCII))
    }

    fun sign(key: ByteArray, manifest: JSONObject): String {
        val material = (CONTEXT + canonical(manifest)).toByteArray(StandardCharsets.UTF_8)
        val digest = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal(material)
        }
        return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
    }
}
