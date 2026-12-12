package com.mindtravel.reduction.platform.android

import android.content.Context
import android.content.ContextWrapper
import android.content.pm.ApplicationInfo
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import com.mindtravel.reduction.platform.android.app.AndroidLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.platform.android.settings.data.SettingsRepository
import com.mindtravel.reduction.platform.android.settings.data.LegacyAndroidSettings
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

private const val DEVICE_SETTINGS = "settings.device.v1"

/** Run the real upgrade on Android KeyStore, AndroidX encrypted preferences and Android SQLite. */
@Suppress("DEPRECATION")
internal fun verifyAndroidSettingsMigration(context: Context): JSONObject {
    check(context.packageName == "com.mindtravel.deepseekassistant.debug") {
        "Use the debug APK installed in a test emulator"
    }
    val root = Files.createTempDirectory(context.cacheDir.toPath(), "settings-migration-").toFile()
    val results = JSONArray()
    try {
        for (scenario in listOf("encrypted", "plain", "keysets-only", "malformed")) {
            val name = if (scenario == "plain") LegacyAndroidSettings.PLAIN else LegacyAndroidSettings.ENCRYPTED
            val fixture = MigrationContext(context, File(root, scenario), name)
            try {
                val database = File(fixture.filesDir, "personal.sqlite3")
                val store = PersonalStore(AndroidLedger(database))
                val cardContent = "Card created before the settings upgrade"
                val cardId = CardRepository(store, fixture.cacheDir).create("Migration test", cardContent)
                val libraryId = store.libraryId
                val syncedName = "Synced name before the upgrade"
                store.transaction {
                    val preferences = preferences()
                    setPreferences(preferences.copy(portable = preferences.portable + ("assistant.name" to syncedName)))
                }
                val legacy = AppSettings(
                    apiKey = "synthetic-migration-key",
                    pcHost = "192.0.2.45",
                    pcPort = 2223,
                    pcUser = "migration-check",
                    assistantName = "Name from the old phone preferences"
                )
                val malformed = scenario == "malformed"
                val hasSavedSettings = scenario == "encrypted" || scenario == "plain"
                if (malformed) {
                    fixture.writeMalformedOriginal()
                } else {
                    val source = if (scenario == "plain") {
                        fixture.getSharedPreferences(name, Context.MODE_PRIVATE)
                    } else {
                        EncryptedSharedPreferences.create(
                            fixture,
                            name,
                            MasterKey.Builder(fixture).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
                            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
                        )
                    }
                    if (hasSavedSettings) check(source.edit().putString(LegacyAndroidSettings.SETTINGS, legacy.toJson().toString()).commit())
                    check(source.contains(LegacyAndroidSettings.SETTINGS) == hasSavedSettings)
                }
                val original = fixture.stageOriginal()
                if (scenario == "encrypted") {
                    val text = original.toString(Charsets.UTF_8)
                    check(legacy.apiKey !in text && LegacyAndroidSettings.SETTINGS !in text) { "Fixture should contain encrypted settings" }
                }
                val migrated = SettingsRepository(fixture, LibrarySettings(store))
                val loaded = migrated.load()
                check((migrated.upgradeWarning != null) == malformed)
                check(loaded.assistantName == syncedName) { "Migration changed an existing synced preference" }
                if (hasSavedSettings) {
                    check(loaded.apiKey == legacy.apiKey && loaded.pcHost == legacy.pcHost &&
                        loaded.pcPort == legacy.pcPort && loaded.pcUser == legacy.pcUser) {
                        "Migration failed to preserve old device settings"
                    }
                    val ciphertext = requireNotNull(store.transaction { meta(DEVICE_SETTINGS) })
                    check(legacy.apiKey !in ciphertext && legacy.apiKey !in store.preferences().portable.values)
                } else {
                    check(loaded.apiKey == AppSettings().apiKey)
                }

                val migratedRecord = store.transaction { meta(DEVICE_SETTINGS) }
                check((migratedRecord == null) == malformed) {
                    "A malformed source must remain pending and a valid source must finish migration"
                }
                val reopened = PersonalStore(AndroidLedger(database))
                val reloaded = SettingsRepository(fixture, LibrarySettings(reopened))
                check(reloaded.load() == loaded)
                check(reloaded.upgradeWarning == migrated.upgradeWarning)
                check(reopened.transaction { meta(DEVICE_SETTINGS) } == migratedRecord) {
                    "Second startup imported the old settings again"
                }
                if (!malformed) {
                    val edited = loaded.copy(pcHost = "198.51.100.45")
                    reloaded.save(edited, loaded)
                    val finalStore = PersonalStore(AndroidLedger(database))
                    check(SettingsRepository(fixture, LibrarySettings(finalStore)).load() == edited) {
                        "Startup overwrote a settings edit with the old preferences"
                    }
                }
                check(reopened.libraryId == libraryId && reopened.card(cardId)?.document == cardContent)
                fixture.verifyOriginal(original)
                results.put(JSONObject().put("name", scenario).put("status", "passed")
                    .put("deviceRecord", migratedRecord != null).put("upgradeWarning", reloaded.upgradeWarning != null))
            } finally {
                fixture.close()
            }
        }
    } finally {
        root.deleteRecursively()
    }
    return JSONObject().put("status", "passed").put("scenarios", results)
}

/** Android owns the actual test prefs. A byte-for-byte copy supplies their original path for detection. */
private class MigrationContext(private val host: Context, private val root: File, private val source: String) :
    ContextWrapper(host) {
    private val prefix = root.parentFile!!.name + "-" + root.name + "-"
    private val prefs = File(root, "shared_prefs").apply { check(mkdirs()) }
    private val sourcePath = File(host.applicationInfo.dataDir, "shared_prefs/${prefix}${source}.xml")
    private val stagedPath = File(prefs, "$source.xml")

    override fun getApplicationContext(): Context = this
    override fun getApplicationInfo(): ApplicationInfo =
        ApplicationInfo(host.applicationInfo).apply { dataDir = root.path }

    override fun getDataDir(): File = root
    override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
    override fun getCacheDir(): File = File(root, "cache").apply { mkdirs() }
    override fun getSharedPreferences(name: String, mode: Int) = host.getSharedPreferences(prefix + name, mode)

    fun writeMalformedOriginal() {
        sourcePath.parentFile!!.mkdirs()
        check(!sourcePath.exists())
        sourcePath.writeText("<map><string name=\"unclosed\"")
    }

    fun stageOriginal(): ByteArray {
        check(sourcePath.isFile) { "Android did not persist the legacy preferences fixture" }
        sourcePath.copyTo(stagedPath)
        return sourcePath.readBytes()
    }

    fun verifyOriginal(original: ByteArray) {
        check(sourcePath.readBytes().contentEquals(original) && stagedPath.readBytes().contentEquals(original)) {
            "Migration rewrote the original settings"
        }
    }

    fun close() {
        host.deleteSharedPreferences(prefix + LegacyAndroidSettings.ENCRYPTED)
        host.deleteSharedPreferences(prefix + LegacyAndroidSettings.PLAIN)
    }
}
