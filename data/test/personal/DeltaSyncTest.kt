package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.CardBatch
import com.mindtravel.reduction.data.storage.library.CardBatchEntry
import com.mindtravel.reduction.data.storage.library.CardBatchId
import com.mindtravel.reduction.data.storage.library.MemoId
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMemo
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalBaseline
import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.data.sync.PersonalMerge
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.random.Random

/**
 * The delta commit must merge exactly what the full commit would merge, and the desktop must remember the
 * phone's real image (never the stand-in it built from its own rows) for a later lost-receipt merge.
 */
class DeltaSyncTest {
    @get:Rule val temporary = TemporaryFolder()
    private val phone by lazy { PersonalStore(JdbcLedger(File(temporary.root, "phone.sqlite"))) }
    private val desktop by lazy { PersonalStore(JdbcLedger(File(temporary.root, "desktop.sqlite"))) }
    private val peer = BlobHash.of("phone public identity".toByteArray()).value
    private val client by lazy { SealedPersonalExchange(phone) }
    private val server by lazy { SealedPersonalExchange(desktop) }
    private val pairing by lazy {
        val reply = server.pairDirect(JSONObject().put("library", desktop.libraryId.value).put("phone", peer))
        client.saveDirectPairing(reply, desktop.libraryId, peer) { true }
    }
    private val phoneSide by lazy { PersonalExchange(phone) }
    private val desktopSide by lazy { PersonalExchange(desktop) }

    /** The desktop's commit modes, in order, so a test can tell which commit form travelled. */
    private val actions = mutableListOf<String>()

    private fun roundTrip(): PersonalExchange.Applied =
        client.transfer(pairing, { true }) { packet, part ->
            val response = server.acceptTransfer(JSONObject(packet.toString()), part)
            response.traffic?.let { actions += it.mode }
            response.payload
        }

    private fun lastPhone() = PersonalBaseline.decode(JSONObject(checkNotNull(desktop.transaction { meta("sync.lastPhone") })))

    @Test fun editedRoundsTravelAsDeltasAndConverge() {
        val ids = (0 until 40).map { CardId("card-$it") }
        phone.transaction { ids.forEach { put(Card(it, "卡 ${it.value}", document = "正文 ${it.value}")) } }
        assertEquals("full", roundTrip().traffic?.mode)

        phone.transaction { put(card(ids[3])!!.copy(document = "phone edit")) }
        val phoneEdit = roundTrip()
        assertEquals("delta", phoneEdit.traffic?.mode)
        assertEquals(1, phoneEdit.traffic?.sentRecords)
        assertEquals(0, phoneEdit.traffic?.receivedRecords)
        assertEquals(listOf("full", "delta"), actions)

        desktop.transaction { put(card(ids[7])!!.copy(document = "desktop edit")) }
        desktop.deleteCard(ids[9])
        val desktopEdit = roundTrip()
        assertEquals("delta", desktopEdit.traffic?.mode)
        assertEquals(0, desktopEdit.traffic?.sentRecords)
        assertEquals(2, desktopEdit.traffic?.receivedRecords)
        assertEquals("desktop edit", phone.card(ids[7])!!.document)
        assertNull(phone.card(ids[9]))
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    @Test fun cardBatchesTravelAndAnUndoOnEitherSideIsKept() {
        val id = CardId("batched")
        desktop.transaction { put(Card(id, "卡", document = "新")) }
        val batch = CardBatchId("batch-1")
        desktop.transaction {
            put(CardBatch(batch, "{\"kind\":\"assistant\"}", 1L,
                listOf(CardBatchEntry(id, Card(id, "卡", document = "旧"), card(id)!!.lifecycleRevision()))))
        }
        roundTrip()
        assertEquals(desktop.transaction { cardBatch(batch) }, phone.transaction { cardBatch(batch) })
        phone.transaction { put(cardBatch(batch)!!.let { it.copy(entries = it.entries.map { e -> e.copy(undone = true) }) }) }
        assertEquals("delta", roundTrip().traffic?.mode)
        assertTrue(desktop.transaction { cardBatch(batch) }!!.entries.single().undone)
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    @Test fun aLibraryWithoutBatchesKeepsTheEarlierWireShape() {
        phone.transaction { put(Card(CardId("plain"), "卡")) }
        val wire = PersonalWire.encodeCatalog(phone.snapshot())
        assertFalse(wire.has("batches"))
        assertEquals(phone.snapshot().copy(blobs = emptyMap()), PersonalWire.decodeCatalog(wire))
    }

    @Test fun oldPhoneIgnoresTheDeltaOfferAndKeepsSendingTheFullImage() {
        val id = CardId.new()
        phone.transaction { put(Card(id, "old phone", document = "v1")) }
        roundTrip()
        phone.transaction { put(card(id)!!.copy(document = "v2")) }
        // An old phone reads only `missing` and `state` from the offer reply and always commits the full image.
        val pending = phoneSide.begin(desktop.libraryId, pairing.identity, peer)
        val accepted = desktopSide.accept(pending.request)
        assertEquals("full", accepted.traffic?.mode)
        phoneSide.finish(pending, accepted.payload) { true }
        assertEquals("v2", desktop.card(id)!!.document)
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    @Test fun phoneFallsBackToTheFullImageWhenTheDesktopCannotRebuildIt() {
        val id = CardId.new()
        phone.transaction { put(Card(id, "fallback", document = "v1")) }
        roundTrip()
        // The desktop has no agreed baseline yet, as right after upgrading from a version that never stored it.
        desktop.transaction { setMeta("sync.agreed", null) }
        phone.transaction { put(card(id)!!.copy(document = "v2")) }
        actions.clear()
        assertEquals("fallback", roundTrip().traffic?.mode)
        assertEquals(listOf("fallback:no-agreed-baseline", "full"), actions)
        assertEquals("v2", desktop.card(id)!!.document)
        phone.transaction { put(card(id)!!.copy(document = "v3")) }
        assertEquals("delta", roundTrip().traffic?.mode)
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    @Test fun everyRejectedDeltaLeavesTheDesktopUnchanged() {
        val id = CardId.new()
        phone.transaction { put(Card(id, "reject", document = "v1")) }
        roundTrip()
        phone.transaction { put(card(id)!!.copy(document = "v2")) }
        val pending = phoneSide.begin(desktop.libraryId, pairing.identity, peer)
        val good = phoneSide.deltaRequest(pending)
        fun tampered(edit: JSONObject.() -> Unit) = JSONObject(good.toString()).apply(edit)
        val other = BlobHash.of("other".toByteArray()).value
        val cases = listOf(
            tampered { put("sentDigest", other) } to "sent-image",
            tampered { put("baseDigest", other) } to "baseline",
            tampered { put("ack", getLong("ack") - 1) } to "receipt",
            // Leaving out a changed record makes the rebuilt image differ from the phone's digest.
            tampered { getJSONObject("delta").put("cards", JSONArray()) } to "sent-image")
        val keys = listOf("sync.received", "sync.lastPhone", "sync.agreed")
        val before = desktop.snapshot()
        val receipts = desktop.transaction { keys.map { meta(it) } }
        for ((request, reason) in cases) {
            val answer = desktopSide.acceptDelta(request) { fail("A rejected delta must not install originals"); emptySet() }
            assertNull(answer.catalog)
            assertEquals(setOf("full"), answer.result.payload.keys().asSequence().toSet())
            assertEquals("fallback:$reason", answer.result.traffic?.mode)
            assertEquals(before, desktop.snapshot())
            assertEquals(receipts, desktop.transaction { keys.map { meta(it) } })
        }
        val accepted = desktopSide.acceptDelta(good) { pending.sent.referencedBlobs() }
        phoneSide.finish(pending, phoneSide.expandDelta(pending, accepted.result.payload)) { true }
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    @Test fun desktopEditSurvivesALostDeltaReceipt() {
        val mine = CardId.new()
        val theirs = CardId.new()
        phone.transaction { put(Card(mine, "phone card", document = "base")); put(Card(theirs, "desktop card", document = "base")) }
        roundTrip()
        phone.transaction { put(card(mine)!!.copy(document = "phone edit")) }
        desktop.transaction { put(card(theirs)!!.copy(document = "desktop edit")) }
        val pending = phoneSide.begin(desktop.libraryId, pairing.identity, peer)
        assertNotNull(desktopSide.acceptDelta(phoneSide.deltaRequest(pending)) { pending.sent.referencedBlobs() }.catalog)
        // The phone's real image: its copy of the desktop card is still "base", not the desktop's edit used as a stand-in.
        assertEquals(PersonalBaseline.from(pending.sent), lastPhone())
        // The reply never arrives. The phone keeps its old baseline and commits again; the desktop merges from lastPhone.
        actions.clear()
        assertEquals("fallback", roundTrip().traffic?.mode)
        assertEquals(listOf("fallback:receipt", "full"), actions)
        assertEquals("desktop edit", desktop.card(theirs)!!.document)
        assertEquals("desktop edit", phone.card(theirs)!!.document)
        assertEquals("phone edit", desktop.card(mine)!!.document)
        assertTrue(desktop.snapshot().conflicts.isEmpty())
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    @Test fun wrongDeltaReplyFailsTheRoundAndTheNextCommitIsFull() {
        val id = CardId.new()
        phone.transaction { put(Card(id, "state", document = "v1")) }
        roundTrip()
        desktop.transaction { put(card(id)!!.copy(document = "desktop")) }
        val pending = phoneSide.begin(desktop.libraryId, pairing.identity, peer)
        val reply = desktopSide.acceptDelta(phoneSide.deltaRequest(pending)) { pending.sent.referencedBlobs() }.result.payload
        val corrupted = JSONObject(reply.toString())
        corrupted.getJSONObject("delta").put("cards", JSONArray())
        assertThrows(IllegalStateException::class.java) { phoneSide.expandDelta(pending, corrupted) }
        assertEquals("v1", phone.card(id)!!.document)
        actions.clear()
        assertEquals("full", roundTrip().traffic?.mode)
        assertEquals(listOf("full"), actions)
        assertEquals("desktop", phone.card(id)!!.document)
        phone.transaction { put(card(id)!!.copy(document = "again")) }
        assertEquals("delta", roundTrip().traffic?.mode)
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    /**
     * Property: on random edits, deletions and conflicts from both sides, with edits during transfer and lost
     * replies, an accepted delta leaves the desktop exactly where the full merge of the phone's whole image would,
     * with the same conflicts; lastPhone is the phone's real image and the rebuilt reply equals the merge result.
     * A rejected delta changes nothing.
     */
    @Test fun deltaMergeEqualsFullMergeOnRandomEditsAndKeepsTheRealPhoneImage() {
        var deltas = 0
        var lost = 0
        for (seed in 1..20) {
            val rnd = Random(seed)
            val phoneStore = PersonalStore(JdbcLedger(File(temporary.root, "p$seed.sqlite")))
            val desktopStore = PersonalStore(JdbcLedger(File(temporary.root, "d$seed.sqlite")))
            val reply = SealedPersonalExchange(desktopStore)
                .pairDirect(JSONObject().put("library", desktopStore.libraryId.value).put("phone", peer))
            val pair = SealedPersonalExchange(phoneStore).saveDirectPairing(reply, desktopStore.libraryId, peer) { true }
            val p = PersonalExchange(phoneStore)
            val d = PersonalExchange(desktopStore)
            val pool = (0 until 12).map { "id-$seed-$it" }
            fun desktopMeta(key: String): String? = desktopStore.transaction { meta(key) }
            repeat(8) { round ->
                val at = "seed $seed round $round"
                randomEdits(phoneStore, rnd, pool, "p$round")
                randomEdits(desktopStore, rnd, pool, "d$round")
                val pending = p.begin(desktopStore.libraryId, pair.identity, peer)
                val before = desktopStore.transaction { catalog() }
                val receivedBefore = desktopMeta("sync.received")
                val claimed = PersonalBaseline.decode(pending.request.getJSONObject("base"))
                val answer = d.acceptDelta(p.deltaRequest(pending)) { pending.sent.referencedBlobs() }
                val response = if (answer.catalog == null) {
                    assertEquals(at, before, desktopStore.transaction { catalog() })
                    assertEquals(at, receivedBefore, desktopMeta("sync.received"))
                    d.accept(pending.request).payload
                } else {
                    deltas++
                    val expected = PersonalMerge.mergeCatalog(claimed, before, pending.sent)
                    val after = desktopStore.transaction { catalog() }
                    assertEquals(at, expected, after)
                    assertEquals(at, expected.conflicts, after.conflicts)
                    assertEquals(at, PersonalBaseline.from(pending.sent), PersonalBaseline.decode(JSONObject(checkNotNull(desktopMeta("sync.lastPhone")))))
                    assertEquals(at, PersonalBaseline.from(expected), PersonalBaseline.decode(JSONObject(checkNotNull(desktopMeta("sync.agreed")))))
                    p.expandDelta(pending, answer.result.payload).also {
                        assertEquals(at, expected, PersonalWire.decodeCatalog(it.getJSONObject("snapshot")))
                    }
                }
                if (rnd.nextInt(4) == 0) randomEdits(phoneStore, rnd, pool, "during$round")
                if (rnd.nextInt(5) == 0) lost++ else p.finish(pending, response) { true }
            }
            // Whatever happened, plain exchanges converge.
            repeat(3) {
                val pending = p.begin(desktopStore.libraryId, pair.identity, peer)
                p.finish(pending, d.accept(pending.request).payload) { true }
            }
            assertEquals("seed $seed", desktopStore.snapshot(), phoneStore.snapshot())
        }
        assertTrue("deltas=$deltas", deltas > 40)
        assertTrue("lost=$lost", lost > 0)
    }

    private fun randomEdits(store: PersonalStore, rnd: Random, pool: List<String>, tag: String) =
        repeat(1 + rnd.nextInt(4)) { step ->
            val id = pool[rnd.nextInt(pool.size)]
            val text = "$tag-$step"
            store.transaction {
                when (rnd.nextInt(8)) {
                    0, 1 -> put(Card(CardId(id), "card $id", document = text, updatedAt = rnd.nextLong(1, 1000)))
                    2 -> card(CardId(id))?.let { put(it.copy(purpose = text)) }
                    3 -> if (card(CardId(id)) != null) deleteCard(CardId(id))
                    4 -> put(PersonalMessage(MessageId(id), "user", text, rnd.nextLong(1, 1000)))
                    5 -> if (message(MessageId(id)) != null) deleteMessage(MessageId(id))
                    6 -> put(PersonalMemo(MemoId(id), text))
                    else -> setPreferences(preferences().copy(language = if (rnd.nextBoolean()) "zh" else "en"))
                }
            }
        }
}
