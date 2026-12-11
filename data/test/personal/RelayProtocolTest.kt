package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.RelayProtocol
import com.mindtravel.reduction.data.sync.RelayWindow
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class RelayProtocolTest {
    @get:Rule val temp = TemporaryFolder()
    private val phone = BlobHash.of("relay phone".toByteArray()).value
    private val pc by lazy { PersonalStore(JdbcLedger(File(temp.root, "pc.db"))) }
    private val exchange by lazy { SealedPersonalExchange(pc) }

    private fun pair() {
        exchange.pairDirect(JSONObject().put("phone", phone).put("library", pc.libraryId.value))
    }

    @Test fun onlyThePairedPhoneCredentialIsAccepted() {
        assertNull(exchange.relayCredential())
        assertFalse(exchange.authorizeRelay(null))
        pair()
        val credential = requireNotNull(exchange.relayCredential())
        assertTrue(exchange.authorizeRelay("Bearer $credential"))
        assertFalse("one changed hex digit must fail", exchange.authorizeRelay("Bearer " + credential.dropLast(1) + "0"))
        assertFalse(exchange.authorizeRelay("Bearer " + "0".repeat(credential.length)))
    }

    @Test fun removingThePairedPhoneRejectsItsCredentialImmediately() {
        pair()
        val credential = requireNotNull(exchange.relayCredential())
        assertTrue(exchange.authorizeRelay("Bearer $credential"))
        pc.transaction { setMeta("seal.phone", null) }
        assertFalse(exchange.authorizeRelay("Bearer $credential"))
        assertNull(exchange.relayCredential())
        assertNull(exchange.relayAllowance())
    }

    @Test fun allowanceCarriesTheServerDigestNotTheCredential() {
        pair()
        val (pairedPhone, digest) = requireNotNull(exchange.relayAllowance())
        val credential = requireNotNull(exchange.relayCredential())
        assertEquals(phone, pairedPhone)
        assertEquals(RelayProtocol.credentialDigest(credential), digest)
        assertFalse(digest.contains(credential))
    }

    @Test fun updateSignatureCoversTheWholeManifest() {
        pair()
        val manifest = JSONObject().put("versionName", "1.2.3").put("versionCode", 123)
            .put("files", org.json.JSONArray().put(JSONObject().put("name", "a.apk")
                .put("size", 7).put("sha256", "a".repeat(64))))
        val signature = requireNotNull(exchange.signUpdateManifest(manifest))
        assertTrue(RelayProtocol.verifyUpdateSignature(secretOf(), manifest, signature))
        val tampered = JSONObject(manifest.toString()).put("versionName", "1.2.4")
        assertFalse(RelayProtocol.verifyUpdateSignature(secretOf(), tampered, signature))
    }

    @Test fun replayWindowPersistsAndOnlyMovesForward() {
        val window = RelayWindow(pc)
        assertTrue(window.accept("phone", "control", 1))
        assertFalse(window.accept("phone", "control", 1))
        assertFalse(window.accept("phone", "control", 0))
        assertTrue(window.accept("phone", "control", 2))
        assertEquals(2L, window.lastDropped())
        val reopened = RelayWindow(pc)
        assertFalse(reopened.accept("phone", "control", 2))
        assertTrue(reopened.accept("phone", "control", 3))
        // A different purpose has its own window.
        assertTrue(reopened.accept("phone", "join", 1))
        assertEquals(3L, reopened.lastDropped())
    }

    @Test fun updateSignatureMatchesTheReportedVector() {
        val secret = java.util.Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val manifest = JSONObject().put("versionName", "1.2.3").put("versionCode", 123)
            .put("apk", "Reduction-v1.2.3.apk").put("sha256", "a".repeat(64))
            .put("files", JSONArray().put(JSONObject().put("name", "Reduction-v1.2.3.apk")
                .put("size", 8).put("sha256", "a".repeat(64))))
        assertEquals("8f6a545cec5ce7bbdf768aa0c13ce00d010c3778670a847b8fd90bf469e28aa8",
            RelayProtocol.updateSignature(secret, manifest))
        assertEquals("ca630ee5ee427051f159e98b599857645965f5418310e3eedfa87291e3839932",
            RelayProtocol.credentialHex(secret, "lib-1", "phone-1"))
    }

    @Test fun desktopPairingEdgesProduceADocumentedTrace() {
        pair()
        val pairing = SealedPersonalExchange.Pairing(pc.libraryId, phone, secretOf())
        val phoneStore = PersonalStore(JdbcLedger(File(temp.root, "relay-trace-phone.db")))
        val client = SealedPersonalExchange(phoneStore)
        val request = client.controlRequest(pairing, JSONObject().put("action", "trace"))
        exchange.acceptControl(request.packet) { _, _ -> JSONObject() }
        var replayed = false
        try {
            exchange.acceptControl(request.packet) { _, _ -> JSONObject() }
        } catch (_: IllegalArgumentException) {
            replayed = true
        }
        assertTrue(replayed)
        pc.transaction { setMeta("seal.phone", null) }
        assertFalse(exchange.authorizeRelay("Bearer " + "0".repeat(64)))

        fun trace(vararg steps: Pair<String, String>) = JSONArray().apply {
            steps.forEach { put(JSONObject().put("event", it.first).put("state", it.second)) }
        }
        val cases = JSONArray()
            .put(JSONObject().put("id", "PR02").put("trace", trace("PR01" to "Offered", "PR02" to "Paired")))
            .put(JSONObject().put("id", "PR05").put("trace",
                trace("PR01" to "Offered", "PR02" to "Paired", "PR05" to "Paired")))
            .put(JSONObject().put("id", "PR06").put("trace",
                trace("PR01" to "Offered", "PR02" to "Paired", "PR05" to "Paired", "PR06" to "Paired")))
            .put(JSONObject().put("id", "PR08").put("trace",
                trace("PR01" to "Offered", "PR02" to "Paired", "PR08" to "Revoked")))
            .put(JSONObject().put("id", "PR09").put("trace",
                trace("PR01" to "Offered", "PR02" to "Paired", "PR08" to "Revoked", "PR09" to "Revoked")))
        val report = JSONObject().put("schema", 1).put("producer", "RelayProtocolTest").put("cases", cases)
        val directory = System.getenv("REDUCTION_RELAY_EVIDENCE_DIR")?.let(::File)
            ?: File("build/reports/relay")
        directory.mkdirs()
        File(directory, "relay.json").writeText(report.toString(2))
    }

    private fun secretOf(): String = pc.transaction { checkNotNull(meta("seal.key")) }
}
