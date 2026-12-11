package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.data.storage.library.PersonalStore
import java.nio.charset.StandardCharsets
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** One paired phone's relay identity. The credential is derived from the long-lived key and never stored. */
data class RelayIdentity(val library: String, val phone: String, val credential: String, val key: ByteArray)

/** The single owner of the long-lived pairing key is the personal library; this reads it per request. */
interface RelayIdentitySource {
    fun current(): RelayIdentity?
    fun clear()
}

/**
 * Reads the pairing key saved by [com.mindtravel.reduction.data.sync.SealedPersonalExchange] and derives the
 * relay credential. The key is not copied anywhere: the same `seal.desktopKey` stays the only copy.
 */
class PairingKeys(private val store: PersonalStore) : RelayIdentitySource {
    override fun current(): RelayIdentity? = store.transaction {
        val library = meta("seal.desktopLibrary") ?: return@transaction null
        val phone = meta("seal.ownPhone") ?: return@transaction null
        val encoded = meta("seal.desktopKey") ?: return@transaction null
        val key = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull()
            ?.takeIf { it.size == 32 } ?: return@transaction null
        RelayIdentity(library, phone, credential(key, library, phone), key)
    }

    override fun clear() {
        store.transaction {
            setMeta("seal.desktopLibrary", null)
            setMeta("seal.ownPhone", null)
            setMeta("seal.desktopKey", null)
        }
    }

    companion object {
        private const val CONTEXT = "reduction-relay-v2\u0000"

        fun credential(key: ByteArray, library: String, phone: String): String {
            val material = (CONTEXT + library + "\u0000" + phone).toByteArray(StandardCharsets.UTF_8)
            val digest = Mac.getInstance("HmacSHA256").run {
                init(SecretKeySpec(key, "HmacSHA256"))
                doFinal(material)
            }
            return digest.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        }
    }
}
