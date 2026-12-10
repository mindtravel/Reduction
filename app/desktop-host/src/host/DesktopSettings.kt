package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.plugin.standard.settings.SettingsEdit

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.KeyGenerator
import javax.crypto.spec.SecretKeySpec

internal fun environmentCredential(saved: AppSettings, key: String, variable: String = "DEEPSEEK_API_KEY"): AppSettings {
    fun role(value: RoleModelProfile): RoleModelProfile {
        if (key.isBlank()) return value
        var apis = value.apis
        for ((id, api) in value.apis) {
            if (api.key.isNotBlank()) continue
            val provider = ModelPlugins.profile(id)?.provider ?: continue
            if (provider.environmentCredential != variable) continue
            if (api.baseUrl.trimEnd('/') !in provider.officialBaseUrls) continue
            apis = apis + (id to api.copy(key = key))
        }
        return if (apis === value.apis) value else value.copy(apis = apis)
    }
    return saved.copy(apiKey = saved.apiKey.ifBlank { key },
        roleModels = saved.roleModels.let { RoleModels(role(it.assistant), role(it.orchestrator), role(it.worker)) })
}

/** Device metadata and shared model records use this host wrapping key; model sync reseals on the receiving host. */
class DesktopSettings(private val directory: File, private val library: LibrarySettings) : SettingsGateway {
    private val previewWorkspaces = DesktopPreviewWorkspaces.forConfig(directory)
    private val cipher: SettingsCipher
    companion object {
        fun openExisting(config: File, data: File): DesktopSettings {
            val database = File(data, PERSONAL_LIBRARY_FILE)
            require(database.isFile) { "个人库不存在" }
            return DesktopSettings(config, LibrarySettings(com.mindtravel.reduction.data.storage.library.PersonalStore(
                com.mindtravel.reduction.data.storage.JdbcLedger(database))))
        }
    }

    init {
        check(library.hasDeviceSettings() || !File(directory, "settings.json").exists()) {
            "检测到旧设置，请先显式转换；原文件未修改"
        }
        cipher = DesktopSettingsKey.locked(directory.toPath()) { key ->
            if (Files.notExists(key, NOFOLLOW_LINKS)) {
                check(!library.hasDeviceSettings() && !library.hasEncryptedModelSettings()) { "本机设置密钥不可用" }
                writePrivateText(key, DesktopSettingsKey.generate())
            }
            DesktopSettingsKey.read(key)
        }
        library.bindCipher(cipher)
        library.load(cipher)
    }

    private fun configuration(saved: AppSettings): AppSettings = (previewWorkspaces?.project(saved) ?: saved).copy(
        pcHost = DesktopDefaults.pcHost, pcUser = System.getProperty("user.name"), wakeWordEnabled = DesktopDefaults.wakeWordEnabled)

    private fun runtime(saved: AppSettings): AppSettings =
        configuration(environmentCredential(saved, System.getenv("DEEPSEEK_API_KEY").orEmpty()))

    private fun configurationJson(raw: String): String = org.json.JSONObject(raw)
        .put("pcHost", DesktopDefaults.pcHost).put("pcUser", System.getProperty("user.name")).put("wakeWordEnabled", DesktopDefaults.wakeWordEnabled).apply {
            previewWorkspaces?.let { preview ->
                val rows = getJSONArray("agentDirectories")
                for (i in 0 until rows.length()) rows.getJSONObject(i).apply {
                    put("path", preview.path(getString("path"), optString("projectId")))
                }
            }
        }.toString()

    override fun load(): AppSettings = runtime(library.load(cipher))
    fun loadForEdit(): AppSettings = configuration(library.load(cipher))
    fun loadForUi(): String = configurationJson(library.loadForUi(cipher))

    @JvmOverloads
    fun save(proposed: AppSettings, original: AppSettings, context: org.json.JSONObject? = null,
             beforeCommit: (AppSettings, AppSettings) -> Unit = { _, _ -> }): String {
        val stored = library.load(cipher)
        // Edits and their original values are compared with persisted configuration, never environment credentials.
        val resolved = SettingsEdit.between(original, proposed).resolve(configuration(stored))
        val persistent = resolved.copy(agentDirectories = previewWorkspaces?.persisted(resolved.agentDirectories, stored.agentDirectories) ?: resolved.agentDirectories,
            pcHost = stored.pcHost, pcUser = stored.pcUser,
            wakeWordEnabled = stored.wakeWordEnabled)
        val validate: (AppSettings) -> Unit = { actual -> beforeCommit(runtime(actual), previewWorkspaces?.project(actual) ?: actual) }
        return configurationJson(library.save(cipher, persistent, stored, context, validate))
    }

    fun modelSettingsConflict(raw: String): String {
        val result = org.json.JSONObject(library.modelSettingsConflict(cipher, raw))
        if (result.optBoolean("ok") && result.has("settings"))
            result.put("settings", org.json.JSONObject(configurationJson(result.getJSONObject("settings").toString())))
        return result.toString()
    }

}

object DesktopSettingsKey {
    private const val FILE = "settings-key.v1"
    private val prefix get() = DesktopRuntime.platform.account.settingsKeyPrefix

    fun <T> locked(directory: Path, action: (Path) -> T): T {
        Files.createDirectories(directory)
        val lock = directory.resolve("settings-key.lock")
        return FileChannel.open(lock, StandardOpenOption.CREATE, StandardOpenOption.WRITE, NOFOLLOW_LINKS).use { channel ->
            channel.lock().use { action(directory.resolve(FILE)) }
        }
    }

    fun generate(): String {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().encoded
        val encoded = Base64.getEncoder().encodeToString(key)
        return prefix + DesktopRuntime.platform.account.protectSettings(encoded, false)
    }

    fun read(key: Path): SettingsCipher {
        check(Files.isRegularFile(key, NOFOLLOW_LINKS)) { "本机设置密钥不可用" }
        val saved = Files.readString(key)
        require(saved.startsWith(prefix)) { "本机密钥格式与宿主不符" }
        val encoded = saved.removePrefix(prefix).let { DesktopRuntime.platform.account.protectSettings(it, true) }
        return SettingsCipher(SecretKeySpec(Base64.getDecoder().decode(encoded), "AES"))
    }

}
