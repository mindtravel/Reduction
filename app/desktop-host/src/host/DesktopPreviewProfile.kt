package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopsuperagent.host.ProfileTemplate



import com.mindtravel.reduction.app.desktophost.main
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.cards.PERSONAL_LIBRARY_FILE
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import org.json.JSONObject
import org.sqlite.SQLiteConnection
import java.io.File
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.sql.DriverManager
import java.util.UUID

/** Builds a fresh local developer profile through the same card and settings APIs as the desktop. */
object DesktopPreviewProfile {
    private const val databaseName = PERSONAL_LIBRARY_FILE
    private const val receiptName = "preview-profile.json"

    @JvmStatic fun main(args: Array<String>) {
        if (args.contentEquals(arrayOf("--snapshot-version"))) {
            println("desktop-snapshot-v1")
            return
        }
        val desktopSnapshot = args.firstOrNull() == "--snapshot"
        val arguments = if (desktopSnapshot) args.drop(1) else args.toList()
        require(if (desktopSnapshot) arguments.size == 3 else arguments.size in setOf(1, 3)) {
            "Expected a preview profile path and optional source data and config paths."
        }
        val requested = Path.of(arguments.first()).toAbsolutePath().normalize()
        val parent = Files.createDirectories(requested.parent).toRealPath()
        val destination = parent.resolve(requested.fileName)
        val source = arguments.drop(1).takeIf { it.isNotEmpty() }?.map { Path.of(it).toRealPath() }
        source?.forEach {
            require(!destination.startsWith(it) && !it.startsWith(destination)) { "Source must be separate from the preview profile." }
        }
        FileChannel.open(parent.resolve("."+destination.fileName+".lock"), CREATE, WRITE).use { channel ->
            val lock = checkNotNull(channel.tryLock()) { "Preview profile creation is already in progress." }
            lock.use {
                check(Files.notExists(destination, NOFOLLOW_LINKS)) {
                    "Preview profile exists. Choose a new name to import again."
                }
                val stage = Files.createTempDirectory(parent, ".preview-stage-")
                try {
                    val data = Files.createDirectory(stage.resolve("data"))
                    val config = Files.createDirectory(stage.resolve("config"))
                    val target = openStore(data.resolve(databaseName))
                    val result = source?.let { importProfile(it[0], it[1], stage, target, config, desktopSnapshot) }
                        ?: initializeFromTemplate(target, config)
                    result.put("schema",1).put("profile",destination.fileName.toString()).put("status","ready")
                    Files.writeString(stage.resolve(receiptName), result.toString())
                    Files.move(stage, destination, ATOMIC_MOVE)
                    println(result.toString())
                } finally {
                    if (Files.exists(stage)) stage.toFile().deleteRecursively()
                }
            }
        }
    }

    private fun openStore(file: Path) = PersonalStore(JdbcLedger(file.toFile()))

    private fun snapshot(database: Path, copy: Path) {
        require(Files.isRegularFile(database)) { "Desktop personal library is missing." }
        val url = "jdbc:sqlite:" + database.toUri().toASCIIString() + "?mode=ro"
        (DriverManager.getConnection(url) as SQLiteConnection).use { source ->
            source.createStatement().use { it.execute("PRAGMA busy_timeout=5000") }
            check(source.database.backup("main",copy.toString(),null) == 0) { "Unable to create the desktop library snapshot." }
        }
        val snapshotUrl = "jdbc:sqlite:" + copy.toUri().toASCIIString() + "?mode=ro"
        DriverManager.getConnection(snapshotUrl).use { db ->
            fun number(sql: String) = db.createStatement().use { statement ->
                statement.executeQuery(sql).use { rows -> check(rows.next()); rows.getInt(1) }
            }
            check(number("PRAGMA user_version") == PersonalStore.CURRENT_SCHEMA_VERSION &&
                number("PRAGMA application_id") == 1347176770) { "Unsupported desktop personal library format." }
        }
    }

    private fun initializeFromTemplate(target: PersonalStore, config: Path): JSONObject {
        val directory = System.getenv("REDUCTION_PROFILE_TEMPLATE")?.takeIf(String::isNotBlank)?.let(::File)
            ?: File(ProfileTemplate.DIRECTORY)
        val template = ProfileTemplate.requireDirectory(directory.absoluteFile)
        val credential = ProfileTemplate.fromEnvironment()
        val settings = ProfileTemplate.settings(template, credential)
        DesktopSettingsKey.locked(config) { key ->
            writePrivateText(key, DesktopSettingsKey.generate())
            val cipher = DesktopSettingsKey.read(key)
            val destination = LibrarySettings(target)
            destination.save(cipher, settings, destination.load(cipher))
            check(destination.load(cipher) == settings) { "Preview settings failed to round-trip." }
            ProfileTemplate.materializeConfig(template, config.toFile(), credential) { value -> cipher.seal(value) }
        }
        return JSONObject().put("cards",0).put("attachments",0).put("trashedCards",0).put("settingsImported",true)
    }

    private fun importProfile(data: Path, config: Path, stage: Path, target: PersonalStore, previewConfig: Path,
                              desktopSnapshot: Boolean): JSONObject {
        val sourceCopy = Files.createDirectory(stage.resolve("source"))
        val database = sourceCopy.resolve(databaseName)
        snapshot(data.resolve(databaseName),database)
        val source = openStore(database)
        val sourceCipher = DesktopSettingsKey.read(config.resolve("settings-key.v1"))
        val importedSettings = LibrarySettings(source).load(sourceCipher)
        val previewBase = System.getenv("LOCALAPPDATA")?.let { Path.of(it,"ReductionDevPreview") }
        val managed = previewBase != null && Files.exists(previewBase) && Files.isSameFile(stage.parent, previewBase)
        require(!desktopSnapshot || managed) { "Desktop snapshots require a dedicated preview profile." }
        fun withoutCredential(profile: RoleModelProfile) =
            profile.copy(apis = profile.apis.mapValues { (_, api) -> api.copy(key = "") })
        val roleModels = importedSettings.roleModels
        val settings = importedSettings.copy(
            agentDirectories = if (managed) importedSettings.agentDirectories else emptyList(),
            opencodeSessionId = "", opencodeWriteEnabled = false, wakeWordEnabled = false,
            apiKey = if (desktopSnapshot) "" else importedSettings.apiKey,
            roleModels = if (desktopSnapshot) RoleModels(withoutCredential(roleModels.assistant),
                withoutCredential(roleModels.orchestrator), withoutCredential(roleModels.worker)) else roleModels
        )
        val cards = source.cards()
        val trash = source.trashedCards().map { it.card }
        val sources = (cards + trash).flatMap { it.attachments }.map { it.content }.distinct()
        val preferences = source.preferences()
        check(source.libraryId != target.libraryId)
        // Writes the staging attachment beside SQLite before the first row is put.
        target.writeTransaction {
            val attachment = stage.resolve("attachment.tmp")
            for (digest in sources) {
                Files.newOutputStream(attachment).use { source.copyOriginal(digest,it) }
                check(Files.newInputStream(attachment).use { putBlob(it) } == digest) { "Card attachment changed during import." }
            }
            Files.deleteIfExists(attachment)
            cards.forEach { put(it) }
            for (card in trash) {
                put(card)
                trashCard(card.id,card.lifecycleRevision(),UUID.randomUUID().toString())
            }
            setPreferences(preferences)
        }
        DesktopSettingsKey.locked(previewConfig) { key ->
            writePrivateText(key, DesktopSettingsKey.generate())
            val newCipher = DesktopSettingsKey.read(key)
            val destination = LibrarySettings(target)
            destination.save(newCipher,settings,destination.load(newCipher))
            check(destination.load(newCipher) == settings) { "Preview settings failed to round-trip." }
        }
        check(target.cards().toSet() == cards.toSet() && target.trashedCards().map { it.card }.toSet() == trash.toSet()) {
            "Preview cards failed to round-trip."
        }
        check(sourceCopy.toFile().deleteRecursively()) { "Unable to remove the temporary source snapshot." }
        return JSONObject().put("cards",cards.size).put("trashedCards",trash.size)
            .put("attachments",sources.size).put("settingsImported",true)
    }
}
