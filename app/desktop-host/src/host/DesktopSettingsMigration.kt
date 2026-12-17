package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktophost.main
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.io.RetiredNames
import org.json.JSONObject
import org.json.JSONTokener
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardOpenOption.WRITE
import kotlin.system.exitProcess

/** Explicit installation operation. The running host never imports old settings. */
object DesktopSettingsMigration {
    /** The one file name the installer converts; the data-directory manifest names backups of it. */
    internal const val LEGACY_SETTINGS_FILE = "settings.json"
    private const val DATABASE = PERSONAL_LIBRARY_FILE
    private const val RECEIPT = "settings-conversion.json"
    private val digestPattern = Regex("[a-f0-9]{64}")

    @JvmStatic fun main(args: Array<String>) {
        try {
            require(args.size == 4)
            val config = Path.of(args[1])
            val data = Path.of(args[2])
            val journal = Path.of(args[3])
            require(listOf(config, data, journal).all { it.isAbsolute })
            when (args[0]) {
                "convert" -> convert(config, data, journal)
                "rollback" -> rollback(config, data, journal)
                else -> error("Unknown settings conversion operation")
            }
        } catch (_: Exception) {
            // JSON, SQLite and crypto errors can include input. Report only the phase.
            val message = if (args.firstOrNull() == "rollback") "旧设置迁移的密钥回退未完成，恢复记录已保留。"
                else "无法转换旧设置。需要有效的旧设置文件和当前版本个人库。原设置文件已保留。"
            System.err.println(message)
            exitProcess(1)
        }
    }

    internal fun convert(config: Path, data: Path, journal: Path) {
        if (Files.notExists(config.resolve(LEGACY_SETTINGS_FILE), NOFOLLOW_LINKS)) return
        val directory = config.toRealPath()
        val legacy = directory.resolve(LEGACY_SETTINGS_FILE)
        check(Files.isRegularFile(legacy, NOFOLLOW_LINKS))
        val database = data.resolve(DATABASE)
        val checkpoint = LibraryRecovery.settingsCheckpoint(database, journal)
        check(Files.notExists(checkpoint.resolve("restored.json"), NOFOLLOW_LINKS)) { "The activation was already rolled back" }
        val library = library(database)
        val receipt = journal.resolve(RECEIPT)
        DesktopSettingsKey.locked(directory) { key ->
            val prior = readReceipt(receipt, directory, checkpoint)
            val keyExists = !Files.notExists(key, NOFOLLOW_LINKS)
            if (prior != null && keyExists) check(readKeySha(key) == prior.sha256)
            if (library.hasDeviceSettings()) {
                library.load(DesktopSettingsKey.read(key))
                return@locked
            }
            val original = Files.readAllBytes(legacy)
            val settings = parseLegacy(original)
            if (!keyExists) {
                check(prior == null || prior.created) { "The previous settings key is missing" }
                val saved = DesktopSettingsKey.generate()
                // Record ownership before publishing the key or editing the database.
                saveReceipt(receipt, directory, checkpoint, KeyReceipt(true, com.mindtravel.reduction.runtime.api.materials.BlobHash.of(saved.toByteArray()).value))
                writeDurable(key, saved)
            } else if (prior == null) {
                saveReceipt(receipt, directory, checkpoint, KeyReceipt(false, readKeySha(key)))
            }
            val cipher = DesktopSettingsKey.read(key)
            check(Files.isRegularFile(legacy, NOFOLLOW_LINKS) && original.contentEquals(Files.readAllBytes(legacy))) {
                "Legacy settings changed during conversion"
            }
            library.importLegacy(cipher, settings)
            library.load(cipher)
        }
    }

    internal fun rollback(config: Path, data: Path, journal: Path) {
        val receipt = journal.resolve(RECEIPT)
        if (Files.notExists(receipt, NOFOLLOW_LINKS)) return
        val directory = config.toRealPath()
        val database = data.resolve(DATABASE)
        val checkpoint = LibraryRecovery.settingsCheckpoint(database, journal)
        val record = checkNotNull(readReceipt(receipt, directory, checkpoint))
        if (!record.created) return
        val library = library(database)
        DesktopSettingsKey.locked(directory) { key ->
            check(!library.hasDeviceSettings()) { "The previous settings database was not restored" }
            val archiveKey = checkpoint.resolve(key.fileName)
            val archivedDatabase = Files.newDirectoryStream(checkpoint, "candidate-*.sqlite3").use { it.iterator().hasNext() }
            if (Files.notExists(key, NOFOLLOW_LINKS)) {
                if (archivedDatabase) check(readKeySha(archiveKey) == record.sha256)
                return@locked
            }
            check(readKeySha(key) == record.sha256) { "The converted settings key changed" }
            if (archivedDatabase) {
                if (Files.notExists(archiveKey, NOFOLLOW_LINKS)) writeDurable(archiveKey, Files.readString(key))
                check(readKeySha(archiveKey) == record.sha256)
            }
            Files.delete(key)
        }
    }

    private fun library(database: Path) = LibrarySettings(PersonalStore(JdbcLedger(database.toFile())))

    private fun parseLegacy(bytes: ByteArray): AppSettings {
        val contents = Charsets.UTF_8.newDecoder().decode(java.nio.ByteBuffer.wrap(bytes)).toString().removePrefix("\uFEFF")
        require('\u0000' !in contents)
        val reader = JSONTokener(contents)
        val root = reader.nextValue() as JSONObject
        require(reader.nextClean() == '\u0000')
        // The old reader supported these aliases. Never choose between two present profiles.
        val roles = root.getJSONObject("roleModels")
        val retired = RetiredNames.of("role")
        fun retiredNamesFor(current: String) = retired.filterValues { it == current }.keys
        renameLegacyRole(roles, "assistant", setOf("assistant", "secretary"))
        renameLegacyRole(roles, "orchestrator", setOf("orchestrator") + retiredNamesFor("orchestrator"))
        renameLegacyRole(roles, "worker", setOf("worker", "subAgent") + retiredNamesFor("worker"))
        AgentDirectory.migrateLegacyRows(root)
        return AppSettings.fromJson(root.toString())
    }

    private fun renameLegacyRole(roles: JSONObject, current: String, supported: Set<String>) {
        val name = supported.filter(roles::has).single()
        if (name != current) roles.put(current, roles.remove(name))
    }

    private data class KeyReceipt(val created: Boolean, val sha256: String)

    private fun readReceipt(path: Path, config: Path, checkpoint: Path): KeyReceipt? {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
        val raw = JSONObject(Files.readString(path))
        check(raw.getInt("schema") == 1 && raw.getString("config") == config.toString() &&
            raw.getString("checkpoint") == checkpoint.toString())
        val digest = raw.getString("keySha256")
        check(digestPattern.matches(digest))
        return KeyReceipt(raw.get("created") as Boolean, digest)
    }

    private fun saveReceipt(path: Path, config: Path, checkpoint: Path, record: KeyReceipt) = writeDurable(path,
        JSONObject().put("schema",1).put("config",config.toString()).put("checkpoint",checkpoint.toString())
            .put("created",record.created).put("keySha256",record.sha256).toString())

    private fun readKeySha(path: Path): String {
        check(Files.isRegularFile(path, NOFOLLOW_LINKS))
        return com.mindtravel.reduction.runtime.api.materials.BlobHash.of(Files.readAllBytes(path)).value
    }

    private fun writeDurable(path: Path, value: String) {
        writePrivateText(path, value)
        FileChannel.open(path, WRITE, NOFOLLOW_LINKS).use { it.force(true) }
    }
}
