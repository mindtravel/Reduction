package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalPreferences
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.prompt.PromptLibrary
import com.mindtravel.reduction.runtime.api.prompt.PromptVersion
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class SyncExchangeTest {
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
    private fun begin() = PersonalExchange(phone).begin(desktop.libraryId, pairing.identity, peer)
    private fun roundTrip(afterCommit: ((JSONObject) -> Unit)? = null): PersonalExchange.Applied =
        client.transfer(pairing, { true }) { packet, part ->
            val before = desktop.transaction { meta("sync.received") }
            val response = server.acceptTransfer(JSONObject(packet.toString()), part)
            if (afterCommit != null && before != desktop.transaction { meta("sync.received") }) afterCommit(packet)
            response.payload
        }

    private fun PersonalStore.promptLibrary() =
        preferences().portable["prompt.library"]?.let(PromptLibrary::fromPortable) ?: PromptLibrary()

    private fun PersonalStore.setPromptLibrary(value: PromptLibrary) = transaction {
        val current = preferences()
        setPreferences(current.copy(portable = current.portable + ("prompt.library" to value.portableText())))
    }

    @Test fun pairedPhoneRetainsDraftsAndAdoptsTheDesktopPromptSelection() {
        val phoneDraft = PromptVersion("phone-draft", "phone-model", "phone text")
        phone.setPromptLibrary(PromptLibrary(listOf(phoneDraft), phoneDraft.id))
        assertEquals(phoneDraft, phone.promptLibrary().forAssistant())

        roundTrip()
        assertNull(phone.promptLibrary().forAssistant())
        assertEquals(listOf(phoneDraft), desktop.promptLibrary().versions)

        val desktopVersion = PromptVersion("shared-id", "desktop-model", "desktop text")
        val phoneVersion = PromptVersion(desktopVersion.id, "phone-model", "different text")
        desktop.setPromptLibrary(PromptLibrary(listOf(desktopVersion, phoneDraft), desktopVersion.id))
        phone.setPromptLibrary(PromptLibrary(listOf(phoneVersion, phoneDraft), phoneVersion.id))
        roundTrip()
        assertEquals(desktopVersion, phone.promptLibrary().forAssistant())
        assertTrue(phone.promptLibrary().versions.any { it.text == phoneVersion.text && it.model == phoneVersion.model })

        phone.setPromptLibrary(phone.promptLibrary().copy(assistantId = phoneDraft.id))
        repeat(2) { roundTrip() }
        assertEquals(desktopVersion, desktop.promptLibrary().forAssistant())
        assertEquals(desktop.promptLibrary(), phone.promptLibrary())
        assertEquals(3, desktop.promptLibrary().versions.size)
    }

    @Test fun desktopCanSwitchOffThePromptWhilePhoneSavesADraftDuringTransfer() {
        val official = PromptVersion("official", "model", "official text")
        val draft = PromptVersion("draft", "model", "new phone draft")
        desktop.setPromptLibrary(PromptLibrary(listOf(official), official.id))
        roundTrip()

        desktop.setPromptLibrary(desktop.promptLibrary().copy(assistantId = ""))
        val localCard = CardId.new()
        var commit: JSONObject? = null
        val applied = roundTrip { packet ->
            commit = packet
            phone.transaction { put(Card(localCard, "new phone card")) }
            phone.setPromptLibrary(PromptLibrary(listOf(official, draft), draft.id))
        }
        assertTrue(applied.more)
        assertNull(phone.promptLibrary().forAssistant())
        assertEquals(listOf(official, draft), phone.promptLibrary().versions)
        assertNotNull(phone.card(localCard))
        assertThrows(Exception::class.java) { server.acceptTransfer(requireNotNull(commit), false) }

        repeat(2) { roundTrip() }
        assertEquals(phone.snapshot(), desktop.snapshot())
        assertNull(desktop.promptLibrary().forAssistant())
        assertEquals(listOf(official, draft), desktop.promptLibrary().versions)
    }

    @Test fun offlineRenameAndUnmountedPdfSurviveTwoExchanges() {
        val id = CardId.new()
        phone.transaction { put(Card(id, "初稿")) }
        roundTrip()
        val bytes = ByteArray(1024 * 1024 + 13) { (it * 17).toByte() }
        val attachment = desktop.attach(id, "参考.pdf", "application/pdf", bytes.inputStream())
        phone.renameCard(id, "定稿")
        repeat(2) { roundTrip() }
        for (store in listOf(phone, desktop)) {
            val card = store.card(id)!!
            assertEquals("定稿", card.title)
            assertEquals(listOf(attachment), card.attachments)
            assertArrayEquals(bytes, store.openOriginal(attachment.id).use { it.readBytes() })
            assertTrue(store.snapshot().conflicts.isEmpty())
        }
    }

    @Test fun batchRenameKeepsIndependentNamesAndStableIds() {
        val a = CardId.new()
        val b = CardId.new()
        phone.transaction { put(Card(a, "A")) }
        desktop.transaction { put(Card(b, "B", document = "existing B")) }
        roundTrip()
        phone.transaction { renameCard(a, "B"); renameCard(a, "C") }
        roundTrip()
        desktop.transaction { put(Card(CardId.new(), "C", document = "new C")) }
        roundTrip()
        assertEquals("C", desktop.card(a)!!.title)
        assertEquals(Card(b, "B", document = "existing B"), desktop.card(b))
        assertEquals(2, phone.findByTitle("C").size)
        assertEquals(phone.snapshot(), desktop.snapshot())
    }

    @Test fun changedPairingDuringTransferKeepsTheReceivingLibraryIntact() {
        val id = CardId.new()
        desktop.transaction { put(Card(id, "two files")) }
        desktop.attach(id, "first.txt", "text/plain", "first".byteInputStream())
        desktop.attach(id, "last.pdf", "application/pdf", "last".byteInputStream())
        phone.transaction { put(Card(CardId.new(), "phone only")) }
        val before = phone.snapshot()
        var connected = true
        assertThrows(IllegalArgumentException::class.java) {
            client.transfer(pairing, { connected }) { packet, part ->
                server.acceptTransfer(packet, part).payload.also { if (part) connected = false }
            }
        }
        assertEquals(before, phone.snapshot())
        assertNull(phone.transaction { meta("sync.ack") })
        assertNull(phone.transaction { meta("sync.desktop") })
        roundTrip()
        assertEquals(desktop.snapshot(), phone.snapshot())
    }

    @Test fun oldLinkStaysWithOriginalWhenAnEarlierIdReusesThePath() {
        val original = CardId("z-original")
        val replacement = CardId("a-replacement")
        desktop.transaction { put(Card(original, "old")) }
        roundTrip()
        desktop.transaction {
            renameCard(original, "new")
            put(Card(replacement, "old"))
        }
        roundTrip()
        assertEquals(original.value, phone.transaction { meta("card-link:path:old") })
        assertEquals(original, phone.findByTitle("new").single().id)
        assertEquals(replacement, phone.findByTitle("old").single().id)
    }

    @Test fun lostAckReplayAndEditingDuringTransferConvergeWithoutExtraCopies() {
        val id = CardId.new()
        val createdDuring = CardId.new()
        phone.transaction { put(Card(id, "original", document = "base")) }
        roundTrip()
        phone.transaction { put(card(id)!!.copy(document = "phone edit")) }
        desktop.transaction { put(card(id)!!.copy(document = "desktop edit")) }
        var lostCommit: JSONObject? = null
        assertThrows(IOException::class.java) {
            roundTrip { packet ->
                lostCommit = packet
                throw IOException("Commit response lost after successful transfer")
            }
        }
        val committed = requireNotNull(lostCommit)
        repeat(10) { assertThrows(Exception::class.java) { server.acceptTransfer(committed, false) } }
        assertEquals(1, desktop.snapshot().conflicts.size)
        val applied = roundTrip {
            phone.transaction { put(Card(createdDuring, "during exchange")) }
        }
        assertTrue(applied.more)
        assertEquals(1, applied.conflicts.size)
        repeat(2) { assertTrue(roundTrip().conflicts.isEmpty()) }
        assertEquals(desktop.snapshot(), phone.snapshot())
        assertEquals(setOf("phone edit","desktop edit"),desktop.cards().filter { it.id != createdDuring }.map { it.document }.toSet())
        assertEquals(1, desktop.snapshot().conflicts.size)
        assertThrows(IllegalArgumentException::class.java) { server.acceptTransfer(committed, false) }
    }

    @Test fun editingTheOpenCardWhileWaitingKeepsNewestLocalTextAtItsOriginalId() {
        val id = CardId.new()
        phone.transaction { put(Card(id,"open card",document = "base")) }
        roundTrip()
        desktop.transaction { put(card(id)!!.copy(document = "desktop change")) }
        val applied = roundTrip {
            phone.transaction { put(card(id)!!.copy(document = "typed while waiting")) }
        }
        assertTrue(applied.more)
        assertEquals("typed while waiting", phone.card(id)!!.document)
        assertEquals("desktop change", phone.card(CardId(applied.conflicts.single().copyId!!))!!.document)
        repeat(2) { roundTrip() }
        assertEquals(phone.snapshot(),desktop.snapshot())
        assertEquals(1,desktop.snapshot().conflicts.size)
    }

    @Test fun deleteEditKeepsUserContentAndOnlyOneConflict() {
        val id = CardId.new()
        phone.transaction { put(Card(id,"text",document = "old")) }
        roundTrip()
        phone.deleteCard(id)
        desktop.transaction { put(card(id)!!.copy(document = "new")) }
        repeat(3) { roundTrip() }
        assertEquals("new",phone.card(id)!!.document)
        assertTrue(phone.snapshot().conflicts.values.single().deletedByPeer)
        phone.deleteCard(id)
        repeat(2) { roundTrip() }
        assertNull(desktop.card(id))
        assertSame(Record.Deleted, desktop.snapshot().cards[id])
    }

    // The field sets shipped before card-change sources were added. Old peers check them for exact equality.
    private val oldAcceptFields = setOf("protocol", "peer", "sequence", "ack", "base", "snapshot")
    private val oldAcceptModelFields = oldAcceptFields + setOf("modelSettings", "modelBase")
    private val oldFinishFields = setOf("protocol", "peer", "sequence", "snapshot")
    private val oldFinishModelFields = oldFinishFields + "modelSettings"

    private fun assertOldAcceptFields(packet: JSONObject, models: Boolean = false) =
        PersonalWire.fields(packet, *(if (models) oldAcceptModelFields else oldAcceptFields).toTypedArray())

    private fun assertOldFinishFields(packet: JSONObject, models: Boolean = false) =
        PersonalWire.fields(packet, *(if (models) oldFinishModelFields else oldFinishFields).toTypedArray())

    @Test fun exchangeReportsChangedCardsForAttribution() {
        val desktopCard = CardId.new()
        val phoneCard = CardId.new()
        desktop.transaction { put(Card(desktopCard, "desktop card", document = "desktop edit")) }
        phone.transaction { put(Card(phoneCard, "phone card", document = "phone edit")) }
        val pending = PersonalExchange(phone).begin(desktop.libraryId, pairing.identity, peer)
        val accepted = PersonalExchange(desktop).accept(pending.request)
        assertTrue(phoneCard.value in accepted.cards)
        assertFalse(desktopCard.value in accepted.cards)
        val applied = PersonalExchange(phone).finish(pending, accepted.payload) { true }
        assertTrue(desktopCard.value in applied.cards)
        assertFalse(phoneCard.value in applied.cards)
        assertEquals("desktop edit", phone.card(desktopCard)?.document)
    }

    @Test fun wireFieldsMatchOldPeerExactChecksInBothDirections() {
        val phoneCard = CardId.new()
        val desktopCard = CardId.new()
        phone.transaction { put(Card(phoneCard, "手机卡", document = "from phone")) }
        desktop.transaction { put(Card(desktopCard, "电脑卡", document = "from desktop")) }
        val pending = PersonalExchange(phone).begin(desktop.libraryId, pairing.identity, peer)
        assertEquals(oldAcceptFields, pending.request.keys().asSequence().toSet())
        assertOldAcceptFields(pending.request)
        val accepted = PersonalExchange(desktop).accept(pending.request)
        assertEquals(oldFinishFields, accepted.payload.keys().asSequence().toSet())
        assertOldFinishFields(accepted.payload)
        val applied = PersonalExchange(phone).finish(pending, accepted.payload) { true }
        assertTrue(phoneCard.value in accepted.cards)
        assertFalse(desktopCard.value in accepted.cards)
        assertTrue(desktopCard.value in applied.cards)
        assertFalse(phoneCard.value in applied.cards)
        val extra = JSONObject(pending.request.toString()).put("device", "old peer rejects extra fields")
        assertThrows(IllegalArgumentException::class.java) { assertOldAcceptFields(extra) }
        val oldReplyExtra = JSONObject(accepted.payload.toString()).put("device", "old peer rejects extra fields")
        assertThrows(IllegalArgumentException::class.java) { assertOldFinishFields(oldReplyExtra) }
    }

    @Test fun modelSharingWireFieldsMatchOldPeerExactChecksInBothDirections() {
        val cipher = object : com.mindtravel.reduction.data.storage.library.PersonalModelSettingsCipher {
            override fun seal(value: String) = java.util.Base64.getEncoder().encodeToString(value.toByteArray(Charsets.UTF_8))
            override fun open(value: String) = String(java.util.Base64.getDecoder().decode(value), Charsets.UTF_8)
        }
        phone.bindModelSettingsCipher(cipher)
        desktop.bindModelSettingsCipher(cipher)
        val profile = JSONObject().put("plugin", "deepseek")
            .put("deepseek", JSONObject().put("baseUrl", "https://example.invalid/v1")
                .put("model", "model").put("key", "key").put("pluginOptions", JSONObject()))
        phone.transaction { modelSettings.write("assistant", profile) }
        val pending = PersonalExchange(phone).begin(desktop.libraryId, pairing.identity, peer)
        assertEquals(oldAcceptModelFields, pending.request.keys().asSequence().toSet())
        assertOldAcceptFields(pending.request, models = true)
        val accepted = PersonalExchange(desktop).accept(pending.request)
        assertEquals(oldFinishModelFields, accepted.payload.keys().asSequence().toSet())
        assertOldFinishFields(accepted.payload, models = true)
        PersonalExchange(phone).finish(pending, accepted.payload) { true }
    }

    @Test fun conflictCardsAndLocalChangesAreNotAttributedToThePeer() {
        val conflict = CardId.new()
        val remote = CardId.new()
        val local = CardId.new()
        phone.transaction {
            put(Card(conflict, "同一张", document = "base"))
            put(Card(remote, "只改远程", document = "base"))
        }
        roundTrip()
        phone.transaction {
            put(card(conflict)!!.copy(document = "phone edit"))
            put(card(remote)!!.copy(document = "phone edit"))
        }
        desktop.transaction {
            put(card(conflict)!!.copy(document = "desktop edit"))
            put(Card(local, "只在电脑改", document = "local edit"))
        }
        val pending = PersonalExchange(phone).begin(desktop.libraryId, pairing.identity, peer)
        val accepted = PersonalExchange(desktop).accept(pending.request)
        assertTrue(remote.value in accepted.cards)
        assertFalse(conflict.value in accepted.cards)
        assertFalse(local.value in accepted.cards)
        for (entry in accepted.conflicts) entry.copyId?.let { assertFalse(it in accepted.cards) }
    }

    @Test fun mismatchedIdentityAndStaleReplyCannotChangeTheClientsStore() {
        roundTrip()
        val pending = begin()
        val response = PersonalExchange(desktop).accept(pending.request).payload
        val newer = begin()
        val original = phone.snapshot()
        assertThrows(IllegalArgumentException::class.java) { PersonalExchange(phone).finish(pending, response) { true } }
        assertThrows(IllegalArgumentException::class.java) { PersonalExchange(phone).begin(LibraryId.new(), pairing.identity, peer) }
        assertThrows(IllegalArgumentException::class.java) { PersonalExchange(phone).begin(desktop.libraryId, "different-desktop",peer) }
        val other = JSONObject(newer.request.toString()).put("peer", BlobHash.of(byteArrayOf(4)).value)
        assertThrows(IllegalArgumentException::class.java) { PersonalExchange(desktop).accept(other) }
        assertEquals(original,phone.snapshot())
    }

    @Test fun fullArchiveContainsEverySavedMessageAndOnlyPersonalSettingsAndFiles() {
        val markers = listOf("private-ticket-71", "private-workspace-42", "ssh-secret-82")
        phone.transaction {
            setMeta("ticket", markers[0]); setMeta("sourcePath", markers[1]); setMeta("deviceCredential", markers[2])
            repeat(130) { put(PersonalMessage(MessageId("message-" + it),"user","entry " + it,it.toLong())) }
            put(Card(CardId("delivery"),"选定的成果",document="published-71"))
            setPreferences(PersonalPreferences(language = "en"))
        }
        val snapshot = PersonalWire.encode(phone.snapshot())
        for (marker in markers) assertFalse(snapshot.toString().contains(marker))
        assertTrue(snapshot.toString().contains("published-71"))
        assertEquals(130, PersonalWire.decode(snapshot).messages.size)
        desktop.transaction { setPreferences(PersonalPreferences(skin = "dark")) }
        roundTrip()
        assertEquals(PersonalPreferences("en","dark"),phone.preferences())
        assertEquals(130,desktop.messages().size)
        val extra = JSONObject(snapshot.toString()).put("workspace", markers[1])
        assertThrows(IllegalArgumentException::class.java) { PersonalWire.decode(extra) }
    }
}
