package com.mindtravel.reduction.checks.application.core.settings

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.plugin.standard.settings.SettingsEdit

import com.mindtravel.reduction.runtime.api.prompt.PromptLibrary
import com.mindtravel.reduction.runtime.api.prompt.PromptVersion

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.permissions.AgentDirectory

import com.mindtravel.reduction.data.sync.PersonalBaseline
import com.mindtravel.reduction.data.sync.PersonalMerge
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.checks.application.testLibrary
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import com.mindtravel.reduction.data.storage.library.PersonalStore
import javax.crypto.spec.SecretKeySpec
import java.io.File
import java.util.Base64
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LibrarySettingsTest {
    @get:Rule val temp = TemporaryFolder()
    private fun cipher(salt: Int = 0) = SettingsCipher(SecretKeySpec(ByteArray(32) { (it + salt).toByte() }, "AES"))

    /** Count complete shared-model reads, not chunks, device settings or cipher rebind challenges. */
    private class ModelRecordMeter(private val database: LedgerConnection) : LedgerConnection {
        var reads = 0
        override fun <T> transaction(work: (LedgerSql) -> T): T = database.transaction { db ->
            work(object : LedgerSql by db {
                override fun rows(sql: String, vararg values: String) = super<LedgerSql>.rows(sql, *values)
                override fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit) {
                    if (sql.trimStart().startsWith("SELECT", ignoreCase = true) &&
                        sql.contains("content_parts", ignoreCase = true) &&
                        "settings.shared-models.v1" in values) reads++
                    db.scan(sql, *values, visit = visit)
                }
            })
        }
    }

    private fun modelChoices(base: AppSettings, suffix: String): AppSettings {
        fun role(name: String, current: RoleModelProfile) = current.copy(plugin = "deepseek", apis = current.apis +
            ("deepseek" to ModelApi("https://$name.invalid/v1", "$name-$suffix", "fixture-$name-$suffix")))
        return base.copy(roleModels = RoleModels(role("assistant", base.roleModels.assistant),
            role("orchestrator", base.roleModels.orchestrator), role("worker", base.roleModels.worker)))
    }

    private fun assertUiModels(ui: JSONObject, expected: AppSettings, revisions: Map<String, String>) {
        assertTrue(expected.roleModels.toJson().similar(ui.getJSONObject("roleModels")))
        for (role in listOf("assistant", "orchestrator", "worker")) {
            val status = ui.getJSONObject("modelSettings").getJSONObject("roles").getJSONObject(role)
            assertTrue(status.getBoolean("configured"))
            assertEquals(revisions.getValue(role), status.getString("revision"))
            assertEquals(revisions.getValue(role), ui.getJSONObject("settingsContext")
                .getJSONObject("roleRevisions").getString(role))
        }
    }

    @Test fun oneUiReadLoadsOneSharedModelRecordForAllRolesAndRevisions() {
        val meter = ModelRecordMeter(JdbcLedger(File(temp.newFolder(), "personal.sqlite3")))
        val store = PersonalStore(meter)
        val settings = LibrarySettings(store)
        val key = cipher()
        val original = settings.load(key)
        val saved = modelChoices(original, "single-read")
        settings.save(key, saved, original)
        val revisions = store.transaction {
            listOf("assistant", "orchestrator", "worker").associateWith { modelSettings.status(it).revision }
        }
        meter.reads = 0
        store.transaction { meta("settings.device.v1") }
        assertEquals("Device records are outside the shared-model read counter", 0, meter.reads)
        val before = store.transaction { meta("settings.shared-models.v1") }
        assertEquals("One explicit shared-record read calibrates the counter", 1, meter.reads)
        meter.reads = 0

        val ui = JSONObject(settings.loadForUi(key))
        val observedReads = meter.reads

        assertUiModels(ui, saved, revisions)
        assertEquals(store.libraryId.value, ui.getJSONObject("settingsContext").getString("libraryId"))
        assertEquals(before, store.transaction { meta("settings.shared-models.v1") })
        assertEquals("One UI read must load the shared model record once for all role values and revisions",
            1, observedReads)
    }

    @Test fun uiModelReadsObserveSameTransactionWritesAndLaterTransactionChanges() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val initial = settings.load(key)
        val saved = modelChoices(initial, "before")
        settings.save(key, saved, initial)
        val edited = modelChoices(saved, "after")
        store.transaction {
            val before = JSONObject(settings.loadForUi(key)).getJSONObject("settingsContext").getJSONObject("roleRevisions")
            modelSettings.write("assistant", edited.roleModels.assistant.toJson())
            val after = JSONObject(settings.loadForUi(key))
            val revisions = listOf("assistant", "orchestrator", "worker").associateWith { modelSettings.status(it).revision }
            assertUiModels(after, saved.copy(roleModels = saved.roleModels.copy(assistant = edited.roleModels.assistant)), revisions)
            assertNotEquals(before.getString("assistant"), revisions.getValue("assistant"))
            assertEquals(before.getString("orchestrator"), revisions.getValue("orchestrator"))
            assertEquals(before.getString("worker"), revisions.getValue("worker"))
        }
        store.transaction { modelSettings.write("orchestrator", edited.roleModels.orchestrator.toJson()) }
        val expected = saved.copy(roleModels = saved.roleModels.copy(
            assistant = edited.roleModels.assistant, orchestrator = edited.roleModels.orchestrator))
        val revisions = store.transaction {
            listOf("assistant", "orchestrator", "worker").associateWith { modelSettings.status(it).revision }
        }
        assertUiModels(JSONObject(settings.loadForUi(key)), expected, revisions)
    }

    @Test fun uiModelReadsStayWithTheirLibraryAndForeignFormCannotSave() {
        val firstStore = testLibrary(temp.newFolder())
        val secondStore = testLibrary(temp.newFolder())
        val first = LibrarySettings(firstStore)
        val second = LibrarySettings(secondStore)
        val key = cipher()
        val firstOriginal = first.load(key)
        val secondOriginal = second.load(key)
        val a = modelChoices(firstOriginal, "library-a")
        val b = modelChoices(secondOriginal, "library-b")
        first.save(key, a, firstOriginal)
        second.save(key, b, secondOriginal)
        val firstUi = JSONObject(first.loadForUi(key))
        val secondUi = JSONObject(second.loadForUi(key))
        assertTrue(a.roleModels.toJson().similar(firstUi.getJSONObject("roleModels")))
        assertTrue(b.roleModels.toJson().similar(secondUi.getJSONObject("roleModels")))
        assertEquals(secondStore.libraryId.value, secondUi.getJSONObject("settingsContext").getString("libraryId"))
        val before = secondStore.transaction { meta("settings.shared-models.v1") }
        assertThrows(SettingsEdit.WrongLibrary::class.java) {
            second.save(key, modelChoices(b, "foreign-edit"), b, firstUi.getJSONObject("settingsContext"))
        }
        assertEquals(before, secondStore.transaction { meta("settings.shared-models.v1") })
        assertEquals(b, second.load(key))
        assertTrue(a.roleModels.toJson().similar(JSONObject(first.loadForUi(key)).getJSONObject("roleModels")))
    }

    @Test fun pairedPreferencesKeepLocalCredentialsBindingsAndBothOfflinePromptVersions() {
        val phone = testLibrary(temp.newFolder())
        val pc = testLibrary(temp.newFolder())
        val a = LibrarySettings(phone)
        val b = LibrarySettings(pc)
        val common = PersonalBaseline.from(pc.snapshot())
        val original = AppSettings()
        fun choice(name: String, endpoint: String, key: String, prompt: String): AppSettings {
            val role = original.roleModels.assistant
            return original.copy(assistantName=name, pcHost="private-host", agentDirectories=listOf(AgentDirectory("/local-binding", WorkspacePermission.WRITE)),
                apiKey=key, roleModels=original.roleModels.copy(assistant=role.copy(plugin="deepseek", apis=role.apis +
                    ("deepseek" to ModelApi(endpoint, "preferred-model", key)))),
                promptLibrary=PromptLibrary(listOf(PromptVersion("v1","preferred-model",prompt)),"v1"))
        }
        val fromPhone = choice("助手","https://phone.invalid/v1","phone-secret","手机稿")
        val fromPc = choice("助手","https://pc.invalid/v1","pc-secret","电脑稿")
        val phoneCipher = cipher()
        val pcCipher = cipher(17)
        a.save(phoneCipher,fromPhone,a.load(phoneCipher))
        b.save(pcCipher,fromPc,b.load(pcCipher))
        val mika = JSONObject().put("token", "mika-network-token").put("enabled", true).toString()
        a.saveMikaDeviceSettings(phoneCipher, mika)
        val mikaCiphertext = requireNotNull(phone.transaction { meta("settings.device.mika.v1") })
        assertFalse(mikaCiphertext.contains("mika-network-token"))
        assertThrows(Exception::class.java) { a.loadMikaDeviceSettings(pcCipher) }
        a.select("public-card","block-private")
        val wire = PersonalWire.encode(phone.snapshot())
        for (secret in listOf("phone-secret","phone.invalid","private-host","local-binding","mika-network-token",mikaCiphertext)) {
            assertFalse(wire.toString().contains(secret))
        }
        val merged = PersonalMerge.merge(common, pc.snapshot(), PersonalWire.decode(wire).copy(libraryId=pc.libraryId))
        pc.transaction { replace(merged) }
        phone.transaction { replace(merged.copy(libraryId=phone.libraryId)) }
        assertEquals(mika, a.loadMikaDeviceSettings(phoneCipher))
        assertFalse(b.hasMikaDeviceSettings())
        a.saveMikaDeviceSettings(phoneCipher, null)
        assertNull(a.loadMikaDeviceSettings(phoneCipher))
        for ((store, local, key) in listOf(Triple(a,fromPhone,phoneCipher), Triple(b,fromPc,pcCipher))) {
            val restored = store.load(key)
            assertEquals(local.assistantApi, restored.assistantApi)
            assertEquals(setOf("手机稿","电脑稿"), restored.promptLibrary.versions.map { it.text }.toSet())
            assertEquals(2, restored.promptLibrary.versions.map { it.id }.distinct().size)
            assertEquals("block-private", store.selection("public-card"))
        }
        assertEquals(merged.preferences,PersonalMerge.merge(PersonalBaseline.from(merged),merged,merged).preferences)
    }

    @Test fun staleFormPreservesIncomingChoicesAndDoesNotRestoreRevokedGrants() {
        val original = AppSettings(agentDirectories=listOf(AgentDirectory("/old", WorkspacePermission.WRITE)))
        val current = original.copy(agentDirectories=emptyList(),assistantName="从手机同步")
        val proposed = original.copy(wakePhrase="hello")
        val readOnly = org.json.JSONObject().put("roles", org.json.JSONObject().put("orchestrator", "untrusted"))
        val proposedForm = proposed.toJson().put("pairedApi", readOnly)
        assertThrows(IllegalArgumentException::class.java) { SettingsEdit.read(proposedForm.toString()) }
        val raw = org.json.JSONObject().put("original",original.toJson().put("pairedApi", readOnly).put("settingsContext", JSONObject().put("libraryId", "fixture").put("roleRevisions", JSONObject().put("assistant","a").put("orchestrator","c").put("worker","s")))).put("settings",proposedForm).toString()
        assertEquals(current.copy(wakePhrase="hello"), SettingsEdit.read(raw).resolve(current))
    }

    @Test fun staleSavePreservesAnUnrelatedSyncedPreferenceAndRevokedLocalGrant() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val initial = settings.load(key)
        val original = initial.copy(agentDirectories=listOf(AgentDirectory("/granted", WorkspacePermission.WRITE)))
        settings.save(key,original,initial)
        settings.save(key,original.copy(agentDirectories=emptyList()),original)
        store.transaction { setPreferences(preferences().copy(portable=preferences().portable + ("assistant.name" to "remote-name"))) }
        settings.save(key,original.copy(wakePhrase="explicit-edit"),original)
        val result = settings.load(key)
        assertEquals("remote-name",result.assistantName)
        assertEquals("explicit-edit",result.wakePhrase)
        assertTrue(result.agentDirectories.isEmpty())
    }

    @Test fun legacyBooleanDirectoryGrantIsRewrittenOnceToTheThreeTierValue() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val initial = settings.load(key)
        settings.save(key, initial, initial)
        val legacy = JSONObject(key.open(store.transaction { meta("settings.device.v1")!! })).apply {
            put("agentDirectories", org.json.JSONArray().put(org.json.JSONObject()
                .put("path", "/legacy-write").put("writable", true).put("projectId", "legacy-write"))
                .put(org.json.JSONObject()
                    .put("path", "/legacy-read").put("writable", false).put("projectId", "legacy-read")))
        }
        store.transaction { setMeta("settings.device.v1", key.seal(legacy.toString())) }
        val loaded = settings.load(key)
        assertEquals(listOf(
            AgentDirectory("/legacy-write", WorkspacePermission.WRITE, protectGit = true, projectId = "legacy-write"),
            AgentDirectory("/legacy-read", WorkspacePermission.READ, protectGit = true, projectId = "legacy-read")),
            loaded.agentDirectories)
        val persisted = store.transaction { org.json.JSONObject(key.open(meta("settings.device.v1")!!)) }
        val rows = persisted.getJSONArray("agentDirectories")
        assertEquals("write", rows.getJSONObject(0).getString("access"))
        assertEquals("read", rows.getJSONObject(1).getString("access"))
        assertFalse(rows.getJSONObject(0).has("writable"))
        assertFalse(rows.getJSONObject(1).has("writable"))
    }

    @Test fun conflictingProviderEditCannotMixCredentialsFromAnotherEndpoint() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val initial = settings.load(key)
        fun api(base: AppSettings, endpoint: String, model: String) = base.copy(roleModels=base.roleModels.copy(
            assistant=base.roleModels.assistant.copy(plugin="deepseek",apis=base.roleModels.assistant.apis +
                ("deepseek" to ModelApi(endpoint,model,"local-secret")))))
        val original = api(initial,"https://first.invalid/v1","first-model")
        settings.save(key,original,initial)
        val other = api(original,"https://second.invalid/v1","first-model")
        settings.save(key,other,original)
        val snapshot = store.snapshot()
        val ciphertext = store.transaction { meta("settings.device.v1") }
        assertThrows(IllegalStateException::class.java) {
            settings.save(key,api(original,"https://first.invalid/v1","stale-model"),original)
        }
        assertEquals(other,settings.load(key))
        assertEquals(snapshot,store.snapshot())
        assertEquals(ciphertext,store.transaction { meta("settings.device.v1") })
    }

    @Test fun deviceWriteFailureRollsBackThePortableAndLocalSettingsTogether() {
        val directory = temp.newFolder()
        val store = testLibrary(directory)
        val settings = LibrarySettings(store)
        val key = cipher()
        val original = settings.load(key).copy(assistantName="before",pcHost="old-host",apiKey="old-secret")
        settings.save(key,original,settings.load(key))
        val before = store.snapshot()
        val ciphertext = store.transaction { meta("settings.device.v1") }
        val sql = JdbcLedger(File(directory,"personal.sqlite3"))
        sql.transaction { it.execute("CREATE TRIGGER fail_device BEFORE INSERT ON content_parts " +
            "WHEN NEW.kind='device' AND NEW.id='settings.device.v1' BEGIN SELECT RAISE(ABORT,'device write failed'); END") }
        val proposed = original.copy(assistantName="after",pcHost="new-host",apiKey="new-secret")
        try {
            assertThrows(Exception::class.java) { settings.save(key,proposed,original) }
            assertEquals(before,store.snapshot())
            assertEquals(ciphertext,store.transaction { meta("settings.device.v1") })
            assertEquals(original,settings.load(key))
        } finally { sql.transaction { it.execute("DROP TRIGGER fail_device") } }
        settings.save(key,proposed,original)
        assertEquals(proposed,settings.load(key))
    }

    @Test fun damagedOrWrongKeyCiphertextNeverBecomesDefaultSettings() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val original = settings.load(key)
        val saved = original.copy(assistantName="stored name",apiKey="secret")
        settings.save(key,saved,original)
        val portable = store.preferences()
        val encrypted = requireNotNull(store.transaction { meta("settings.device.v1") })
        assertThrows(Exception::class.java) { settings.load(cipher(1)) }
        val bytes = Base64.getDecoder().decode(encrypted)
        bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte()
        val damaged = Base64.getEncoder().encodeToString(bytes)
        store.transaction { setMeta("settings.device.v1",damaged) }
        assertThrows(Exception::class.java) { settings.load(key) }
        assertThrows(Exception::class.java) { settings.save(key,saved.copy(assistantName="overwrite"),saved) }
        assertEquals(damaged,store.transaction { meta("settings.device.v1") })
        assertEquals(portable,store.preferences())
    }

    @Test fun portableFieldsHaveNoDuplicateInTheEncryptedDeviceRecord() {
        val directory = temp.newFolder()
        val store = testLibrary(directory)
        val settings = LibrarySettings(store)
        val key = cipher()
        val original = settings.load(key)
        val role = original.roleModels.assistant
        val saved = original.copy(assistantName="portable-name",wakePhrase="portable-wake",apiKey="device-secret",pcHost="device-host",
            voice=if (original.voice == "tide") "stella" else "tide", autoSpeak=!original.autoSpeak,
            promptLibrary=PromptLibrary(listOf(PromptVersion("portable-version","portable-prompt-model","portable-prompt-body")),"portable-version"),
            roleModels=original.roleModels.copy(assistant=role.copy(plugin="deepseek",apis=role.apis +
                ("deepseek" to ModelApi("https://device.invalid/v1","portable-model","role-secret")))))
        settings.save(key,saved,original)
        val encrypted = requireNotNull(store.transaction { meta("settings.device.v1") })
        assertFalse(encrypted.contains("device-secret"))
        val device = JSONObject(key.open(encrypted))
        for (field in listOf("assistantName","wakePhrase","voice","autoSpeak","promptLibrary")) assertFalse(device.has(field))
        assertFalse(device.has("roleModels"))
        val wire = PersonalWire.encode(store.snapshot()).toString()
        for (secret in listOf("device-secret","role-secret","device-host","device.invalid","settings.device.v1",encrypted))
            assertFalse(secret,wire.contains(secret))
        assertFalse(wire.contains("portable-model"))
        assertEquals(saved,settings.load(key))
        assertEquals(saved, LibrarySettings(testLibrary(directory)).load(key))

        val otherStore = testLibrary(temp.newFolder())
        val other = LibrarySettings(otherStore)
        val otherKey = cipher(17)
        val otherInitial = other.load(otherKey)
        val local = otherInitial.copy(apiKey="other-device-secret", pcHost="other-device-host")
        other.save(otherKey, local, otherInitial)
        val baseline = PersonalBaseline.from(otherStore.snapshot())
        // The sending desktop owns the selected prompt; ordinary portable fields still use their baseline.
        val merged = PersonalMerge.merge(baseline, otherStore.snapshot(),
            PersonalWire.decode(JSONObject(wire)).copy(libraryId=otherStore.libraryId), otherIsPromptAuthority=true)
        otherStore.transaction { replace(merged) }
        val received = other.load(otherKey)
        assertEquals(saved.assistantName, received.assistantName)
        assertEquals(saved.wakePhrase, received.wakePhrase)
        assertEquals(saved.voice, received.voice)
        assertEquals(saved.autoSpeak, received.autoSpeak)
        assertEquals(saved.promptLibrary, received.promptLibrary)
        assertEquals(local.apiKey, received.apiKey)
        assertEquals(local.pcHost, received.pcHost)
        assertEquals(local.roleModels, received.roleModels)
    }

    @Test fun libraryCatalogRetainsTheVerifiedVersionOnConflictOrDowngrade() {
        val library = LibrarySettings(testLibrary(temp.newFolder()))
        fun manifest(version: Int, prefix: String) = org.json.JSONObject()
            .put("apiVersion", 1).put("id", "ext-catalog-test").put("kind", "tool")
            .put("version", version).put("name", "Catalog fixture").put("description", "Text test")
            .put("provider", org.json.JSONObject().put("tool", "ext_catalog_test").put("before", prefix).put("after", "]"))
        val verified = manifest(2, "[")
        library.rememberPackage(verified)
        library.rememberPackage(manifest(2, "["))
        library.rememberPackage(manifest(1, "old"))
        assertThrows(IllegalArgumentException::class.java) { library.rememberPackage(manifest(2, "other")) }
        assertEquals(CapabilityPackages.digest(verified), CapabilityPackages.digest(library.sharedPackages().single()))
        library.forgetPackage("ext-catalog-test")
        assertTrue(library.sharedPackages().isEmpty())
    }
    @Test fun legacy151DeviceRecordLoadsWithoutRewritingAndSavesCurrentFormat() {
        val directory = temp.newFolder()
        val store = testLibrary(directory)
        val settings = LibrarySettings(store)
        val key = cipher()
        val original = settings.load(key)
        val saved = original.copy(
            assistantName = "saved assistant", wakePhrase = "saved wake", apiKey = "api-151-secret",
            pcHost = "phone-151.invalid", pcPort = 2207, pcUser = "saved-user",
            agentDirectories = listOf(AgentDirectory("/granted-151", WorkspacePermission.READ, projectId = "kept-project")),
            roleModels = original.roleModels.copy(assistant = original.roleModels.assistant.copy(plugin = "deepseek",
                apis = original.roleModels.assistant.apis + ("deepseek" to ModelApi("https://saved.invalid/v1", "saved-model", "model-151-secret"))))
        )
        settings.save(key, saved, original)
        val legacy = legacy151Device(saved)
        val encrypted = key.seal(legacy.toString())
        store.transaction {
            setMeta("settings.device.v1", encrypted)
            setMeta("upgrade.fixture.unrelated", "must remain")
        }
        val libraryId = store.libraryId
        val before = store.snapshot()
        val portable = store.preferences()
        val reopenedStore = testLibrary(directory)
        val reopened = LibrarySettings(reopenedStore)

        val loaded = reopened.load(key)
        assertEquals(saved, loaded)
        assertEquals(saved.agentDirectories, loaded.agentDirectories)
        assertFalse(loaded.toJson().has("pcProject"))
        assertEquals(encrypted, reopenedStore.transaction { meta("settings.device.v1") })
        assertEquals(before, reopenedStore.snapshot())
        assertEquals(portable, reopenedStore.preferences())
        assertEquals(libraryId, reopenedStore.libraryId)
        assertNull(reopenedStore.transaction { meta("settings.device.orchestrator-choices.v1") })
        assertThrows(Exception::class.java) { reopened.load(cipher(1)) }
        assertEquals(encrypted, reopenedStore.transaction { meta("settings.device.v1") })

        val edited = loaded.copy(wakePhrase = "explicitly edited")
        reopened.save(key, edited, loaded)
        val currentEncrypted = requireNotNull(reopenedStore.transaction { meta("settings.device.v1") })
        val currentDevice = JSONObject(key.open(currentEncrypted))
        assertNotEquals(encrypted, currentEncrypted)
        assertFalse(currentDevice.has("pcProject"))
        val retiredOpenCode = setOf("opencodeSessionId", "opencodeEnabled", "opencodeWriteEnabled")
        val addedSince151 = setOf("summaryBeforeCut", "summaryFolder")
        assertEquals(legacy.keySet() - "pcProject" - "roleModels" - retiredOpenCode + addedSince151, currentDevice.keySet())
        val expectedDevice = JSONObject(legacy.toString()).apply {
            remove("pcProject"); remove("roleModels"); retiredOpenCode.forEach(::remove)
            put("summaryBeforeCut", true); put("summaryFolder", "助手记忆")
        }
        assertTrue(expectedDevice.similar(currentDevice))
        assertEquals(encrypted, reopenedStore.transaction { meta("settings.migration.device-models.v1") })
        assertEquals(edited, reopened.load(key))
        assertEquals(libraryId, reopenedStore.libraryId)
        assertEquals("must remain", reopenedStore.transaction { meta("upgrade.fixture.unrelated") })
        assertNull(reopenedStore.transaction { meta("settings.device.orchestrator-choices.v1") })
        assertThrows(Exception::class.java) { reopened.load(cipher(1)) }
        assertEquals(currentEncrypted, reopenedStore.transaction { meta("settings.device.v1") })
    }

    @Test fun legacy151RetiredAndUnknownFieldsLoadWithoutReplacingTheRecord() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val saved = settings.load(key).copy(apiKey = "saved-secret", pcHost = "saved-host")
        settings.save(key, saved, settings.load(key))
        val legacy = legacy151Device(saved).put("unrecognizedDeviceField", "must be ignored")
        val encrypted = key.seal(legacy.toString())
        store.transaction { setMeta("settings.device.v1", encrypted) }
        val before = store.snapshot()
        val portable = store.preferences()
        val loaded = settings.load(key)
        assertEquals(saved, loaded)
        assertFalse(loaded.toJson().has("pcProject"))
        assertFalse(loaded.toJson().has("unrecognizedDeviceField"))
        assertEquals(encrypted, store.transaction { meta("settings.device.v1") })
        assertEquals(before, store.snapshot())
        assertEquals(portable, store.preferences())
        assertFalse(settings.importLegacy(key, saved.copy(pcHost = "fallback")))
        assertEquals(encrypted, store.transaction { meta("settings.device.v1") })
    }

    // Beta 1.0.151/157 APK trace: AppSettings 131aef5ef18e92149fe6fd914d93166f7e6a639d5f20cd2fe0df419a9c4e6150;
    // LibrarySettings b96e735f593fca26c212ca31d0c18ee49efc3a45d84ab60e45c94fa46dc9933e.
    // Reconstruct that writer's device envelope, with a fixed v151 field set independent of today's decoder.
    private fun legacy151Device(value: AppSettings): JSONObject = value.toJson().apply {
        put("pcProject", "/retired-ungranted-151")
        put("opencodeSessionId", "ses_retired_151")
        put("opencodeEnabled", true)
        put("opencodeWriteEnabled", true)
        listOf("assistantName", "wakePhrase", "voice", "autoSpeak", "promptLibrary",
            "summaryBeforeCut", "summaryFolder").forEach(::remove)
        val roles = getJSONObject("roleModels")
        for (name in listOf("assistant", "orchestrator", "worker")) {
            val role = roles.getJSONObject(name)
            role.remove("plugin")
            role.keys().asSequence().toList().forEach { role.getJSONObject(it).remove("model") }
        }
        assertEquals(setOf("apiKey", "pcHost", "pcPort", "pcUser", "pcProject", "roleModels", "agentDirectories",
            "webSearchEnabled", "wakeWordEnabled", "bargeInEnabled", "headsetMicEnabled",
            "opencodeEnabled", "opencodeWriteEnabled", "opencodeSessionId"), keySet())
    }

}
