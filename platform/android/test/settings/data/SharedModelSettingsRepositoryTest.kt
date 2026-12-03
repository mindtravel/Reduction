package com.mindtravel.reduction.platform.android.settings.data

import com.mindtravel.reduction.platform.android.settings.data.SettingsRepository
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import com.mindtravel.reduction.plugin.standard.settings.SettingsCipher
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID
import javax.crypto.spec.SecretKeySpec

class SharedModelSettingsRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()

    private inner class Fixture(name: String, seed: Int) {
        val store = PersonalStore(JdbcLedger(File(temporary.root, "$name.sqlite3")))
        val key = SecretKeySpec(ByteArray(32) { seed.toByte() }, "AES")
        val cipher = SettingsCipher(key)
        val library = LibrarySettings(store)
        val repository = SettingsRepository(library, cipher)
        var profileChanges = 0
        init { repository.onPcProfileChanged = { profileChanges++ } }
        fun snapshot() = JSONObject(repository.loadForUi())
        fun submit(original: JSONObject, change: (JSONObject) -> Unit): JSONObject {
            val proposed = JSONObject(original.toString()).also(change)
            return JSONObject(repository.saveEdit(JSONObject().put("original", original).put("settings", proposed).toString()))
        }
    }
    private fun model(settings: JSONObject, role: String, value: String, key: String = "fixture-shared-model-secret") {
        settings.getJSONObject("roleModels").getJSONObject(role).apply {
            put("plugin", "deepseek")
            put("deepseek", (optJSONObject("deepseek") ?: JSONObject()).put("baseUrl", "https://model-fixture.invalid/v1").put("model", value).put("key", key))
        }
    }
    private fun api(snapshot: JSONObject, role: String) =
        snapshot.getJSONObject("roleModels").getJSONObject(role).getJSONObject("deepseek")

    @Test fun modelSaveReturnsActualScopeAndEncryptedStorageAndNotifiesSyncWithoutChangingPcProfile() {
        val f = Fixture("phone", 1)
        var changes = 0
        f.store.observe { changes++ }
        val result = f.submit(f.snapshot()) { model(it, "assistant", "model-one") }
        assertEquals(1, result.getInt("version")); assertTrue(result.getBoolean("ok"))
        val saved = result.getJSONObject("settings")
        assertEquals("model-one", api(saved, "assistant").getString("model"))
        assertEquals(f.store.libraryId.value, saved.getJSONObject("settingsContext").getString("libraryId"))
        assertEquals("fixture-shared-model-secret", api(f.snapshot(), "assistant").getString("key"))
        assertEquals(0, f.profileChanges); assertEquals(0L, f.repository.pcProfileRevision())
        assertFalse(f.store.transaction { meta("settings.shared-models.v1")!! }.contains("fixture-shared-model-secret"))
        assertFalse(PersonalWire.encode(f.store.snapshot()).toString().contains("fixture-shared-model-secret"))
        val before = changes
        assertTrue(f.submit(saved) { model(it, "assistant", "model-two") }.getBoolean("ok"))
        assertTrue("A model-only commit must notify the existing sync observer", changes > before)
        assertEquals(0, f.profileChanges)
    }

    @Test fun staleSameRoleAndWrongLibraryAreFailureReceiptsWithoutValuesOrCallbacks() {
        val f = Fixture("phone-stale", 2)
        val original = f.snapshot()
        assertTrue(f.submit(original) { model(it, "orchestrator", "newer", "newer-private-key") }.getBoolean("ok"))
        val rejected = f.submit(original) { model(it, "orchestrator", "stale", "must-not-escape") }
        assertFalse(rejected.getBoolean("ok")); assertEquals("revision_conflict", rejected.getString("code"))
        assertFalse(rejected.has("settings"))
        assertFalse(rejected.toString().contains("must-not-escape"))
        assertEquals("newer", api(f.snapshot(), "orchestrator").getString("model"))
        val bound = f.snapshot()
        f.store.transaction { adoptLibraryId(libraryId, LibraryId(UUID.randomUUID().toString())) }
        val wrongLibrary = f.submit(bound) { model(it, "worker", "wrong-library", "never-forward") }
        assertFalse(wrongLibrary.getBoolean("ok")); assertEquals("library_changed", wrongLibrary.getString("code"))
        assertFalse(wrongLibrary.toString().contains("never-forward"))
        assertEquals(0, f.profileChanges)
    }

    @Test fun independentRoleEditsMergeAndPcCallbackOnlyRunsForConfirmedPcChange() {
        val f = Fixture("phone-independent", 3)
        val first = f.snapshot()
        assertTrue(f.submit(first) { model(it, "orchestrator", "orchestrator-new") }.getBoolean("ok"))
        val otherRole = f.submit(first) { model(it, "worker", "worker-new") }
        assertTrue(otherRole.getBoolean("ok"))
        assertEquals("orchestrator-new", api(otherRole.getJSONObject("settings"), "orchestrator").getString("model"))
        assertEquals("worker-new", api(otherRole.getJSONObject("settings"), "worker").getString("model"))
        assertEquals(0, f.profileChanges)
        val pc = f.submit(f.snapshot()) { it.put("pcHost", "paired-host.fixture").put("pcPort", 2222) }
        assertTrue(pc.getBoolean("ok")); assertEquals(1, f.profileChanges); assertEquals(1L, f.repository.pcProfileRevision())
        val failed = JSONObject(f.repository.saveEdit("{"))
        assertFalse(failed.getBoolean("ok")); assertEquals("invalid_settings", failed.getString("code"))
        assertEquals(1, f.profileChanges)
    }

    @Test fun existingHostKeyCanReopenTheSameStoreAndCorruptModelCiphertextCannotBeOverwritten() {
        val f = Fixture("phone-reopen", 4)
        assertTrue(f.submit(f.snapshot()) { model(it, "assistant", "kept") }.getBoolean("ok"))
        val reopened = SettingsRepository(f.library, SettingsCipher(f.key))
        val original = JSONObject(reopened.loadForUi())
        assertEquals("kept", api(original, "assistant").getString("model"))
        val beforeDevice = f.store.transaction { meta("settings.device.v1") }
        f.store.transaction { setMeta("settings.shared-models.v1", "unreadable-existing-models") }
        val desired = JSONObject(original.toString()).also { model(it, "assistant", "must-not-replace") }
        val result = JSONObject(reopened.saveEdit(JSONObject().put("original", original).put("settings", desired).toString()))
        assertFalse(result.getBoolean("ok")); assertFalse(result.has("settings"))
        assertEquals("unreadable-existing-models", f.store.transaction { meta("settings.shared-models.v1") })
        assertEquals(beforeDevice, f.store.transaction { meta("settings.device.v1") })
    }

    @Test fun actualPhoneGatewayConfigurationTraversesSealedSyncIntoAnotherHostsCipher() {
        val phone = Fixture("phone-sync", 5)
        val pc = Fixture("pc-sync", 6)
        val server = SealedPersonalExchange(pc.store)
        val client = SealedPersonalExchange(phone.store)
        val identity = BlobHash.of("settings-repository-test-peer".toByteArray()).value
        val pairing = client.saveDirectPairing(server.pairDirect(JSONObject().put("library", pc.store.libraryId.value).put("phone", identity)),
            pc.store.libraryId, identity) { true }
        val result = phone.submit(phone.snapshot()) { snapshot ->
            for (role in listOf("assistant", "orchestrator", "worker")) model(snapshot, role, "$role-model", "$role-secret-marker")
        }
        assertTrue(result.getBoolean("ok"))
        client.transfer(pairing, { true }) { packet, part ->
            assertFalse(packet.toString().contains("-secret-marker"))
            server.acceptTransfer(packet, part).payload.also { assertFalse(it.toString().contains("-secret-marker")) }
        }
        for (role in listOf("assistant", "orchestrator", "worker")) {
            assertEquals("$role-model", api(pc.snapshot(), role).getString("model"))
            assertEquals("$role-secret-marker", api(pc.snapshot(), role).getString("key"))
            assertEquals("synced", phone.snapshot().getJSONObject("modelSettings").getJSONObject("roles").getJSONObject(role).getString("syncState"))
        }
        assertNotEquals(phone.store.transaction { meta("settings.shared-models.v1") }, pc.store.transaction { meta("settings.shared-models.v1") })
    }

    private fun wholeRole(snapshot: JSONObject, role: String) =
        JSONObject(snapshot.getJSONObject("roleModels").getJSONObject(role).toString())

    private fun completeModel(snapshot: JSONObject, role: String, origin: String) {
        model(snapshot, role, "$origin-model", "$origin-private-model-key")
        api(snapshot, role).put("baseUrl", "https://$origin.model-settings-fixture.invalid/v1")
            .put("pluginOptions", JSONObject().put("fixtureOrigin", origin)
                .put("retained", JSONObject().put("flag", true)))
    }

    private fun conflictRequest(mode: String, context: JSONObject, candidateId: Any? = null) =
        JSONObject().put("mode", mode).put("role", "orchestrator")
            .put("settingsContext", JSONObject(context.toString())).apply {
                if (mode == "resolve") put("candidateId", candidateId ?: JSONObject.NULL)
            }

    private fun assertPrivateFailure(raw: String, code: String): JSONObject {
        val receipt = JSONObject(raw)
        assertEquals(setOf("version", "ok", "code", "message"), receipt.keySet())
        assertEquals(1, receipt.getInt("version"))
        assertFalse(receipt.getBoolean("ok"))
        assertEquals(code, receipt.getString("code"))
        assertTrue(receipt.getString("message").isNotBlank())
        assertFalse(raw.contains("-private-model-key"))
        assertFalse(raw.contains(".model-settings-fixture.invalid"))
        assertFalse(receipt.has("settings"))
        assertFalse(receipt.has("configuration"))
        assertFalse(receipt.has("candidates"))
        return receipt
    }

    /** All competing configurations enter through SettingsRepository; the real sealed exchange creates the conflict. */
    private inner class PairedConflict(name: String) {
        val phone = Fixture("$name-phone", 71)
        val pc = Fixture("$name-pc", 72)
        private val server = SealedPersonalExchange(pc.store)
        private val client = SealedPersonalExchange(phone.store)
        private val identity = BlobHash.of("repository-conflict-$name".toByteArray()).value
        private val pairing = client.saveDirectPairing(server.pairDirect(JSONObject()
            .put("library", pc.store.libraryId.value).put("phone", identity)),
            pc.store.libraryId, identity) { true }
        val phoneChoice: JSONObject
        val pcChoice: JSONObject

        init {
            val seeded = pc.submit(pc.snapshot()) { settings ->
                for (role in listOf("assistant", "orchestrator", "worker")) completeModel(settings, role, "baseline-$role")
            }
            assertTrue(seeded.getBoolean("ok"))
            sync()
            val phoneSaved = phone.submit(phone.snapshot()) { completeModel(it, "orchestrator", "phone-choice") }
            val pcSaved = pc.submit(pc.snapshot()) { completeModel(it, "orchestrator", "pc-choice") }
            assertTrue(phoneSaved.getBoolean("ok")); assertTrue(pcSaved.getBoolean("ok"))
            phoneChoice = wholeRole(phoneSaved.getJSONObject("settings"), "orchestrator")
            pcChoice = wholeRole(pcSaved.getJSONObject("settings"), "orchestrator")
            sync()
            for (fixture in listOf(phone, pc)) {
                assertEquals("conflict", fixture.snapshot().getJSONObject("modelSettings")
                    .getJSONObject("roles").getJSONObject("orchestrator").getString("syncState"))
            }
        }

        fun sync() {
            var rounds = 0
            do {
                val result = client.transfer(pairing, { true }) { packet, part ->
                    assertFalse(packet.toString().contains("-private-model-key"))
                    server.acceptTransfer(packet, part).payload.also {
                        assertFalse(it.toString().contains("-private-model-key"))
                    }
                }
                check(++rounds <= 8)
            } while (result.more)
        }

        fun read(fixture: Fixture = phone): JSONObject = JSONObject(fixture.repository.modelSettingsConflict(
            conflictRequest("read", fixture.snapshot().getJSONObject("settingsContext")).toString())).also {
                assertEquals(1, it.getInt("version")); assertTrue(it.getBoolean("ok"))
            }
    }

    @Test fun conflictCandidateSelectionReturnsCompleteStoredRoleAndRetainsOtherRoleEditedAfterRead() {
        val pair = PairedConflict("choose")
        val read = pair.read()
        assertEquals(setOf("version", "ok", "role", "current", "candidates", "settingsContext"), read.keySet())
        assertEquals("orchestrator", read.getString("role"))
        assertTrue(read.getJSONObject("current").isNull("id"))
        val expected = listOf(pair.phoneChoice, pair.pcChoice)
        val current = read.getJSONObject("current").getJSONObject("configuration")
        assertTrue(expected.any { it.similar(current) })
        val candidates = read.getJSONArray("candidates")
        assertTrue(candidates.length() > 0)
        for (index in 0 until candidates.length()) {
            val configuration = candidates.getJSONObject(index).getJSONObject("configuration")
            assertTrue("A candidate must retain the complete provider, endpoint, model, credential and options", expected.any { it.similar(configuration) })
            assertTrue(configuration.getJSONObject("deepseek").getJSONObject("pluginOptions")
                .getJSONObject("retained").getBoolean("flag"))
        }
        val selected = (0 until candidates.length()).map { candidates.getJSONObject(it) }
            .first { !it.getJSONObject("configuration").similar(current) }
        val observation = pair.phone.snapshot().getJSONObject("modelSettings").toString()
        assertFalse(observation.contains("-private-model-key"))
        assertFalse(observation.contains(".model-settings-fixture.invalid"))

        val unrelated = pair.phone.submit(pair.phone.snapshot()) { completeModel(it, "worker", "worker-after-read") }
        assertTrue(unrelated.getBoolean("ok"))
        val beforeResolve = pair.phone.snapshot()
        assertNotEquals(read.getJSONObject("settingsContext").getJSONObject("roleRevisions").getString("worker"),
            beforeResolve.getJSONObject("settingsContext").getJSONObject("roleRevisions").getString("worker"))
        val receipt = JSONObject(pair.phone.repository.modelSettingsConflict(conflictRequest("resolve",
            read.getJSONObject("settingsContext"), selected.getString("id")).toString()))
        assertEquals(1, receipt.getInt("version")); assertTrue(receipt.getBoolean("ok"))
        val actual = receipt.getJSONObject("settings")
        assertTrue(actual.similar(pair.phone.snapshot()))
        assertTrue(selected.getJSONObject("configuration").similar(wholeRole(actual, "orchestrator")))
        for (role in listOf("assistant", "worker")) assertTrue(wholeRole(beforeResolve, role).similar(wholeRole(actual, role)))
        assertEquals(pair.phone.store.libraryId.value, actual.getJSONObject("settingsContext").getString("libraryId"))
        assertEquals(0, actual.getJSONObject("modelSettings").getJSONObject("roles").getJSONObject("orchestrator")
            .getJSONArray("conflictIds").length())
        assertEquals(0, pair.phone.profileChanges); assertEquals(0L, pair.phone.repository.pcProfileRevision())

        pair.sync()
        assertTrue(actual.getJSONObject("roleModels").similar(pair.pc.snapshot().getJSONObject("roleModels")))
        assertEquals("synced", pair.phone.snapshot().getJSONObject("modelSettings").getJSONObject("roles")
            .getJSONObject("orchestrator").getString("syncState"))
    }

    @Test fun explicitKeepCurrentResolvesThroughRepositoryWithoutChangingAnyRoleConfiguration() {
        val pair = PairedConflict("keep")
        val before = pair.phone.snapshot()
        val read = pair.read()
        val receipt = JSONObject(pair.phone.repository.modelSettingsConflict(conflictRequest("resolve",
            read.getJSONObject("settingsContext"), JSONObject.NULL).toString()))
        assertEquals(1, receipt.getInt("version")); assertTrue(receipt.getBoolean("ok"))
        val actual = receipt.getJSONObject("settings")
        assertTrue(before.getJSONObject("roleModels").similar(actual.getJSONObject("roleModels")))
        assertTrue(actual.similar(pair.phone.snapshot()))
        assertNotEquals(read.getJSONObject("settingsContext").getJSONObject("roleRevisions").getString("orchestrator"),
            actual.getJSONObject("settingsContext").getJSONObject("roleRevisions").getString("orchestrator"))
        assertEquals(0, actual.getJSONObject("modelSettings").getJSONObject("roles").getJSONObject("orchestrator")
            .getJSONArray("conflictIds").length())
        pair.sync()
        assertTrue(wholeRole(before, "orchestrator").similar(wholeRole(pair.pc.snapshot(), "orchestrator")))
        assertEquals(0, pair.pc.snapshot().getJSONObject("modelSettings").getJSONObject("roles").getJSONObject("orchestrator")
            .getJSONArray("conflictIds").length())
        assertEquals(0, pair.phone.profileChanges); assertEquals(0, pair.pc.profileChanges)
    }

    @Test fun conflictReadsAndResolutionsRejectWrongLibraryAndActuallyStaleRevisionWithoutLeakingOrWriting() {
        val pair = PairedConflict("reject")
        val read = pair.read()
        val originalScope = read.getJSONObject("settingsContext")
        val candidate = read.getJSONArray("candidates").getJSONObject(0).getString("id")
        val before = pair.phone.snapshot()
        val encrypted = pair.phone.store.transaction { meta("settings.shared-models.v1") }
        val foreign = JSONObject(originalScope.toString()).put("libraryId", LibraryId(UUID.randomUUID().toString()).value)
        for (mode in listOf("read", "resolve")) assertPrivateFailure(
            pair.phone.repository.modelSettingsConflict(conflictRequest(mode, foreign, candidate).toString()), "library_changed")
        assertTrue(before.similar(pair.phone.snapshot()))
        assertEquals(encrypted, pair.phone.store.transaction { meta("settings.shared-models.v1") })

        // A real second host resolves and synchronizes, so the old version is stale without a fabricated token.
        val pcRead = pair.read(pair.pc)
        val pcResolved = JSONObject(pair.pc.repository.modelSettingsConflict(conflictRequest("resolve",
            pcRead.getJSONObject("settingsContext"), JSONObject.NULL).toString()))
        assertTrue(pcResolved.getBoolean("ok"))
        pair.sync()
        val resolved = pair.phone.snapshot()
        assertNotEquals(originalScope.getJSONObject("roleRevisions").getString("orchestrator"),
            resolved.getJSONObject("settingsContext").getJSONObject("roleRevisions").getString("orchestrator"))
        val resolvedCiphertext = pair.phone.store.transaction { meta("settings.shared-models.v1") }
        for (mode in listOf("read", "resolve")) assertPrivateFailure(
            pair.phone.repository.modelSettingsConflict(conflictRequest(mode, originalScope, candidate).toString()), "revision_conflict")
        assertTrue(resolved.similar(pair.phone.snapshot()))
        assertEquals(resolvedCiphertext, pair.phone.store.transaction { meta("settings.shared-models.v1") })
        assertEquals(0, pair.phone.profileChanges); assertEquals(0L, pair.phone.repository.pcProfileRevision())
    }

}
