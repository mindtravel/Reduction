package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.settings.*
import com.mindtravel.reduction.desktop.integrations.writePrivateText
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

/** Device metadata and shared model records use this host wrapping key; model sync reseals on the receiving host. */
class DesktopSettings(private val directory: File, private val library: LibrarySettings) : SettingsGateway {
    private val cipher: SettingsCipher

    companion object {
        fun openExisting(config: File, data: File): DesktopSettings {
            val database = File(data, "personal.sqlite3")
            require(database.isFile) { "个人库不存在" }
            return DesktopSettings(config, LibrarySettings(com.mindtravel.reduction.personal.PersonalStore(
                com.mindtravel.reduction.core.journal.JdbcLedger(database))))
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

    private fun runtime(saved: AppSettings): AppSettings {
        val key = System.getenv("DEEPSEEK_API_KEY").orEmpty()
        fun role(value: RoleModelProfile): RoleModelProfile {
            val api = value.apis["deepseek"] ?: return value
            return if (api.key.isNotBlank() || api.baseUrl != "https://api.deepseek.com" || key.isBlank()) value
            else value.copy(apis = value.apis + ("deepseek" to api.copy(key = key)))
        }
        return saved.copy(apiKey = saved.apiKey.ifBlank { key },
            roleModels = saved.roleModels.let { RoleModels(role(it.assistant), role(it.chief), role(it.staff)) },
            pcHost = "localhost", pcUser = System.getProperty("user.name"), wakeWordEnabled = false)
    }

    private fun configuration(saved: AppSettings): AppSettings = saved.copy(
        pcHost = "localhost", pcUser = System.getProperty("user.name"), wakeWordEnabled = false)

    private fun configurationJson(raw: String): String = org.json.JSONObject(raw)
        .put("pcHost", "localhost").put("pcUser", System.getProperty("user.name")).put("wakeWordEnabled", false).toString()

    override fun load(): AppSettings = runtime(library.load(cipher))
    fun loadForEdit(): AppSettings = configuration(library.load(cipher))
    fun loadForUi(): String = configurationJson(library.loadForUi(cipher))

    @JvmOverloads
    fun save(proposed: AppSettings, original: AppSettings, context: org.json.JSONObject? = null,
             beforeCommit: (AppSettings, AppSettings) -> Unit = { _, _ -> }): String {
        val stored = library.load(cipher)
        // Edits and their original values are compared with persisted configuration, never environment credentials.
        val resolved = SettingsEdit.between(original, proposed).resolve(configuration(stored))
        val persistent = resolved.copy(pcHost = stored.pcHost, pcUser = stored.pcUser,
            wakeWordEnabled = stored.wakeWordEnabled)
        val validate: (AppSettings) -> Unit = { actual -> beforeCommit(runtime(actual), actual) }
        return configurationJson(library.save(cipher, persistent, stored, context, validate))
    }

    fun modelSettingsConflict(raw: String): String {
        val result = org.json.JSONObject(library.modelSettingsConflict(cipher, raw))
        if (result.optBoolean("ok") && result.has("settings"))
            result.put("settings", org.json.JSONObject(configurationJson(result.getJSONObject("settings").toString())))
        return result.toString()
    }

}

internal object DesktopSettingsKey {
    private const val FILE = "settings-key.v1"
    private val prefix get() = if (DesktopRuntime.windows) "dpapi:" else "private:"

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
        return prefix + if (DesktopRuntime.windows) protect(encoded, false) else encoded
    }

    fun read(key: Path): SettingsCipher {
        check(Files.isRegularFile(key, NOFOLLOW_LINKS)) { "本机设置密钥不可用" }
        val saved = Files.readString(key)
        require(saved.startsWith(prefix)) { "本机密钥格式与宿主不符" }
        val encoded = saved.removePrefix(prefix).let { if (DesktopRuntime.windows) protect(it, true) else it }
        return SettingsCipher(SecretKeySpec(Base64.getDecoder().decode(encoded), "AES"))
    }

    private fun protect(value: String, decrypt: Boolean): String {
        val operation = if (decrypt) "Unprotect" else "Protect"
        val script = "Add-Type -AssemblyName System.Security; " +
            "[Convert]::ToBase64String([Security.Cryptography.ProtectedData]::$operation(" +
            "[Convert]::FromBase64String([Console]::In.ReadToEnd().Trim())," +
            "[Text.Encoding]::UTF8.GetBytes('Reduction settings v1'),[Security.Cryptography.DataProtectionScope]::CurrentUser))"
        val process = ProcessBuilder(DesktopRuntime.powershell.path, "-NoProfile", "-NonInteractive", "-Command", script).start()
        try {
            process.outputStream.bufferedWriter().use { it.write(value) }
            check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { "系统密钥保护不可用" }
            return process.inputStream.bufferedReader().use { it.readText().trim() }.also { require(it.isNotEmpty()) }
        } finally { if (process.isAlive) process.destroyForcibly() }
    }
}
