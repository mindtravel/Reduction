package com.mindtravel.reduction.platform.android.settings.data

import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.plugin.standard.settings.SettingsSaveReceipt

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import org.json.JSONObject

class SettingsRepository private constructor(
    private val library: LibrarySettings, initialization: Initialization
) : SettingsGateway {
    private val cipher = initialization.cipher
    val upgradeWarning = initialization.warning
    private val pcProfileRevision = AtomicLong()
    @Volatile var onPcProfileChanged: () -> Unit = {}

    constructor(context: Context, library: LibrarySettings) : this(library, open(context, library))

    /** The gateway can also be constructed with an already opened host key. */
    internal constructor(library: LibrarySettings, cipher: SettingsCipher) : this(library, Initialization(cipher, null))

    init {
        library.bindCipher(cipher)
        library.load(cipher)
    }

    private data class Initialization(val cipher: SettingsCipher, val warning: String?)

    companion object {
        private fun open(context: Context, library: LibrarySettings): Initialization {
            val alias = "reduction-settings-v1"
            val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!keys.containsAlias(alias)) {
                check(!library.hasDeviceSettings() && !library.hasMikaDeviceSettings() && !library.hasEncryptedModelSettings()) {
                    "本机设置密钥不可用"
                }
                KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                    init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                    generateKey()
                }
            }
            val cipher = SettingsCipher(keys.getKey(alias, null) as SecretKey)
            library.bindCipher(cipher)
            var warning: String? = null
            if (!library.hasDeviceSettings()) {
                val saved = try {
                    LegacyAndroidSettings.read(context, keys)
                } catch (error: Exception) {
                    Logs.add("Android settings upgrade: " + error.javaClass.simpleName)
                    warning = "旧设置暂时无法读取，原文件已保留。请在设置中核对连接与模型配置。"
                    null
                }
                if (saved != null) library.importLegacy(cipher, saved)
            }
            return Initialization(cipher, warning)
        }
    }

    override fun previewAudioHandle(legacyDraft: String): String = load().apiKey
    override fun load(): AppSettings = library.load(cipher)
    fun loadForUi(): String = library.loadForUi(cipher)
    fun pcProfileRevision(): Long = pcProfileRevision.get()

    private fun changedProfile(before: AppSettings?, after: JSONObject) {
        if (before == null || after.getString("pcHost") != before.pcHost ||
            after.getInt("pcPort") != before.pcPort || after.getString("pcUser") != before.pcUser) {
            pcProfileRevision.incrementAndGet()
            runCatching(onPcProfileChanged)
        }
    }

    fun save(settings: AppSettings, original: AppSettings) {
        library.save(cipher, settings, original)
        changedProfile(original, load().toJson())
    }
    fun update(transform: (AppSettings) -> AppSettings) { val original = load(); save(transform(original), original) }

    fun saveEdit(raw: String): String {
        var before: AppSettings? = null
        val result = try {
            before = load()
            library.saveEdit(cipher, raw)
        } catch (error: Exception) {
            SettingsSaveReceipt.capture { throw error }
        }
        val receipt = JSONObject(result)
        if (receipt.opt("ok") == true) changedProfile(before, receipt.getJSONObject("settings"))
        return result
    }

    fun modelSettingsConflict(raw: String): String = library.modelSettingsConflict(cipher, raw)

    internal fun loadMikaSettings(): String? = library.loadMikaDeviceSettings(cipher)

    internal fun saveMikaSettings(value: String?) = library.saveMikaDeviceSettings(cipher, value)
}
