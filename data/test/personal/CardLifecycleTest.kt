package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.library.CardLifecycleException
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.storage.library.copyOriginal
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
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
import java.io.OutputStream
import java.util.concurrent.Callable
import java.util.concurrent.Executors

class CardLifecycleTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun db(name: String) = File(temporary.root,name)
    private fun store(name: String) = PersonalStore(JdbcLedger(db(name)))
    private fun failWith(code: String, action: () -> Unit) {
        assertEquals(code, assertThrows(CardLifecycleException::class.java) { action() }.code)
    }

    @Test fun moveTrashRestoreRetriesPreserveIdentityAndCannotResurrectALaterDeletion() {
        var store = store("primary")
        val id = CardId.new()
        val document = "原文🌠".repeat(15000)
        store.transaction { put(Card(id,"位置","甲",document,"用途")) }
        val bytes = ByteArray(180000) { (it * 23).toByte() }
        val attachment = store.attach(id,"original.pdf","application/pdf",bytes.inputStream())
        val original = store.card(id)!!
        val move = store.moveCard(id,"乙","新名",original.lifecycleRevision(),"move-1")
        assertEquals(original.id,move.cardId)
        assertEquals("甲/位置",move.fromPath)
        assertEquals("乙/新名",move.toPath)
        store = store("primary")
        assertEquals(move,store.moveCard(id,"乙","新名",original.lifecycleRevision(),"move-1"))
        failWith("operation_conflict") { store.moveCard(id,"丙","新名",original.lifecycleRevision(),"move-1") }
        failWith("version_conflict") { store.trashCard(id,original.lifecycleRevision(),"delete-stale") }
        assertNull(store.lifecycleReceipt("delete-stale"))
        val moved = store.card(id)!!
        assertEquals(original.copy(folder="乙",title="新名",updatedAt=moved.updatedAt),moved)
        assertEquals(moved.lifecycleRevision(),move.afterRevision)
        val deleted = store.trashCard(id,moved.lifecycleRevision(),"delete-1")
        val token = requireNotNull(deleted.trashId)
        val reopened = store("primary")
        assertEquals(deleted,reopened.trashCard(id,moved.lifecycleRevision(),"delete-1"))
        assertNull(reopened.card(id))
        assertNull(reopened.attachment(attachment.id))
        assertEquals(Record.Deleted,reopened.snapshot().cards[id])
        assertTrue(reopened.snapshot().blobs.isEmpty())
        assertEquals(moved,reopened.trashedCard(token)!!.card)
        assertEquals("乙/新名",reopened.transaction { trashIndex().single().path })
        val occupant=Card(CardId.new(),"新名","乙","other")
        reopened.transaction { put(occupant) }
        failWith("path_conflict") { reopened.restoreCard(token,"restore-collision") }
        assertNull(reopened.lifecycleReceipt("restore-collision"))
        assertEquals(occupant,reopened.card(occupant.id))
        val restored = reopened.restoreCard(token,"restore-1",toFolder="丙")
        assertEquals("乙/新名",restored.originalPath)
        assertEquals("丙/新名",restored.toPath)
        assertEquals(restored,reopened.restoreCard(token,"restore-1",toFolder="丙"))
        val live = reopened.card(id)!!
        assertEquals(moved.copy(folder="丙",updatedAt=live.updatedAt),live)
        assertArrayEquals(bytes,reopened.openOriginal(attachment.id).use { it.readBytes() })
        assertTrue(reopened.trashedCards().isEmpty())
        val again = reopened.trashCard(id,live.lifecycleRevision(),"delete-2")
        assertNotEquals(token,again.trashId)
        failWith("trash_not_found") { reopened.restoreCard(token,"restore-old") }
        assertEquals(restored,reopened.restoreCard(token,"restore-1",toFolder="丙"))
        assertNull(reopened.card(id))
        assertEquals(again.trashId,reopened.trashedCards().single().trashId)
    }

    @Test fun idRelabelAndExplicitOccupiedDestinationHaveDistinctContracts() {
        val s=store("names")
        val first=Card(CardId.new(),"A",document="card A")
        val other=Card(CardId.new(),"B",document="card B")
        s.transaction { put(first); put(other) }
        failWith("path_conflict") { s.moveCard(first.id,"","B",first.lifecycleRevision(),"explicit-move") }
        assertNull(s.lifecycleReceipt("explicit-move"))
        s.renameCard(first.id,"B")
        assertEquals(setOf(first.id,other.id),s.findByTitle("B").map { it.id }.toSet())
        assertEquals(other,s.card(other.id))
        assertEquals(first.document,s.card(first.id)!!.document)
    }

    @Test fun corruptOriginalPreventsDeletionAndRecoveryWithoutPartialChanges() {
        val s=store("corruption")
        val id=CardId.new()
        s.transaction { put(Card(id,"sample",document="body")) }
        val ref=s.attach(id,"asset.bin","application/octet-stream",byteArrayOf(9).inputStream())
        fun bytes(encoded: String) = JdbcLedger(db("corruption")).transaction { sql ->
            sql.execute("UPDATE original_parts SET encoded=? WHERE hash=? AND part=0",encoded,ref.content.value)
        }
        val revision=s.card(id)!!.lifecycleRevision()
        bytes("AA==")
        failWith("attachment_corrupt") { s.trashCard(id,revision,"delete") }
        assertEquals(revision,s.card(id)!!.lifecycleRevision())
        assertNull(s.lifecycleReceipt("delete"))
        assertTrue(s.trashedCards().isEmpty())
        bytes("CQ==")
        val token=s.trashCard(id,revision,"delete").trashId!!
        bytes("AA==")
        failWith("attachment_corrupt") { s.restoreCard(token,"restore") }
        assertNull(s.card(id))
        assertNull(s.lifecycleReceipt("restore"))
        assertNotNull(s.trashedCard(token))
        bytes("CQ==")
        s.restoreCard(token,"restore")
        assertArrayEquals(byteArrayOf(9),s.openOriginal(ref.id).use { it.readBytes() })
    }

    @Test fun folderTrashIsAtomicWhenOneOriginalIsCorrupt() {
        val name = "folder-atomic"
        val s = store(name)
        val first = Card(CardId.new(),"一","旧项目","正文一","")
        val second = Card(CardId.new(),"二","旧项目/资料","正文二","")
        s.transaction { put(first); put(second) }
        val ref = s.attach(second.id,"asset.bin","application/octet-stream",byteArrayOf(9).inputStream())
        JdbcLedger(db(name)).transaction { sql ->
            sql.execute("UPDATE original_parts SET encoded='AA==' WHERE hash=? AND part=0", ref.content.value)
        }
        failWith("attachment_corrupt") { s.trashFolder("旧项目", "folder-delete") }
        assertNotNull(s.card(first.id))
        assertNotNull(s.card(second.id))
        assertTrue(s.trashedCards().isEmpty())
        assertNull(s.lifecycleReceipt("folder-delete"))
    }

    private fun cardWithOriginal(store: PersonalStore): Card {
        val id = CardId.new()
        store.transaction { put(Card(id, "sample", document = "body")) }
        store.attach(id, "asset.bin", "application/octet-stream", byteArrayOf(9).inputStream())
        return requireNotNull(store.card(id))
    }

    private fun addStrayPart(database: File, hash: BlobHash) = JdbcLedger(database).transaction {
        // The one-byte original ends at part 0. A row after a gap must not be ignored.
        it.execute("INSERT INTO original_parts(hash,part,encoded) VALUES(?,2,'AQ==')", hash.value)
    }

    @Test fun trashRejectsAnOriginalWithAStrayPartAndLeavesTheCardInPlace() {
        val name = "trash-stray-part"
        val library = store(name)
        val card = cardWithOriginal(library)
        val hash = card.attachments.single().content
        addStrayPart(db(name), hash)
        assertThrows(IllegalStateException::class.java) { library.copyOriginal(hash, OutputStream.nullOutputStream()) }

        failWith("attachment_corrupt") { library.trashCard(card.id, card.lifecycleRevision(), "delete") }
        val reopened = store(name)
        assertEquals(card, reopened.card(card.id))
        assertTrue(reopened.trashedCards().isEmpty())
        assertNull(reopened.lifecycleReceipt("delete"))
    }

    @Test fun restoreRejectsAnOriginalWithAStrayPartAndPreservesTheTrashEntry() {
        val name = "restore-stray-part"
        val library = store(name)
        val card = cardWithOriginal(library)
        val deletion = library.trashCard(card.id, card.lifecycleRevision(), "delete")
        val trashId = requireNotNull(deletion.trashId)
        val hash = card.attachments.single().content
        addStrayPart(db(name), hash)
        assertThrows(IllegalStateException::class.java) { library.copyOriginal(hash, OutputStream.nullOutputStream()) }

        failWith("attachment_corrupt") { library.restoreCard(trashId, "restore") }
        val reopened = store(name)
        assertNull(reopened.card(card.id))
        assertEquals(card, reopened.trashedCard(trashId)?.card)
        assertEquals(deletion, reopened.lifecycleReceipt("delete"))
        assertNull(reopened.lifecycleReceipt("restore"))
    }

    @Test fun exchangeTransmitsDeletionAndRestorationButKeepsTrashAndOperationReceiptsLocal() {
        val hub=store("hub")
        val phone=store("phone")
        val peer=BlobHash.of("paired-device".toByteArray()).value
        val client = SealedPersonalExchange(phone)
        val server = SealedPersonalExchange(hub)
        val reply = server.pairDirect(JSONObject().put("library", hub.libraryId.value).put("phone", peer))
        val pairing = client.saveDirectPairing(reply, hub.libraryId, peer) { true }
        fun exchange() = client.transfer(pairing, { true }) { packet, part -> server.acceptTransfer(packet, part).payload }
        val id=CardId.new()
        hub.transaction { put(Card(id,"实验","甲","私有正文","说明")) }
        val asset=hub.attach(id,"a.bin","application/octet-stream",byteArrayOf(1,2,3).inputStream())
        exchange()
        val deleted=hub.trashCard(id,hub.card(id)!!.lifecycleRevision(),"hub-delete")
        exchange()
        assertNull(phone.card(id))
        val local=phone.trashedCards().single()
        assertNotEquals(deleted.trashId,local.trashId)
        assertNull(phone.lifecycleReceipt("hub-delete"))
        val wire=PersonalWire.encode(hub.snapshot()).toString()
        assertFalse(wire.contains(local.trashId) || wire.contains("私有正文") || wire.contains(asset.content.value))
        val newPeer=PersonalStore(JdbcLedger(db("new")),hub.libraryId)
        newPeer.transaction { replace(hub.snapshot()) }
        assertTrue(newPeer.trashedCards().isEmpty())
        phone.restoreCard(local.trashId,"phone-restore")
        exchange()
        assertEquals(phone.card(id),hub.card(id))
        assertArrayEquals(byteArrayOf(1,2,3),hub.openOriginal(asset.id).use { it.readBytes() })
        assertNull(hub.trashedCard(deleted.trashId!!))
        assertNull(hub.lifecycleReceipt("phone-restore"))
    }

    @Test fun historicalPathBelongsToTheFirstUniqueCardAndDoesNotTrackItsReplacement() {
        val s=store("links")
        val original=Card(CardId.new(),"旧名","目录")
        s.transaction { put(original) }
        s.moveCard(original.id,"目录","新名",original.lifecycleRevision(),"first-move")
        val replacement=original.copy(id=CardId.new())
        s.transaction { put(replacement) }
        s.trashCard(replacement.id,replacement.lifecycleRevision(),"replacement-delete")
        assertEquals(original.id.value,s.transaction { meta("card-link:path:目录/旧名") })
        val a=Card(CardId.new(),"重名"); val b=a.copy(id=CardId.new())
        s.transaction { put(a); put(b) }
        s.trashCard(a.id,a.lifecycleRevision(),"ambiguous-delete")
        assertNull(s.transaction { meta("card-link:path:重名") })
    }

    @Test fun openingAnOldSchemaFailsWithoutChangingExistingContent() {
        val s=store("v1")
        val card=Card(CardId.new(),"existing","folder","正文","用途")
        s.transaction { put(card) }
        JdbcLedger(db("v1")).transaction { sql ->
            for (table in listOf("transfer_parts","transfer_objects","card_trash","card_operations"))
                sql.execute("DROP TABLE $table")
            sql.execute("PRAGMA user_version=1")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { store("v1") }
        JdbcLedger(db("v1")).transaction { sql ->
            assertEquals("1", sql.rows("PRAGMA user_version").single().single())
            assertEquals("existing", sql.rows("SELECT title FROM card_names WHERE id=?",card.id.value).single().single())
        }
    }

    @Test fun concurrentSameOperationCommitsOnceAndOuterRollbackPublishesNothing() {
        val a=store("race")
        val b=store("race")
        val card=Card(CardId.new(),"first",document="record")
        a.transaction { put(card) }
        val pool=Executors.newFixedThreadPool(2)
        try {
            val outcomes=pool.invokeAll(listOf(a,b).map { owner -> Callable {
                owner.trashCard(card.id,card.lifecycleRevision(),"same-delete")
            } }).map { it.get() }
            assertEquals(outcomes.first(),outcomes.last())
            assertEquals(1,b.trashedCards().size)
            val token=outcomes.first().trashId!!
            assertThrows(IllegalStateException::class.java) {
                a.transaction { restoreCard(token,"aborted"); error("rollback") }
            }
            assertNull(b.card(card.id)); assertNull(b.lifecycleReceipt("aborted"))
            assertEquals(token,b.trashedCards().single().trashId)
        } finally { pool.shutdownNow() }
    }
}
