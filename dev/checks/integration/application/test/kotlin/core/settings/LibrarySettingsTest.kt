package com.mindtravel.reduction.core.settings

import com.mindtravel.reduction.personal.PersonalBaseline
import com.mindtravel.reduction.personal.PersonalMerge
import com.mindtravel.reduction.personal.PersonalWire
import com.mindtravel.reduction.testLibrary
import com.mindtravel.reduction.core.journal.JdbcLedger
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

    @Test fun pairedPreferencesKeepLocalCredentialsBindingsAndBothOfflinePromptVersions() {
        val phone = testLibrary(temp.newFolder())
        val pc = testLibrary(temp.newFolder())
        val a = LibrarySettings(phone)
        val b = LibrarySettings(pc)
        val common = PersonalBaseline.from(pc.snapshot())
        val original = AppSettings()
        fun choice(name: String, endpoint: String, key: String, prompt: String): AppSettings {
            val role = original.roleModels.assistant
            return original.copy(assistantName=name, pcHost="private-host", agentDirectories=listOf(AgentDirectory("/local-binding",true)),
                apiKey=key, roleModels=original.roleModels.copy(assistant=role.copy(plugin="dsh", apis=role.apis +
                    ("dsh" to ModelApi(endpoint, "preferred-model", key)))),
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
        val original = AppSettings(agentDirectories=listOf(AgentDirectory("/old",true)))
        val current = original.copy(agentDirectories=emptyList(),assistantName="从手机同步")
        val proposed = original.copy(wakePhrase="hello")
        val readOnly = org.json.JSONObject().put("roles", org.json.JSONObject().put("chief", "untrusted"))
        val proposedForm = proposed.toJson().put("pairedApi", readOnly)
        assertThrows(IllegalArgumentException::class.java) { SettingsEdit.read(proposedForm.toString()) }
        val raw = org.json.JSONObject().put("original",original.toJson().put("pairedApi", readOnly)).put("settings",proposedForm).toString()
        assertEquals(current.copy(wakePhrase="hello"), SettingsEdit.read(raw).resolve(current))
    }

    @Test fun staleSavePreservesAnUnrelatedSyncedPreferenceAndRevokedLocalGrant() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val initial = settings.load(key)
        val original = initial.copy(agentDirectories=listOf(AgentDirectory("/granted",true)))
        settings.save(key,original,initial)
        settings.save(key,original.copy(agentDirectories=emptyList()),original)
        store.transaction { setPreferences(preferences().copy(portable=preferences().portable + ("assistant.name" to "remote-name"))) }
        settings.save(key,original.copy(wakePhrase="explicit-edit"),original)
        val result = settings.load(key)
        assertEquals("remote-name",result.assistantName)
        assertEquals("explicit-edit",result.wakePhrase)
        assertTrue(result.agentDirectories.isEmpty())
    }

    @Test fun conflictingProviderEditCannotMixCredentialsFromAnotherEndpoint() {
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val initial = settings.load(key)
        fun api(base: AppSettings, endpoint: String, model: String) = base.copy(roleModels=base.roleModels.copy(
            assistant=base.roleModels.assistant.copy(plugin="dsh",apis=base.roleModels.assistant.apis +
                ("dsh" to ModelApi(endpoint,model,"local-secret")))))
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
        val store = testLibrary(temp.newFolder())
        val settings = LibrarySettings(store)
        val key = cipher()
        val original = settings.load(key)
        val role = original.roleModels.assistant
        val saved = original.copy(assistantName="portable-name",wakePhrase="portable-wake",apiKey="device-secret",pcHost="device-host",
            roleModels=original.roleModels.copy(assistant=role.copy(plugin="dsh",apis=role.apis +
                ("dsh" to ModelApi("https://device.invalid/v1","portable-model","role-secret")))))
        settings.save(key,saved,original)
        val encrypted = requireNotNull(store.transaction { meta("settings.device.v1") })
        assertFalse(encrypted.contains("device-secret"))
        val device = JSONObject(key.open(encrypted))
        for (field in listOf("assistantName","wakePhrase","voice","autoSpeak","promptLibrary")) assertFalse(device.has(field))
        val roles = device.getJSONObject("roleModels")
        for (name in listOf("assistant","chief","staff")) {
            val local = roles.getJSONObject(name)
            assertFalse(local.has("plugin"))
            local.keys().forEach { assertFalse(local.getJSONObject(it).has("model")) }
        }
        val wire = PersonalWire.encode(store.snapshot()).toString()
        for (secret in listOf("device-secret","role-secret","device-host","device.invalid","settings.device.v1",encrypted))
            assertFalse(secret,wire.contains(secret))
        assertTrue(wire.contains("portable-model"))
        assertEquals(saved,settings.load(key))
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
}
