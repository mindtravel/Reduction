package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalModelSettingsCipher
import com.mindtravel.reduction.data.storage.library.PersonalPreferences
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.RoleNameMigration
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class RoleNameMigrationTest {
    @get:Rule val temporary = TemporaryFolder()

    private class TestCipher : PersonalModelSettingsCipher {
        override fun seal(value: String) = "sealed:" + Base64.getEncoder().encodeToString(value.toByteArray())
        override fun open(value: String) = String(Base64.getDecoder().decode(value.removePrefix("sealed:")), Charsets.UTF_8)
    }

    private val cipher = TestCipher()

    private fun open(file: File = File(temporary.root, "personal.sqlite3")) =
        PersonalStore(JdbcLedger(file)).also { it.bindModelSettingsCipher(cipher) }

    private fun seeded(file: File = File(temporary.root, "personal.sqlite3")): PersonalStore = open(file).also { store ->
        store.transaction {
            setPreferences(PersonalPreferences(portable = mapOf(
                "model.chief.profile" to "deepseek",
                "model.staff.name.deepseek" to "worker-model")))
            setMeta("settings.device.v1", cipher.seal(JSONObject()
                .put("roleModels", JSONObject()
                    .put("assistant", JSONObject().put("plugin", "deepseek"))
                    .put("chief", JSONObject().put("plugin", "deepseek"))
                    .put("staff", JSONObject().put("plugin", "deepseek")))
                .toString()))
            setMeta("settings.shared-models.v1", cipher.seal(JSONObject()
                .put("version", 2)
                .put("roles", JSONObject()
                    .put("assistant", JSONObject().put("plugin", "deepseek"))
                    .put("chief", JSONObject().put("plugin", "deepseek"))
                    .put("staff", JSONObject().put("plugin", "deepseek")))
                .put("conflicts", JSONObject().put("conflict-1", JSONObject()
                    .put("role", "chief").put("value", JSONObject().put("plugin", "deepseek"))))
                .put("resolved", JSONObject().put("conflict-2", "staff"))
                .toString()))
            setMeta("settings.device.chief-choices.v1", cipher.seal(
                JSONObject().put("version", 1).put("plugin", "deepseek").put("models", JSONObject()).toString()))
        }
    }

    private fun migrate(store: PersonalStore) =
        store.transaction { RoleNameMigration.migrate(this, cipher::open, cipher::seal) }

    private fun PersonalStore.device() = transaction { JSONObject(cipher.open(checkNotNull(meta("settings.device.v1")))) }
    private fun PersonalStore.shared() = transaction { JSONObject(cipher.open(checkNotNull(meta("settings.shared-models.v1")))) }

    @Test fun oldRoleKeysAndRecordsMoveToOneNewVocabulary() {
        val store = seeded()
        val receipt = migrate(store)
        assertEquals(2, receipt.version)
        assertEquals(9, receipt.rewritten)
        assertTrue(receipt.applied)

        assertEquals("2", store.transaction { meta(RoleNameMigration.MARKER) })
        val portable = store.preferences().portable
        assertEquals("deepseek", portable["model.orchestrator.profile"])
        assertEquals("worker-model", portable["model.worker.name.deepseek"])
        assertFalse(portable.keys.any { it.startsWith("model.chief.") || it.startsWith("model.staff.") })

        val device = store.device().getJSONObject("roleModels")
        assertEquals(setOf("assistant", "orchestrator", "worker"), device.keySet())
        assertFalse(device.has("chief") || device.has("staff"))

        val shared = store.shared()
        assertEquals(setOf("assistant", "orchestrator", "worker"), shared.getJSONObject("roles").keySet())
        assertEquals("orchestrator", shared.getJSONObject("conflicts").getJSONObject("conflict-1").getString("role"))
        assertEquals("worker", shared.getJSONObject("resolved").getString("conflict-2"))

        val choices = store.transaction { meta("settings.device.orchestrator-choices.v1") }
        assertTrue(choices!!.startsWith("sealed:"))
        assertNull(store.transaction { meta("settings.device.chief-choices.v1") })
    }

    @Test fun repeatedOpenAndReopenStayIdempotent() {
        val file = File(temporary.root, "personal.sqlite3")
        val store = seeded(file)
        assertTrue(migrate(store).applied)
        val device = store.transaction { meta("settings.device.v1") }
        val shared = store.transaction { meta("settings.shared-models.v1") }
        val second = migrate(store)
        assertEquals(0, second.rewritten)
        assertFalse(second.applied)
        assertEquals(device, store.transaction { meta("settings.device.v1") })
        assertEquals(shared, store.transaction { meta("settings.shared-models.v1") })

        val reopened = open(file)
        val third = migrate(reopened)
        assertEquals(2, third.version)
        assertEquals(0, third.rewritten)
        assertFalse(third.applied)
        assertEquals(device, reopened.transaction { meta("settings.device.v1") })
    }

    @Test fun injectedWriteFailureRollsBackEveryRecord() {
        val file = File(temporary.root, "personal.sqlite3")
        val store = seeded(file)
        val beforePreferences = store.preferences()
        val beforeDevice = store.transaction { meta("settings.device.v1") }
        val beforeShared = store.transaction { meta("settings.shared-models.v1") }
        val beforeChoices = store.transaction { meta("settings.device.chief-choices.v1") }
        JdbcLedger(file).transaction {
            it.execute("CREATE TRIGGER fail_role_migration BEFORE INSERT ON content_parts " +
                "WHEN NEW.kind='device' AND NEW.id='schema.role-names' " +
                "BEGIN SELECT RAISE(ABORT,'injected role migration failure'); END")
        }

        val failed = runCatching { migrate(store) }
        assertTrue(failed.isFailure)
        assertNull(store.transaction { meta(RoleNameMigration.MARKER) })
        assertEquals(beforePreferences, store.preferences())
        assertEquals(beforeDevice, store.transaction { meta("settings.device.v1") })
        assertEquals(beforeShared, store.transaction { meta("settings.shared-models.v1") })
        assertEquals(beforeChoices, store.transaction { meta("settings.device.chief-choices.v1") })
        assertEquals(null, store.transaction { meta("settings.device.orchestrator-choices.v1") })
    }
}
