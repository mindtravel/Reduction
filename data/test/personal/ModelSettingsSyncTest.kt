package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.library.ModelSettingsException
import com.mindtravel.reduction.data.storage.library.PersonalModelSettings
import com.mindtravel.reduction.data.storage.library.PersonalModelSettingsCipher
import com.mindtravel.reduction.data.storage.library.PersonalPreferences
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.modelJson
import com.mindtravel.reduction.data.sync.ModelSettingsSync
import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile

import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONObject
import org.json.JSONArray
import org.junit.AfterClass
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class ModelSettingsSyncTest {
    @get:Rule val temporary = TemporaryFolder()

    /** Real AES-GCM with the host SettingsCipher contract, distinct keys per installation. */
    private class HostCipher(val key: SecretKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()) : PersonalModelSettingsCipher {
        var failSeal = false
        override fun seal(value: String): String {
            if (failSeal) throw IOException("injected encrypted-storage failure")
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, key)
            c.updateAAD("reduction-device-settings-v1".toByteArray())
            return Base64.getEncoder().encodeToString(c.iv + c.doFinal(value.toByteArray()))
        }
        override fun open(value: String): String {
            val bytes = Base64.getDecoder().decode(value)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
            c.updateAAD("reduction-device-settings-v1".toByteArray())
            return c.doFinal(bytes.copyOfRange(12, bytes.size)).toString(Charsets.UTF_8)
        }
    }
    private inner class Fixture {
        val pcFile = File(temporary.root, "pc.sqlite3")
        val phoneFile = File(temporary.root, "phone.sqlite3")
        val pcCipher = HostCipher()
        val phoneCipher = HostCipher()
        var pc = PersonalStore(JdbcLedger(pcFile)).also { it.bindModelSettingsCipher(pcCipher) }
        var phone = PersonalStore(JdbcLedger(phoneFile)).also { it.bindModelSettingsCipher(phoneCipher) }
        val peer = BlobHash.of("isolated-phone".toByteArray()).value
        var server = SealedPersonalExchange(pc)
        var client = SealedPersonalExchange(phone)
        val pairing = client.saveDirectPairing(server.pairDirect(JSONObject().put("library", pc.libraryId.value).put("phone", peer)),
            pc.libraryId, peer) { true }
        init { listOf(pc, phone).forEach { target -> roles.forEach { target.write(it, profile(it, "initial")) } } }
        fun restart() {
            pc = PersonalStore(JdbcLedger(pcFile)).also { it.bindModelSettingsCipher(pcCipher) }
            phone = PersonalStore(JdbcLedger(phoneFile)).also { it.bindModelSettingsCipher(phoneCipher) }
            server = SealedPersonalExchange(pc)
            client = SealedPersonalExchange(phone)
        }
        fun transfer(paired: () -> Boolean = { true }, transport: ((JSONObject, Boolean) -> JSONObject)? = null) =
            client.transfer(pairing, paired) { packet, part ->
                assertSealed(packet)
                val reply = transport?.invoke(packet, part) ?: server.acceptTransfer(packet, part).payload
                assertSealed(reply)
                reply
            }
        fun equalRoles() = roles.all { pc.read(it) == phone.read(it) }
        fun assertNoCleartext() {
            for (store in listOf(pc, phone)) {
                val ordinary = PersonalWire.encode(store.snapshot()).toString()
                for (marker in listOf("private-key-", "private-options-", "api-endpoint-")) assertFalse(ordinary.contains(marker))
                assertTrue(store.preferences().portable.isEmpty())
                assertFalse(store.transaction { modelSettings.state() }.toString().contains("private-key-"))
            }
            for (file in temporary.root.walkTopDown().filter { it.isFile }) {
                val text = file.readBytes().toString(Charsets.ISO_8859_1)
                for (marker in listOf("private-key-", "private-options-", "api-endpoint-")) assertFalse(file.name, text.contains(marker))
            }
        }
    }
    private val roles = listOf("assistant", "orchestrator", "worker")
    private fun profile(role: String, suffix: String): JSONObject = JSONObject().put("plugin", "$role-plugin-$suffix")
        .put("deepseek", JSONObject().put("baseUrl", "https://api-endpoint-$role-$suffix.invalid/v1")
            .put("model", "$role-model-$suffix").put("key", "private-key-$role-$suffix")
            .put("pluginOptions", JSONObject().put("note", "private-options-$role-$suffix").put("fraction", 0.25)))
        .put("uninstalled-provider", JSONObject().put("baseUrl", "").put("model", "kept").put("key", "private-key-unused"))
    private fun PersonalStore.write(role: String, value: JSONObject) = transaction { modelSettings.write(role, value) }
    private fun PersonalStore.read(role: String) = transaction { modelSettings.read(role)?.let(::modelJson) }
    private fun PersonalStore.status(role: String) = transaction { modelSettings.status(role) }
    private fun PersonalStore.encrypted() = transaction { meta(PersonalModelSettings.RECORD) }
    private fun assertSealed(packet: JSONObject) {
        assertEquals(setOf("protocol", "sequence", "nonce", "body"), packet.keys().asSequence().toSet())
        for (marker in listOf("private-key-", "api-endpoint-", "private-options-")) assertFalse(packet.toString().contains(marker))
    }
    private fun evidence(name: String, vararg events: Pair<String, String>) {
        evidenceDirectory.mkdirs()
        File(evidenceDirectory, "$name.json").writeText(JSONArray(events.map { (id, state) -> JSONObject().put("event", id).put("state", state) }).toString())
    }

    @Test fun allThreeRolesTravelSealedAndAreReencryptedOnlyWhenLogicalContentChanges() {
        val f = Fixture()
        f.phone.transaction { setMeta("settings.device.v1", "unchanged-legacy-encrypted-record") }
        f.pc.transaction { setMeta("settings.device.v1", "unchanged-desktop-encrypted-record") }
        f.transfer()
        val notifications = mutableListOf<String>()
        f.pc.observe { notifications += "pc" }; f.phone.observe { notifications += "phone" }
        assertNotEquals(f.phone.encrypted(), f.pc.encrypted())
        roles.forEach { f.phone.write(it, profile(it, "phone-edited")) }
        f.transfer()
        assertTrue(f.equalRoles())
        roles.forEach { assertEquals(modelJson(profile(it, "phone-edited")), f.pc.read(it)) }
        assertNotEquals(f.phone.encrypted(), f.pc.encrypted())
        val a = f.phone.encrypted(); val b = f.pc.encrypted(); val count = notifications.size
        repeat(2) { assertFalse(f.transfer().changed) }
        assertEquals(a, f.phone.encrypted()); assertEquals(b, f.pc.encrypted()); assertEquals(count, notifications.size)
        assertEquals("unchanged-legacy-encrypted-record", f.phone.transaction { meta("settings.device.v1") })
        assertEquals("unchanged-desktop-encrypted-record", f.pc.transaction { meta("settings.device.v1") })
        f.restart(); assertTrue(f.equalRoles()); f.assertNoCleartext()
        evidence("all-roles", "SM01" to "Sending", "SM02" to "Synced", "SM08" to "Synced")
    }

    @Test fun editsToDifferentRolesSurviveBothDirectionsAndInFlightLocalEdits() {
        val f = Fixture(); f.transfer()
        f.pc.write("assistant", profile("assistant", "desktop")); f.phone.write("worker", profile("worker", "phone"))
        f.transfer()
        assertTrue(f.equalRoles())
        assertEquals(modelJson(profile("assistant", "desktop")), f.phone.read("assistant"))
        assertEquals(modelJson(profile("worker", "phone")), f.pc.read("worker"))
        // Sides that already agree no longer exchange their whole state, so the round needs something to carry.
        f.pc.write("assistant", profile("assistant", "desktop-again"))
        var edited = false
        val applied = f.transfer(transport = { packet, part ->
            val before = f.pc.transaction { meta("sync.received") }
            val reply = f.server.acceptTransfer(packet, part).payload
            if (!edited && before != f.pc.transaction { meta("sync.received") }) {
                edited = true
                f.phone.write("orchestrator", profile("orchestrator", "in-flight"))
            }
            reply
        })
        assertTrue(applied.more)
        assertEquals(modelJson(profile("orchestrator", "in-flight")), f.phone.read("orchestrator"))
        f.transfer(); assertTrue(f.equalRoles()); f.assertNoCleartext()
        evidence("different-roles", "SM01" to "Sending", "SM05" to "Synced", "SM09" to "Local",
            "SM01" to "Sending", "SM05" to "Synced")
    }

    @Test fun sameRoleConflictNeverMixesEndpointKeyOrOptionsAndRetainsEncryptedAlternative() {
        val f = Fixture(); f.transfer()
        f.pc.write("orchestrator", profile("orchestrator", "desktop")); f.phone.write("orchestrator", profile("orchestrator", "phone"))
        f.transfer()
        assertTrue(f.equalRoles())
        assertEquals(modelJson(profile("orchestrator", "desktop")), f.phone.read("orchestrator"))
        for (store in listOf(f.pc, f.phone)) assertEquals(listOf(modelJson(profile("orchestrator", "phone"))),
            store.transaction { modelSettings.conflicts("orchestrator").map { modelJson(it.configuration()) } })
        val before = f.pc.encrypted()
        repeat(3) { f.transfer() }
        assertEquals(before, f.pc.encrypted()); assertEquals(1, f.phone.transaction { modelSettings.conflicts("orchestrator").size })
        f.assertNoCleartext()
        evidence("conflict", "SM01" to "Sending", "SM06" to "Synced", "SM08" to "Synced")
    }

    /** A newer peer's fields travel, merge and survive an edit by this release without being dropped. */
    @Test fun unknownFieldsFromANewerPeerSyncMergeAndSurviveAnEditHere() {
        fun newer(suffix: String) = profile("assistant", suffix).also { role ->
            role.getJSONObject("deepseek").put("futureField", JSONObject().put("depth", 2)).put("protocolHint", "x-$suffix")
            role.put("futureRoleField", JSONArray(listOf("a", suffix)))
        }
        val f = Fixture(); f.transfer()
        f.phone.write("assistant", newer("phone"))
        f.transfer()
        assertEquals(modelJson(newer("phone")), f.pc.read("assistant"))
        // This release reads the role, edits one known field and saves it back.
        val read = RoleModelProfile.read(JSONObject(f.pc.read("assistant")!!))
        val edited = read.copy(apis = read.apis + ("deepseek" to read.apis.getValue("deepseek").copy(model = "edited-here")))
        f.pc.write("assistant", edited.toJson())
        f.transfer()
        val synced = JSONObject(f.phone.read("assistant")!!)
        assertEquals("edited-here", synced.getJSONObject("deepseek").getString("model"))
        assertEquals("x-phone", synced.getJSONObject("deepseek").getString("protocolHint"))
        assertEquals(2, synced.getJSONObject("deepseek").getJSONObject("futureField").getInt("depth"))
        assertEquals("phone", synced.getJSONArray("futureRoleField").getString(1))
        // Concurrent edits keep both complete roles, unknown fields included.
        f.pc.write("assistant", newer("desktop")); f.phone.write("assistant", newer("phone-again"))
        f.transfer()
        assertTrue(f.equalRoles())
        assertEquals(modelJson(newer("desktop")), f.phone.read("assistant"))
        assertEquals(listOf(modelJson(newer("phone-again"))),
            f.pc.transaction { modelSettings.conflicts("assistant").map { modelJson(it.configuration()) } })
        f.assertNoCleartext()
    }

    @Test fun lossBeforeCommitAndAfterCommitRemainsRetryableAcrossRestart() {
        val f = Fixture(); f.transfer()
        f.phone.write("worker", profile("worker", "later"))
        val old = f.pc.encrypted()
        assertThrows(IOException::class.java) { f.transfer(transport = { _, _ -> throw IOException("offline") }) }
        assertEquals(old, f.pc.encrypted())
        var lost = false
        assertThrows(IOException::class.java) {
            f.transfer(transport = { packet, part ->
                val received = f.pc.transaction { meta("sync.received") }
                val reply = f.server.acceptTransfer(packet, part).payload
                if (received != f.pc.transaction { meta("sync.received") }) { lost = true; throw IOException("lost receipt") }
                reply
            })
        }
        assertTrue(lost); assertEquals(modelJson(profile("worker", "later")), f.pc.read("worker"))
        f.restart(); f.phone.write("assistant", profile("assistant", "after-restart")); f.transfer()
        assertTrue(f.equalRoles())
        assertEquals(modelJson(profile("worker", "later")), f.phone.read("worker"))
        assertEquals(modelJson(profile("assistant", "after-restart")), f.pc.read("assistant"))
        f.assertNoCleartext()
        evidence("loss", "SM01" to "Sending", "SM03" to "Retry", "SM04" to "Sending",
            "SM03" to "Retry", "SM04" to "Sending", "SM02" to "Synced")
    }

    @Test fun revokedPairAndCorruptPacketNeverCommitCredentials() {
        val f = Fixture(); f.transfer(); f.phone.write("orchestrator", profile("orchestrator", "must-not-commit"))
        val before = f.pc.encrypted()
        assertThrows(Exception::class.java) { f.transfer(transport = { packet, part ->
            val body = packet.getString("body")
            packet.put("body", (if (body[0] == 'A') "B" else "A") + body.substring(1))
            f.server.acceptTransfer(packet, part).payload
        }) }
        assertEquals(before, f.pc.encrypted())
        var paired = true
        assertThrows(IllegalArgumentException::class.java) {
            f.transfer(paired = { paired }, transport = { packet, part ->
                val reply = f.server.acceptTransfer(packet, part).payload
                paired = false
                reply
            })
        }
        assertEquals(before, f.pc.encrypted())
        f.transfer(); assertTrue(f.equalRoles()); f.assertNoCleartext()
        evidence("revoked", "SM01" to "Sending", "SM07" to "Retry", "SM04" to "Sending", "SM02" to "Synced")
    }

    @Test fun storageFailureRollsBackModelDataAndExchangeReceiptEvenIfCallerCatches() {
        val f = Fixture(); f.transfer(); f.phone.write("assistant", profile("assistant", "storage-failure"))
        val before = f.pc.encrypted(); val receipt = f.pc.transaction { meta("sync.received") }
        f.pcCipher.failSeal = true
        assertThrows(IllegalStateException::class.java) { f.transfer() }
        assertEquals(before, f.pc.encrypted()); assertEquals(receipt, f.pc.transaction { meta("sync.received") })
        assertThrows(IllegalStateException::class.java) { f.pc.transaction {
            setMeta("test-before-failure", "rollback")
            try { modelSettings.write("orchestrator", profile("orchestrator", "failed")) } catch (_: IllegalStateException) {}
        } }
        assertNull(f.pc.transaction { meta("test-before-failure") })
        f.pcCipher.failSeal = false; f.transfer(); assertTrue(f.equalRoles()); f.assertNoCleartext()
        evidence("storage", "SM01" to "Sending", "SM07" to "Retry", "SM04" to "Sending", "SM02" to "Synced")
    }

    @Test fun unboundOldPeerAndWrongAtRestKeyFailClosedWithoutReplacingData() {
        val f = Fixture(); f.transfer()
        val before = f.pc.encrypted()
        val unbound = SealedPersonalExchange(PersonalStore(JdbcLedger(f.pcFile)))
        assertThrows(IllegalStateException::class.java) { f.transfer(transport = { packet, part ->
            unbound.acceptTransfer(packet, part).payload
        }) }
        assertEquals(before, f.pc.encrypted())
        val wrong = PersonalStore(JdbcLedger(f.pcFile)).also { it.bindModelSettingsCipher(HostCipher()) }
        val error = assertThrows(IllegalStateException::class.java) { wrong.read("assistant") }
        assertNull(error.cause); assertFalse(error.message.orEmpty().contains("private")); assertEquals(before, wrong.encrypted())
        val old = PersonalStore(JdbcLedger(File(temporary.root, "old-peer.sqlite3")))
        // The preceding rejected commit already offered a later sequence. Reach the feature check, not stale-sequence rejection.
        old.transaction { setMeta("sync.sent", f.pc.transaction { meta("sync.offerSequence") }) }
        val legacyPeer = SealedPersonalExchange(old)
        val legacyPair = legacyPeer.saveDirectPairing(f.server.pairDirect(
            JSONObject().put("library", f.pc.libraryId.value).put("phone", f.peer)), f.pc.libraryId, f.peer) { true }
        legacyPeer.copySequenceFloorFrom(f.server, legacyPair, "phone")
        val upgrade = assertThrows(ModelSettingsException::class.java) {
            legacyPeer.transfer(legacyPair, { true }) { packet, part -> f.server.acceptTransfer(packet, part).payload }
        }
        assertEquals("peer_upgrade_required", upgrade.code)
        assertEquals(before, f.pc.encrypted()); f.assertNoCleartext()
    }

    @Test fun actualSqliteWriteFailureRollsBackImportedModelsAndCommittedSequence() {
        val f = Fixture(); f.transfer()
        f.phone.write("orchestrator", profile("orchestrator", "sqlite-failure"))
        val before = f.pc.encrypted()
        val sequence = f.pc.transaction { meta("sync.received") }
        val sql = JdbcLedger(f.pcFile)
        sql.transaction { it.execute("CREATE TRIGGER fail_model_settings BEFORE INSERT ON content_parts " +
            "WHEN NEW.kind='device' AND NEW.id='settings.shared-models.v1' BEGIN SELECT RAISE(ABORT,'model storage failed'); END") }
        try {
            assertThrows(Exception::class.java) { f.transfer() }
            assertEquals(before, f.pc.encrypted())
            assertEquals(sequence, f.pc.transaction { meta("sync.received") })
        } finally { sql.transaction { it.execute("DROP TRIGGER fail_model_settings") } }
        f.transfer()
        assertTrue(f.equalRoles())
        assertEquals(modelJson(profile("orchestrator", "sqlite-failure")), f.pc.read("orchestrator"))
        f.assertNoCleartext()
    }

    @Test fun emptyPairedLibraryAdoptsAllRolesAndOldLostReceiptHasNoModelBaseline() {
        val f = Fixture(); f.transfer()
        // A previous pre-upgrade exchange can have committed without a model baseline.
        f.pc.transaction { setMeta(ModelSettingsSync.LAST_PHONE, null) }
        f.phone.transaction { setMeta("sync.ack", "0") }
        f.transfer()
        assertTrue(f.equalRoles())
        val target = PersonalStore(JdbcLedger(File(temporary.root, "empty.sqlite3"))).also {
            it.bindModelSettingsCipher(HostCipher())
        }
        val empty = SealedPersonalExchange(target)
        val pair = empty.saveDirectPairing(f.server.pairDirect(JSONObject().put("library", f.pc.libraryId.value).put("phone", f.peer)),
            f.pc.libraryId, f.peer) { true }
        // Keep the same authenticated phone identity but move beyond its previous sequence in this fixture.
        target.transaction { setMeta("sync.sent", f.pc.transaction { meta("sync.received") }) }
        empty.copySequenceFloorFrom(f.server, pair, "phone")
        empty.transfer(pair, { true }) { packet, part -> f.server.acceptTransfer(packet, part).payload }
        roles.forEach { assertEquals(f.pc.read(it), target.read(it)) }
        assertNotEquals(f.pc.encrypted(), target.encrypted())
        f.assertNoCleartext()
    }

    @Test fun v1EncryptedModelRecordReadsWithoutRewriteAndExplicitEditWritesCurrentEnvelope() {
        val f = Fixture()
        val legacy = JSONObject(f.pcCipher.open(requireNotNull(f.pc.encrypted()))).put("version", 1).apply { remove("resolved") }
        val ciphertext = f.pcCipher.seal(legacy.toString())
        f.pc.transaction { setMeta(PersonalModelSettings.RECORD, ciphertext) }
        roles.forEach { assertEquals(modelJson(profile(it, "initial")), f.pc.read(it)) }
        assertEquals(ciphertext, f.pc.encrypted())
        f.transfer()
        assertEquals(ciphertext, f.pc.encrypted())
        f.pc.write("orchestrator", profile("orchestrator", "current-envelope"))
        assertEquals(2, JSONObject(f.pcCipher.open(requireNotNull(f.pc.encrypted()))).getInt("version"))
        f.transfer(); f.transfer()
        assertTrue(f.equalRoles())
        f.assertNoCleartext()
    }

    @Test fun sameKeyNewInstanceCanRebindAndWrongKeyKeepsOriginalBindingAndBytes() {
        val f = Fixture()
        val before = f.pc.encrypted()
        val replacement = HostCipher(f.pcCipher.key)
        f.pc.bindModelSettingsCipher(replacement)
        assertEquals(before, f.pc.encrypted())
        assertEquals(modelJson(profile("orchestrator", "initial")), f.pc.read("orchestrator"))
        val rejected = assertThrows(ModelSettingsException::class.java) { f.pc.bindModelSettingsCipher(HostCipher()) }
        assertEquals("cipher_mismatch", rejected.code)
        assertNull(rejected.cause)
        assertEquals(before, f.pc.encrypted())
        // Prove the successful replacement is active and the rejected key did not replace it.
        f.pcCipher.failSeal = true
        f.pc.write("orchestrator", profile("orchestrator", "reopened"))
        assertEquals(modelJson(profile("orchestrator", "reopened")), f.pc.read("orchestrator"))
        f.pcCipher.failSeal = false
        f.transfer(); assertTrue(f.equalRoles()); f.assertNoCleartext()
        evidence("rebind", "SM10" to "Local", "SM11" to "Local")
    }

    @Test fun localSaveAndLostReplyAreNotPeerAcknowledgementAndUnavailableIsExplicit() {
        val local = PersonalStore(JdbcLedger(File(temporary.root, "local.sqlite3")))
        val unavailable = local.status("orchestrator")
        assertEquals("unavailable", unavailable.syncState)
        assertEquals("cipher_unavailable", unavailable.code)
        assertEquals("", unavailable.revision)
        local.bindModelSettingsCipher(HostCipher())
        local.write("orchestrator", profile("orchestrator", "standalone"))
        assertEquals("local", local.status("orchestrator").syncState)
        val f = Fixture()
        assertEquals("pending", f.phone.status("orchestrator").syncState)
        f.transfer()
        assertEquals("synced", f.phone.status("orchestrator").syncState)
        f.phone.write("orchestrator", profile("orchestrator", "awaiting-ack"))
        assertEquals("pending", f.phone.status("orchestrator").syncState)
        assertThrows(IOException::class.java) {
            f.transfer(transport = { packet, part ->
                val before = f.pc.transaction { meta("sync.received") }
                val reply = f.server.acceptTransfer(packet, part).payload
                if (before != f.pc.transaction { meta("sync.received") }) throw IOException("receipt lost")
                reply
            })
        }
        assertEquals("pending", f.phone.status("orchestrator").syncState)
        assertEquals(modelJson(profile("orchestrator", "awaiting-ack")), f.pc.read("orchestrator"))
        f.transfer()
        assertEquals("synced", f.phone.status("orchestrator").syncState)
        val wrong = PersonalStore(JdbcLedger(f.pcFile)).also { it.bindModelSettingsCipher(HostCipher()) }
        assertEquals("unavailable", wrong.status("orchestrator").syncState)
        assertEquals("stored_configuration_unavailable", wrong.status("orchestrator").code)
        assertThrows(ModelSettingsException::class.java) { wrong.read("orchestrator") }
        assertFalse(f.phone.status("orchestrator").toJson().toString().contains("private-key-"))
        f.assertNoCleartext()
    }

    @Test fun perRoleCompareAndSetRejectsStaleSavesButIgnoresAnotherRolesEdit() {
        val f = Fixture(); f.transfer()
        val orchestratorRevision = f.phone.status("orchestrator").revision
        f.phone.write("assistant", profile("assistant", "separate-role"))
        assertEquals(orchestratorRevision, f.phone.status("orchestrator").revision)
        f.phone.transaction { modelSettings.write("orchestrator", profile("orchestrator", "cas"), orchestratorRevision) }
        val before = f.phone.encrypted()
        val rejection = assertThrows(ModelSettingsException::class.java) {
            f.phone.transaction { modelSettings.write("orchestrator", profile("orchestrator", "stale-cas"), orchestratorRevision) }
        }
        assertEquals("revision_conflict", rejection.code)
        assertEquals(before, f.phone.encrypted())
        f.transfer(); assertTrue(f.equalRoles()); f.assertNoCleartext()
    }

    @Test fun staleConflictSelectionFailsAndExplicitResolutionChangesOneCompleteRole() {
        val f = Fixture(); f.transfer()
        val oldRevision = f.phone.status("orchestrator").revision
        f.pc.write("orchestrator", profile("orchestrator", "desktop-choice"))
        f.phone.write("orchestrator", profile("orchestrator", "phone-choice"))
        f.transfer()
        assertEquals("conflict", f.phone.status("orchestrator").syncState)
        val candidate = f.phone.transaction { modelSettings.conflicts("orchestrator").single() }
        assertFalse(candidate.toString().contains("private-key-"))
        assertEquals(modelJson(profile("orchestrator", "phone-choice")), modelJson(candidate.configuration()))
        val before = f.phone.encrypted()
        val rejected = assertThrows(ModelSettingsException::class.java) {
            f.phone.transaction { modelSettings.resolve("orchestrator", candidate.id, oldRevision) }
        }
        assertEquals("revision_conflict", rejected.code)
        assertEquals(before, f.phone.encrypted())
        val revision = f.phone.status("orchestrator").revision
        val saved = f.phone.transaction { modelSettings.resolve("orchestrator", candidate.id, revision) }
        assertEquals("pending", saved.syncState)
        assertTrue(saved.conflictIds.isEmpty())
        assertEquals(modelJson(profile("orchestrator", "phone-choice")), f.phone.read("orchestrator"))
        f.transfer(); f.transfer()
        assertTrue(f.equalRoles())
        assertTrue(f.pc.status("orchestrator").conflictIds.isEmpty())
        assertEquals("synced", f.phone.status("orchestrator").syncState)
        f.assertNoCleartext()
        evidence("resolve", "SM01" to "Sending", "SM06" to "Synced", "SM13" to "Synced", "SM12" to "Local",
            "SM01" to "Sending", "SM02" to "Synced")
    }

    @Test fun threeLibrariesConvergeAndAnOfflineThirdCopyCannotResurrectResolvedCandidates() {
        val f = Fixture(); f.transfer()
        val third = PersonalStore(JdbcLedger(File(temporary.root, "third.sqlite3"))).also { it.bindModelSettingsCipher(HostCipher()) }
        roles.forEach { assertNull(third.read(it)) } // No default seeding on the empty installation.
        val middleServer = SealedPersonalExchange(f.phone)
        val thirdClient = SealedPersonalExchange(third)
        val thirdId = BlobHash.of("third-isolated-phone".toByteArray()).value
        val thirdPair = thirdClient.saveDirectPairing(middleServer.pairDirect(
            JSONObject().put("library", f.phone.libraryId.value).put("phone", thirdId)), f.phone.libraryId, thirdId) { true }
        fun thirdTransfer() = thirdClient.transfer(thirdPair, { true }) { packet, part ->
            assertSealed(packet)
            middleServer.acceptTransfer(packet, part).payload.also(::assertSealed)
        }
        fun converge() { repeat(3) { f.transfer(); thirdTransfer() } }
        fun assertThree() {
            roles.forEach { assertEquals(f.pc.read(it), f.phone.read(it)); assertEquals(f.pc.read(it), third.read(it)) }
            assertNotEquals(f.pc.encrypted(), f.phone.encrypted())
            assertNotEquals(f.phone.encrypted(), third.encrypted())
            assertFalse(PersonalWire.encode(third.snapshot()).toString().contains("private-key-"))
            f.assertNoCleartext()
        }
        thirdTransfer()
        f.pc.write("assistant", profile("assistant", "first-device"))
        third.write("worker", profile("worker", "third-device"))
        converge(); assertThree()
        assertEquals(modelJson(profile("assistant", "first-device")), third.read("assistant"))
        assertEquals(modelJson(profile("worker", "third-device")), f.pc.read("worker"))
        assertEquals(setOf("desktop", "phone"), f.phone.status("orchestrator").confirmedPeers)
        assertEquals("synced", f.phone.status("orchestrator").syncState)

        f.pc.write("orchestrator", profile("orchestrator", "first-choice"))
        third.write("orchestrator", profile("orchestrator", "third-choice"))
        converge(); assertThree()
        val candidate = third.transaction { modelSettings.conflicts("orchestrator").single() }
        val revision = third.status("orchestrator").revision
        assertEquals("pending", third.transaction { modelSettings.resolve("orchestrator", candidate.id, revision) }.syncState)
        // The first library is still offline with the old unresolved candidate when the middle receives resolution.
        thirdTransfer()
        assertTrue(f.pc.status("orchestrator").conflictIds.contains(candidate.id))
        converge(); assertThree()
        for (store in listOf(f.pc, f.phone, third)) {
            assertTrue(store.status("orchestrator").conflictIds.isEmpty())
            assertEquals(modelJson(profile("orchestrator", "third-choice")), store.read("orchestrator"))
            assertEquals("synced", store.status("orchestrator").syncState)
        }
        // A future independent edit with the same old contents must get a fresh conflict identity.
        f.pc.write("orchestrator", profile("orchestrator", "reset-baseline")); converge()
        f.pc.write("orchestrator", profile("orchestrator", "first-choice"))
        third.write("orchestrator", profile("orchestrator", "third-choice"))
        converge(); assertThree()
        val future = third.transaction { modelSettings.conflicts("orchestrator").single() }
        assertNotEquals(candidate.id, future.id)
        assertEquals(modelJson(profile("orchestrator", "third-choice")), modelJson(future.configuration()))
    }

    @Test fun plaintextExportAndDiagnosticLeakNegativeControlsKeepCredentialsOutOfActualRows() {
        val f = Fixture(); f.transfer()
        val value = profile("orchestrator", "never-public")
        assertThrows(IllegalArgumentException::class.java) {
            PersonalPreferences(portable = mapOf("model.orchestrator.key" to "private-key-never-public"))
        }
        val public = PersonalWire.encode(f.pc.snapshot()).put("modelSettings", value)
        assertThrows(IllegalArgumentException::class.java) { PersonalWire.decode(public) }
        val before = f.pc.encrypted()
        val rawFailure = "private-key-raw-cipher-error"
        val failing = object : PersonalModelSettingsCipher {
            override fun open(value: String) = f.pcCipher.open(value)
            override fun seal(value: String): String {
                if (value.contains("\"roles\"")) throw IOException(rawFailure)
                return f.pcCipher.seal(value)
            }
        }
        f.pc.bindModelSettingsCipher(failing)
        val failed = assertThrows(ModelSettingsException::class.java) { f.pc.write("orchestrator", value) }
        assertEquals("encryption_failed", failed.code)
        assertNull(failed.cause)
        assertFalse(failed.stackTraceToString().contains(rawFailure))
        assertEquals(before, f.pc.encrypted())
        f.pc.bindModelSettingsCipher(f.pcCipher)
        fun assertNoCredential(value: String) { assertFalse(value.contains("private-key-")) }
        assertThrows(AssertionError::class.java) { assertNoCredential("private-key-counterexample") }
        for (file in listOf(f.pcFile, f.phoneFile)) JdbcLedger(file).transaction { db ->
            db.rows("SELECT body FROM content_parts WHERE kind='device'").forEach { assertNoCredential(it.single()) }
        }
        f.assertNoCleartext()
    }

    @Test fun optionalJsonEscapesNeverCreateAFalseModelEditAcrossPlatforms() {
        val f = Fixture(); f.transfer()
        val a = JSONObject("{\"plugin\":\"deepseek\",\"label\":\"<\\/script>\\u4e2d\\u6587\",\"key\":\"private-key-escaped\"}")
        val b = JSONObject("{\"key\":\"private-key-escaped\",\"label\":\"</script>中文\",\"plugin\":\"deepseek\"}")
        f.phone.write("assistant", a)
        val ciphertext = f.phone.encrypted()
        f.phone.write("assistant", b)
        assertEquals(ciphertext, f.phone.encrypted())
        f.transfer()
        assertTrue(f.equalRoles())
        assertEquals(modelJson(a), f.pc.read("assistant"))
        f.assertNoCleartext()
    }

    @Test fun canonicalLogicalEqualityIgnoresJsonOrderAndExactOldSequenceReplayDoesNotRewrite() {
        val f = Fixture(); f.transfer()
        val value = f.phone.transaction { modelSettings.read("assistant")!! }
        val reordered = JSONObject().apply { value.keys().asSequence().toList().reversed().forEach { put(it, value.get(it)) } }
        val unchanged = f.phone.encrypted(); f.phone.write("assistant", reordered); assertEquals(unchanged, f.phone.encrypted())
        f.phone.write("assistant", profile("assistant", "replay"))
        val pending = PersonalExchange(f.phone).begin(f.pc.libraryId, f.pairing.identity, f.peer)
        assertFalse(pending.toString().contains("private-key"))
        val first = PersonalExchange(f.pc).accept(pending.request)
        assertFalse(first.toString().contains("private-key"))
        val received = f.pc.encrypted(); val second = PersonalExchange(f.pc).accept(pending.request)
        assertFalse(second.changed); assertEquals(received, f.pc.encrypted())
        PersonalExchange(f.phone).finish(pending, second.payload) { true }
        assertTrue(f.equalRoles()); f.assertNoCleartext()
    }

    companion object {
        private val evidenceDirectory: File = Files.createTempDirectory("model-settings-evidence").toFile()

        // Verify the documented sync state machine here instead of leaving a receipt for a
        // second Gradle task to read.
        @JvmStatic @AfterClass fun verifyEvidence() {
            try {
                val assets = File(requireNotNull(System.getProperty("reduction.webAssets")))
                val repository = assets.parentFile.parentFile.parent
                val process = ProcessBuilder("node",
                    File(repository, "dev/checks/data/src/sync/model-settings.mjs").path,
                    evidenceDirectory.path).redirectErrorStream(true).start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (process.waitFor() != 0) fail("Model settings sync state machine check failed:\n$output")
            } finally {
                evidenceDirectory.deleteRecursively()
            }
        }
    }
}
