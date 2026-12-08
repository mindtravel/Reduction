package com.mindtravel.reduction.platform.android.sync

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.plugin.standard.settings.account.EncryptedAccountSession
import org.json.JSONObject
import java.io.File
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** The cloud pairing bearer is device-local and never enters the personal library. */
class CloudPairingSession(context: Context) {
    data class Value(val token: String, val library: String, val expiresAt: Long)

    private val store = EncryptedAccountSession(
        File(context.noBackupFilesDir, "cloud-pairing.v1").toPath(),
        ::cipher
    )

    @Synchronized
    fun load(now: Long = System.currentTimeMillis()): Value? {
        val raw = store.load() ?: return null
        val value = runCatching {
            val json = JSONObject(raw)
            Value(json.getString("token"), json.getString("library"), json.getLong("expiresAt"))
        }.getOrNull() ?: run { store.clear(); return null }
        if (value.expiresAt <= now || !value.token.matches(Regex("[A-Za-z0-9_-]{43}"))) {
            store.clear()
            return null
        }
        return value
    }

    @Synchronized
    fun save(token: String, library: String, expiresAt: Long) {
        require(token.matches(Regex("[A-Za-z0-9_-]{43}")))
        require(library.matches(Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")))
        store.save(JSONObject().put("token", token).put("library", library).put("expiresAt", expiresAt).toString())
    }

    @Synchronized
    fun clear() = store.clear()

    private fun cipher(create: Boolean): SettingsCipher {
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(KEY_ALIAS) && create) {
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(KEY_ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
        }
        val key = keys.getKey(KEY_ALIAS, null) as? SecretKey ?: error("Cloud pairing key unavailable")
        return SettingsCipher(key)
    }

    private companion object {
        const val KEY_ALIAS = "reduction-cloud-pairing-v1"
    }
}
