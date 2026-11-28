package com.mindtravel.reduction.feature.settings.data

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.mindtravel.reduction.core.Logs
import com.mindtravel.reduction.core.settings.*
import java.security.KeyStore
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class SettingsRepository(context: Context, private val library: LibrarySettings) : SettingsGateway {
    private val cipher: SettingsCipher
    val upgradeWarning: String?
    private val pcProfileRevision = AtomicLong()
    @Volatile var onPcProfileChanged: () -> Unit = {}

    init {
        val alias = "reduction-settings-v1"
        val keys = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!keys.containsAlias(alias)) {
            check(!library.hasDeviceSettings() && !library.hasMikaDeviceSettings()) { "本机设置密钥不可用" }
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
                init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
                generateKey()
            }
        }
        cipher = SettingsCipher(keys.getKey(alias, null) as SecretKey)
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
        upgradeWarning = warning
    }

    override fun load(): AppSettings = library.load(cipher)
    fun loadForUi(): String = load().toJson().toString()
    fun pcProfileRevision(): Long = pcProfileRevision.get()

    fun save(settings: AppSettings, original: AppSettings) {
        library.save(cipher, settings, original)
        if (settings.pcHost != original.pcHost || settings.pcPort != original.pcPort || settings.pcUser != original.pcUser) {
            pcProfileRevision.incrementAndGet()
            runCatching(onPcProfileChanged)
        }
    }
    fun update(transform: (AppSettings) -> AppSettings) { val original = load(); save(transform(original), original) }
    fun saveEdit(raw: String) { val original = load(); save(SettingsEdit.read(raw).resolve(original), original) }

    internal fun loadMikaSettings(): String? = library.loadMikaDeviceSettings(cipher)

    internal fun saveMikaSettings(value: String?) = library.saveMikaDeviceSettings(cipher, value)
}
