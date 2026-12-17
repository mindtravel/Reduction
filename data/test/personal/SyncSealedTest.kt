package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class SyncSealedTest {
    @get:Rule val temp = TemporaryFolder()
    private val phone by lazy { PersonalStore(JdbcLedger(File(temp.root,"phone.db"))) }
    private val pc by lazy { PersonalStore(JdbcLedger(File(temp.root,"pc.db"))) }
    private val identity = BlobHash.of("test-only phone".toByteArray()).value
    private fun direct(): SealedPersonalExchange.Pairing {
        val request = JSONObject().put("phone",identity).put("library",pc.libraryId.value)
        val server = SealedPersonalExchange(pc)
        val reply = server.pairDirect(request)
        return SealedPersonalExchange(phone).saveDirectPairing(reply,pc.libraryId,identity) { true }
    }

    @Test fun controlPacketsAreSeparateAndAnObservedRequestCannotBeReplayedAfterRestart() {
        val pair=direct()
        val client=SealedPersonalExchange(phone)
        val server=SealedPersonalExchange(pc)
        val request=client.controlRequest(pair,JSONObject().put("action","private fixture"))
        var calls=0
        val response=server.acceptControl(request.packet) { authenticated, payload ->
            calls++
            assertEquals(pair.identity,authenticated)
            assertEquals(server.desktopControlIdentity(),authenticated)
            assertEquals("private fixture",payload.getString("action"))
            JSONObject().put("receipt","complete")
        }
        assertEquals("complete",client.controlReply(request,response).getString("receipt"))
        assertThrows(Exception::class.java) { SealedPersonalExchange(pc).acceptControl(request.packet) { _,_ -> calls++;JSONObject() } }
        assertThrows(Exception::class.java) { server.acceptTransfer(request.packet, false) }
        client.transfer(pair, { true }) { packet, part ->
            assertThrows(Exception::class.java) { server.acceptControl(packet) { _, _ -> calls++; JSONObject() } }
            server.acceptTransfer(packet, part).payload
        }
        assertThrows(Exception::class.java) { client.controlReply(client.controlRequest(pair,JSONObject()),response) }
        assertEquals(1,calls)
    }

    @Test fun relayOnlySeesAuthenticatedCiphertextAndCannotSubstituteAnEndpointOrResponse() {
        val pair = direct()
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(pc)
        val marker = "personal canary 5a8b"
        phone.transaction { put(Card(CardId("card"),"paper",document=marker)) }
        val before = pc.snapshot()
        val other = PersonalStore(JdbcLedger(File(temp.root, "other.db")), pc.libraryId)
        val impostor = SealedPersonalExchange(other)
        impostor.pairDirect(JSONObject().put("phone", identity).put("library", pc.libraryId.value))
        assertThrows(Exception::class.java) {
            client.transfer(pair, { true }) { packet, _ -> packet }
        }
        client.transfer(pair, { true }) { packet, part ->
            val bytes = Base64.getDecoder().decode(packet.getString("body"))
            assertFalse(String(bytes, Charsets.ISO_8859_1).contains(marker))
            assertEquals(setOf("protocol", "sequence", "nonce", "body"), packet.keys().asSequence().toSet())
            val bad = JSONObject(packet.toString())
            bytes[0] = (bytes[0].toInt() xor 1).toByte()
            bad.put("body", Base64.getEncoder().encodeToString(bytes))
            assertThrows(Exception::class.java) { server.acceptTransfer(bad, part) }
            assertThrows(Exception::class.java) { server.acceptTransfer(PersonalWire.encode(phone.snapshot()), part) }
            assertThrows(Exception::class.java) { impostor.acceptTransfer(packet, part) }
            assertEquals(before, pc.snapshot())
            server.acceptTransfer(packet, part).payload.also { assertFalse(it.toString().contains(marker)) }
        }
        assertEquals(marker,pc.card(CardId("card"))!!.document)
        assertEquals(pc.snapshot(),phone.snapshot())
        assertFalse(PersonalWire.encode(pc.snapshot()).toString().contains(pair.secret))
        assertFalse(PersonalWire.encode(phone.snapshot()).toString().contains(pair.secret))
    }

    @Test fun downloadProgressCountsVerifiedStagingOnceAndExcludesCommittedCache() {
        val pair = direct()
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(pc)
        val card = CardId("progress")
        pc.transaction { put(Card(card, "Progress fixture")) }
        val cached = pc.attach(card, "cached.txt", "text/plain", "cached".byteInputStream())
        client.transfer(pair, { true }) { packet, part -> server.acceptTransfer(packet, part).payload }
        val originals = (1..2).map { n ->
            pc.attach(card, "original-$n.txt", "text/plain", "original $n".byteInputStream())
        }
        pc.attach(card, "duplicate.txt", "text/plain", "original 1".byteInputStream())
        var connected = true
        val progress = mutableListOf<SealedPersonalExchange.DownloadProgress>()
        fun record(update: SealedPersonalExchange.DownloadProgress) {
            assertEquals(listOf(cached), phone.listAttachments(card))
            progress += update
        }
        val send = { packet: JSONObject, part: Boolean -> server.acceptTransfer(packet, part).payload }
        assertThrows(IllegalArgumentException::class.java) {
            client.transfer(pair, { connected }, { update ->
                record(update)
                if (update.verifiedOriginals == 1) connected = false
            }, send)
        }
        assertEquals(listOf(SealedPersonalExchange.DownloadProgress(0, 2), SealedPersonalExchange.DownloadProgress(1, 2)), progress)
        connected = true
        progress.clear()
        assertFalse(client.transfer(pair, { connected }, ::record, send).more)
        assertEquals(listOf(SealedPersonalExchange.DownloadProgress(1, 2), SealedPersonalExchange.DownloadProgress(2, 2)), progress)
        originals.forEachIndexed { i, ref ->
            assertArrayEquals("original "+(i+1).toString(), ("original "+(i+1)).toByteArray(),
                phone.openOriginal(ref.id).use { it.readBytes() })
        }
        progress.clear()
        client.transfer(pair, { true }, { progress += it }) { packet, part ->
            assertFalse("cached originals were transferred again", part)
            send(packet, part)
        }
        assertEquals(listOf(SealedPersonalExchange.DownloadProgress(0, 0)), progress)
    }

    @Test fun sidesThatAlreadyAgreeDoNotSendTheirWholeLibraryAgain() {
        val pair = direct()
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(pc)
        pc.transaction { put(Card(CardId("agreed"), "Agreed fixture")) }
        var packets = 0
        val send = { packet: JSONObject, part: Boolean -> packets++; server.acceptTransfer(packet, part).payload }
        client.transfer(pair, { true }, send)
        assertEquals(2, packets)
        packets = 0
        val quiet = client.transfer(pair, { true }, send)
        assertEquals("only the offer travels", 1, packets)
        assertFalse(quiet.changed || quiet.more)
        // A change on either side brings the full exchange back, after any number of quiet rounds.
        phone.transaction { put(Card(CardId("from-phone"), "Phone fixture")) }
        packets = 0
        client.transfer(pair, { true }, send)
        assertEquals(2, packets)
        assertNotNull(pc.transaction { catalog().cards[CardId("from-phone")] })
        pc.transaction { put(Card(CardId("from-pc"), "Computer fixture")) }
        assertTrue(client.transfer(pair, { true }, send).changed)
        assertNotNull(phone.transaction { catalog().cards[CardId("from-pc")] })
    }

    @Test fun invitationCanBeRedeemedOnceAndALostReplyCannotRepeatAuthorization() {
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(pc)
        assertFalse(server.hasPendingInvitation())
        val code = server.issueInvitation()
        assertTrue(server.hasPendingInvitation())
        val request = client.requestInvitation(code,pc.libraryId,identity)
        var grants = 0
        val wrong = client.requestInvitation("ff".repeat(16),pc.libraryId,identity)
        assertThrows(Exception::class.java) { server.acceptInvitation(wrong.packet) { grants++ } }
        assertTrue(server.hasPendingInvitation())
        val reply = server.acceptInvitation(request.packet) { grants++ }
        assertFalse(server.hasPendingInvitation())
        assertEquals(reply.toString(),server.acceptInvitation(request.packet) { grants++ }.toString())
        assertThrows(Exception::class.java) {
            server.acceptInvitation(client.requestInvitation(code,pc.libraryId,identity).packet) { grants++ }
        }
        assertThrows(Exception::class.java) { client.finishInvitation(request,request.packet) { true } }
        val pair = client.finishInvitation(request,reply) { true }
        assertEquals(1,grants)
        assertEquals(pair.identity,client.pairing(pc.libraryId,identity)?.identity)
        assertFalse(reply.toString().contains(pair.secret))
        server.cancelInvitation()
        assertThrows(Exception::class.java) { server.acceptInvitation(request.packet) { grants++ } }
        server.issueInvitation()
        server.cancelInvitation()
        assertFalse(server.hasPendingInvitation())
    }

    @Test fun firstPairRequiresDirectConfirmationAndCannotBeOverwritten() {
        val client = SealedPersonalExchange(phone)
        assertNull(client.pairing(pc.libraryId,identity))
        val server = SealedPersonalExchange(pc)
        val req = JSONObject().put("phone",identity).put("library",pc.libraryId.value)
        val reply = server.pairDirect(req)
        assertThrows(IllegalArgumentException::class.java) {
            client.saveDirectPairing(reply,pc.libraryId,identity) { false }
        }
        assertNull(client.pairing(pc.libraryId,identity))
        val pair = direct()
        assertEquals(pair,client.pairing(pc.libraryId,identity))
        assertEquals(reply.getString("key"), server.pairDirect(req).getString("key"))
        assertThrows(IllegalArgumentException::class.java) {
            server.pairDirect(req.put("phone",BlobHash.of("other".toByteArray()).value))
        }
        assertThrows(IllegalArgumentException::class.java) {
            client.saveDirectPairing(JSONObject(reply.toString()).put("key",Base64.getEncoder().encodeToString(ByteArray(32))),
                pc.libraryId,identity) { true }
        }
        assertEquals(pair,client.pairing(pc.libraryId,identity))
    }

    @Test fun desktopApprovedReinstallStartsAtSequenceOneAndKeepsDesktopContent() {
        val oldDevice = SealedPersonalExchange(phone)
        val oldPair = direct()
        val server = SealedPersonalExchange(pc)
        val card = CardId.new()
        pc.transaction { put(Card(card, "before reinstall", document = "existing desktop document")) }
        val bytes = ByteArray(140003) { (it * 19).toByte() }
        val file = pc.attach(card, "original.bin", "application/octet-stream", bytes.inputStream())
        repeat(3) { oldDevice.transfer(oldPair, { true }) { packet, part -> server.acceptTransfer(packet, part).payload } }
        val oldPacket = oldDevice.controlRequest(oldPair, JSONObject()).packet
        val desktopBefore = pc.snapshot()
        val freshStore = PersonalStore(JdbcLedger(File(temp.root, "fresh.db")))
        val fresh = SealedPersonalExchange(freshStore)
        val nextPhone = BlobHash.of("reinstalled".toByteArray()).value
        val ordinary = fresh.requestInvitation(server.issueInvitation(), pc.libraryId, nextPhone)
        assertThrows(IllegalArgumentException::class.java) { server.acceptInvitation(ordinary.packet) { fail() } }
        assertThrows(IllegalArgumentException::class.java) { server.issueInvitation("0".repeat(64)) }
        val peer = BlobHash.of(oldPair.identity.toByteArray()).value
        val cancelled = fresh.requestInvitation(server.issueInvitation(peer), pc.libraryId, nextPhone)
        server.cancelInvitation()
        assertThrows(IllegalArgumentException::class.java) { server.acceptInvitation(cancelled.packet) { fail() } }
        val code = server.issueInvitation(peer)
        assertEquals(oldPair.identity, server.desktopControlIdentity())
        val request = fresh.requestInvitation(code, pc.libraryId, nextPhone)
        var authorized = ""
        // Simulate a permissions write failing after replacement. Replaying this request must recover.
        assertThrows(IllegalStateException::class.java) { server.acceptInvitation(request.packet) { error("write failed") } }
        val stranger = fresh.requestInvitation(code, pc.libraryId, BlobHash.of("different".toByteArray()).value)
        assertThrows(IllegalArgumentException::class.java) { server.acceptInvitation(stranger.packet) { fail() } }
        val reply = server.acceptInvitation(request.packet) { authorized = it }
        assertEquals(reply.toString(), server.acceptInvitation(request.packet) { fail("duplicate grant") }.toString())
        val newPair = fresh.finishInvitation(request, reply) { true }
        assertEquals(newPair.identity, authorized)
        assertNotEquals(oldPair.identity, newPair.identity)
        assertEquals(desktopBefore, pc.snapshot())
        assertThrows(Exception::class.java) { server.acceptControl(oldPacket) { _, _ -> fail("old phone still authorized"); JSONObject() } }
        assertThrows(Exception::class.java) { oldDevice.transfer(oldPair, { true }) { packet, part -> server.acceptTransfer(packet, part).payload } }
        fresh.transfer(newPair, { true }) { packet, part -> server.acceptTransfer(packet, part).payload }
        assertEquals("1",freshStore.transaction { meta("sync.ack") })
        assertEquals(pc.libraryId, freshStore.libraryId)
        assertEquals(desktopBefore, freshStore.snapshot())
        assertArrayEquals(bytes,freshStore.openOriginal(file.id).use { it.readBytes() })
    }
}
