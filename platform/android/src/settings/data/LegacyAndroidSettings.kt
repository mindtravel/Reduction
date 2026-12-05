package com.mindtravel.reduction.platform.android.settings.data

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.mindtravel.reduction.runtime.config.AppSettings
import org.json.JSONObject
import java.io.File
import java.security.KeyStore

/** Read the Android settings written before the device record moved into the personal library. */
internal object LegacyAndroidSettings {
    internal const val ENCRYPTED = "deepseek_settings"
    internal const val PLAIN = "deepseek_settings_plain"
    internal const val SETTINGS = "settings_v2"
    private val keysets = setOf(
        "__androidx_security_crypto_encrypted_prefs_key_keyset__",
        "__androidx_security_crypto_encrypted_prefs_value_keyset__"
    )

    fun read(context: Context, keys: KeyStore): AppSettings? {
        val folder = File(context.applicationInfo.dataDir, "shared_prefs")
        fun exists(name: String) = File(folder, "$name.xml").exists() || File(folder, "$name.xml.bak").exists()
        val encrypted = exists(ENCRYPTED)
        val plain = exists(PLAIN)
        if (!encrypted && !plain) return null

        var encryptedFailure: Exception? = null
        if (encrypted) {
            try {
                readEncrypted(context, keys)?.let { return decode(it) }
            } catch (error: Exception) {
                // The old Android client used plain preferences on devices where encryption was unavailable.
                encryptedFailure = error
            }
        }
        if (plain) {
            context.getSharedPreferences(PLAIN, Context.MODE_PRIVATE).getString(SETTINGS, null)?.let { return decode(it) }
        }
        encryptedFailure?.let { throw it }
        // Merely starting the old app created a preferences file containing only the two Tink keysets.
        return AppSettings()
    }

    @Suppress("DEPRECATION")
    private fun readEncrypted(context: Context, keys: KeyStore): String? {
        val names = context.getSharedPreferences(ENCRYPTED, Context.MODE_PRIVATE).all.keys
        if (names == keysets) return null
        check(names.containsAll(keysets) && keys.containsAlias(MasterKey.DEFAULT_MASTER_KEY_ALIAS)) {
            "旧设置解密密钥不可用"
        }
        return EncryptedSharedPreferences.create(
            ENCRYPTED, MasterKey.DEFAULT_MASTER_KEY_ALIAS, context,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        ).getString(SETTINGS, null)
    }

    internal fun decode(raw: String): AppSettings {
        val settings = JSONObject(raw)
        val roles = settings.getJSONObject("roleModels")
        rename(roles, "assistant", "secretary")
        rename(roles, "staff", "worker", "subAgent")
        rename(settings.getJSONObject("promptLibrary"), "assistantId", "secretaryId")
        return AppSettings.fromJson(settings.toString())
    }

    private fun rename(row: JSONObject, current: String, vararg former: String) {
        val old = former.filter(row::has)
        if (old.isEmpty()) return
        require(old.size == 1 && !row.has(current)) { "旧设置字段存在冲突" }
        row.put(current, row.remove(old.single()))
    }
}
