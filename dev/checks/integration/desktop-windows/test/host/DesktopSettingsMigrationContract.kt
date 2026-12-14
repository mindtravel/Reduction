package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import com.mindtravel.reduction.app.desktophost.host.DesktopSettingsKey
import com.mindtravel.reduction.app.desktophost.host.DesktopSettingsMigration

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.plugin.tool.support.writePrivateText
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyDesktopSettingsMigration(temp: File) {
    class Migration(name: String) {
        val root = File(temp, name).apply { check(mkdir()) }
        val data = File(root, "data").apply { check(mkdir()) }
        val config = File(root, "config").apply { check(mkdir()) }
        val journal = File(root, "recovery").apply { check(mkdir()) }
        val database = File(data, "personal.sqlite3")
        val legacy = File(config, "settings.json")
        val key = File(config, "settings-key.v1")
        val receipt = File(journal, "settings-conversion.json")
        val copies get() = File(JSONObject(File(journal, "personal-library.json").readText()).getString("copies"))
        val session = UUID.randomUUID().toString()
        fun store() = PersonalStore(JdbcLedger(database))
        fun library() = LibrarySettings(store())
        fun checkpoint(action: String) = com.mindtravel.reduction.app.desktophost.host.LibraryRecovery.main(arrayOf(action, database.path, journal.path, session))
        fun convert() = DesktopSettingsMigration.convert(config.toPath(), data.toPath(), journal.toPath())
        fun rollback() = DesktopSettingsMigration.rollback(config.toPath(), data.toPath(), journal.toPath())
        fun failure() = runCatching(::convert).isFailure
    }

    val defaults = AppSettings()
    val provider = ModelApi("https://fixture.invalid/v1", "legacy-model", "fixture-role-secret")
    val old = defaults.copy(apiKey = "fixture-device-secret", assistantName = "Local historical choice",
        pcHost = "past-endpoint", pcPort = 2222, pcUser = "past-account",
        agentDirectories = listOf(AgentDirectory("/fixture/project", WorkspacePermission.WRITE, projectId = "fixture")),
        roleModels = defaults.roleModels.copy(orchestrator = defaults.roleModels.orchestrator.copy(plugin = "deepseek",
            apis = defaults.roleModels.orchestrator.apis + ("deepseek" to provider)),
            worker = defaults.roleModels.worker.copy(plugin = "ext-legacy",
                apis = defaults.roleModels.worker.apis + ("ext-legacy" to provider))))
    val aliases = old.toJson()
        .put("opencodeSessionId", "legacy-session")
        .put("opencodeEnabled", true)
        .put("opencodeWriteEnabled", true)
    with(aliases.getJSONObject("roleModels")) {
        put("secretary", remove("assistant"))
        put("chief", remove("orchestrator"))
        put("staff", remove("worker"))
    }
    val raw = aliases.toString().toByteArray(Charsets.UTF_8)
    val good = Migration("settings-conversion")
    val prior = good.store()
    val preferred = "Library synchronized name"
    prior.transaction {
        setPreferences(preferences().copy(portable = mapOf("assistant.name" to preferred,
            "model.orchestrator.name.deepseek" to "replicated-model", "provider.public-card" to "block-private")))
    }
    val previousLibrary = prior.snapshot()
    good.legacy.writeBytes(raw)
    good.checkpoint("prepare")
    good.convert()
    check(good.legacy.readBytes().contentEquals(raw))
    check(good.receipt.isFile && good.key.isFile)
    val keyBefore = good.key.readBytes()
    val ciphertext = prior.transaction { meta("settings.device.v1") } ?: error("Missing converted settings")
    check(!ciphertext.contains("fixture-role-secret") && !ciphertext.contains("fixture-device-secret"))
    val matched = old.copy(assistantName = preferred, roleModels = old.roleModels.copy(orchestrator =
        old.roleModels.orchestrator.copy(apis = old.roleModels.orchestrator.apis + ("deepseek" to provider.copy(model = "replicated-model")))))
    fun cipher(path: File) = DesktopSettingsKey.read(path.toPath())
    check(good.library().load(cipher(good.key)) == matched)
    check(DesktopSettings(good.config, good.library()).load().orchestratorApi == matched.orchestratorApi)
    check(DesktopSettings(good.config, good.library()).load().workerApi == provider)
    check(good.library().selection("public-card") == "block-private")
    good.convert()
    check(good.key.readBytes().contentEquals(keyBefore) && prior.transaction { meta("settings.device.v1") } == ciphertext)
    check(runCatching(good::rollback).isFailure && good.key.isFile)
    good.checkpoint("restore")
    good.rollback()
    good.rollback()
    check(!good.key.exists() && good.legacy.readBytes().contentEquals(raw))
    check(good.store().snapshot() == previousLibrary && !good.library().hasDeviceSettings())
    val archive = good.copies.listFiles()?.single { it.name.startsWith("candidate-") && it.extension == "sqlite3" } ?: error("Missing candidate archive")
    val archiveKey = File(good.copies, good.key.name)
    check(archiveKey.readBytes().contentEquals(keyBefore))
    check(LibrarySettings(PersonalStore(JdbcLedger(archive))).load(cipher(archiveKey)) == matched)

    val rejected = Migration("settings-conversion-rejected")
    rejected.legacy.writeText(aliases.toString() + " fixture-invalid-secret")
    check(rejected.failure() && !rejected.database.exists() && !rejected.key.exists() && !rejected.receipt.exists())
    rejected.store()
    rejected.checkpoint("prepare")
    val unmodified = rejected.legacy.readBytes()
    check(rejected.failure() && !rejected.key.exists() && !rejected.receipt.exists())
    check(rejected.legacy.readBytes().contentEquals(unmodified) && !rejected.library().hasDeviceSettings())
    rejected.rollback()
    rejected.legacy.writeBytes(raw)
    rejected.convert()
    check(rejected.library().load(cipher(rejected.key)).orchestratorApi == provider)

    val writeFailure = Migration("settings-conversion-write-failure")
    val libraryBefore = writeFailure.store().snapshot()
    writeFailure.legacy.writeBytes(raw)
    val sql = JdbcLedger(writeFailure.database)
    sql.transaction {
        it.execute("CREATE TRIGGER fail_conversion BEFORE INSERT ON content_parts " +
            "WHEN NEW.kind='device' AND NEW.id='settings.device.v1' BEGIN SELECT RAISE(ABORT,'fixture write failure'); END")
    }
    writeFailure.checkpoint("prepare")
    check(writeFailure.failure())
    check(writeFailure.key.isFile && writeFailure.receipt.isFile)
    check(writeFailure.store().snapshot() == libraryBefore && !writeFailure.library().hasDeviceSettings())
    writeFailure.checkpoint("restore")
    writeFailure.rollback()
    check(!writeFailure.key.exists() && writeFailure.legacy.readBytes().contentEquals(raw))

    val preexisting = Migration("settings-conversion-existing-key")
    preexisting.store()
    preexisting.legacy.writeBytes(raw)
    writePrivateText(preexisting.key.toPath(), DesktopSettingsKey.generate())
    val existing = preexisting.key.readBytes()
    preexisting.checkpoint("prepare")
    preexisting.convert()
    preexisting.checkpoint("restore")
    preexisting.rollback()
    check(preexisting.key.readBytes().contentEquals(existing))
    check(preexisting.legacy.readBytes().contentEquals(raw))
    println("PASS explicit old settings conversion preserves portable preferences, credentials, retries and rollback")
}
