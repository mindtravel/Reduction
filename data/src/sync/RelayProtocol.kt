package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.CanonicalJson

import org.json.JSONObject
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** The credential the relay server forwards, and the long-lived update signature. */
object RelayProtocol {
    const val VERSION = "reduction-relay-v2"
    private const val CREDENTIAL_PREFIX = "reduction-relay-v2\u0000"
    private const val UPDATE_PREFIX = "reduction-update-v1\u0000"

    fun credential(secretBase64: String, library: String, phone: String): ByteArray {
        val key = Base64.getDecoder().decode(secretBase64)
        require(key.size == 32) { "配对密钥长度无效" }
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal((CREDENTIAL_PREFIX + library + "\u0000" + phone).toByteArray(Charsets.UTF_8))
        }
    }

    fun credentialHex(secretBase64: String, library: String, phone: String): String =
        credential(secretBase64, library, phone).joinToString("") { "%02x".format(it) }

    /** `SHA-256(credential)` as the server stores it; the wire form is the hex credential. */
    fun credentialDigest(credentialHex: String): String {
        val bytes = ByteArray(credentialHex.length / 2) { index ->
            credentialHex.substring(index * 2, index * 2 + 2).toInt(16).toByte()
        }
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    /** Constant-time comparison of `Authorization: Bearer <hex>` against one paired phone. */
    fun matches(authorization: String?, credential: ByteArray): Boolean {
        if (authorization == null || !authorization.startsWith("Bearer ")) return false
        val presented = authorization.removePrefix("Bearer ").trim().lowercase()
        if (presented.length != credential.size * 2) return false
        val bytes = ByteArray(credential.size) { index ->
            runCatching { presented.substring(index * 2, index * 2 + 2).toInt(16).toByte() }.getOrNull()
                ?: return false
        }
        return MessageDigest.isEqual(bytes, credential)
    }

    fun updateSignature(secretBase64: String, manifest: JSONObject): String {
        val key = Base64.getDecoder().decode(secretBase64)
        require(key.size == 32) { "配对密钥长度无效" }
        return Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            doFinal((UPDATE_PREFIX + CanonicalJson.canonical(manifest)).toByteArray(Charsets.UTF_8))
        }.joinToString("") { "%02x".format(it) }
    }

    fun verifyUpdateSignature(secretBase64: String, manifest: JSONObject, signature: String): Boolean {
        val expected = updateSignature(secretBase64, manifest)
        return MessageDigest.isEqual(expected.toByteArray(Charsets.US_ASCII), signature.lowercase().toByteArray(Charsets.US_ASCII))
    }
}

/**
 * A monotonic, persisted sequence per direction and purpose. The sender advances it before
 * sealing; the receiver only advances the same window, so a replayed or out-of-order packet
 * is refused before it can touch business state.
 */
class RelayWindow(private val store: PersonalStore) {
    class ReplayDropped(message: String) : IllegalArgumentException(message)

    private fun key(direction: String, purpose: String) = "relay.sequence.$direction.$purpose"

    fun next(direction: String, purpose: String): Long = store.transaction {
        val next = Math.addExact(meta(key(direction, purpose))?.toLong() ?: 0L, 1L)
        setMeta(key(direction, purpose), next.toString())
        next
    }

    fun reset(direction: String, purpose: String) = store.transaction {
        setMeta(key(direction, purpose), null)
    }

    fun accept(direction: String, purpose: String, sequence: Long): Boolean = store.transaction {
        val seen = meta(key(direction, purpose))?.toLong() ?: 0L
        if (sequence <= seen) {
            val dropped = (meta(DROPPED)?.toLong() ?: 0L) + 1L
            setMeta(DROPPED, dropped.toString())
            false
        } else {
            setMeta(key(direction, purpose), sequence.toString())
            true
        }
    }

    fun lastDropped(): Long = store.transaction { meta(DROPPED)?.toLong() ?: 0L }

    companion object {
        const val DROPPED = "relay.replay.dropped"
    }
}
