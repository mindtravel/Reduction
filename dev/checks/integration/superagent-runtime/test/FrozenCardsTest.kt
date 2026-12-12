package com.mindtravel.reduction.checks.superagentruntime

import com.mindtravel.reduction.plugin.harness.shared.FrozenCards
import com.mindtravel.reduction.plugin.harness.shared.SelectedPersonalCards
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.Blob
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.Record
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class FrozenCardsTest {
    @get:Rule val sandbox = TemporaryFolder()
    private fun store(name: String) = PersonalStore(JdbcLedger(File(sandbox.root, name)))

    @Test fun captureIsReadOnlyAndOnlyExplicitPublicationCopiesCompleteOriginals() {
        val personal = store("personal.sqlite")
        val cardId = CardId.new()
        val bytes = ByteArray(95375) { (it % 251).toByte() }
        val visible = "personal text"
        personal.transaction {
            put(Card(cardId, "论文", document = visible))
            attach(cardId, "单独挂载.pdf", "application/pdf", bytes.inputStream())
        }
        val workspace = sandbox.newFolder("workspace")
        val frozen = FrozenCards(workspace)
        val (chosen, selected) = SelectedPersonalCards(personal).freeze(cardId, frozen)
        personal.transaction { deleteCard(cardId) }
        assertEquals(visible, frozen.card(selected).document)
        val ref = chosen.attachments.single()
        val head = frozen.readOriginal(selected, ref.id, 0)
        val tail = frozen.readOriginal(selected, ref.id, head.next!!)
        assertArrayEquals(bytes, Base64.getDecoder().decode(head.base64) + Base64.getDecoder().decode(tail.base64))
        assertNull(tail.next)
        val done = chosen.copy(id = CardId.new(), document = "发布内容 · media:" + ref.id.value)
        val version = frozen.freeze(done) { bytes.inputStream() }
        File(workspace, "private-job.txt").writeText("workspace-only")
        personal.transaction { setMeta("pairing", "device-key") }
        assertEquals(mapOf(cardId to Record.Deleted), personal.snapshot().cards)
        val published = frozen.publish(version, "ticket-secret", personal)
        assertEquals(published, frozen.publish(version, "ticket-secret", personal))
        val copy = personal.card(published)!!
        assertNotEquals(done.id, copy.id)
        assertNotEquals(ref.id, copy.attachments.single().id)
        assertTrue("media:" + copy.attachments.single().id.value in copy.document)
        assertFalse("workspace-only" in copy.document || "ticket-secret" in copy.document || "device-key" in copy.document)
        assertTrue(workspace.renameTo(File(sandbox.root, "moved-workspace")))
        assertArrayEquals(bytes, personal.openOriginal(copy.attachments.single().id).use { it.readBytes() })
        val remote = store("remote.sqlite")
        remote.transaction {
            adoptLibraryId(libraryId, personal.libraryId)
            replace(personal.snapshot())
        }
        assertArrayEquals(bytes, remote.openOriginal(copy.attachments.single().id).use { it.readBytes() })
        assertNull(remote.transaction { meta("pairing") })
    }

    @Test fun publicationRejectsMissingOrCorruptOriginalWithoutInstallingAPartialCard() {
        val personal = store("target.sqlite")
        val dir = sandbox.newFolder("work")
        val frozen = FrozenCards(dir)
        val a = Blob("a".toByteArray())
        val b = Blob("b".toByteArray())
        val refs = listOf(a, b).mapIndexed { n, blob -> AttachmentRef(AttachmentId.new(), "原件$n.txt", "text/plain", blob.hash) }
        val row = Card(CardId.new(), "成果", attachments = refs)
        val version = frozen.freeze(row) { id -> if (id == refs[0].id) a.open() else b.open() }
        val original = File(dir, "originals/" + b.hash.value)
        original.writeText("wrong")
        assertThrows(IllegalStateException::class.java) { frozen.publish(version, "job", personal) }
        assertTrue(personal.snapshot().cards.isEmpty())
        assertTrue(original.delete())
        assertThrows(java.io.IOException::class.java) { frozen.publish(version, "job", personal) }
        assertTrue(personal.snapshot().blobs.isEmpty())
        original.writeBytes(b.bytes())
        assertNotNull(personal.card(frozen.publish(version, "job", personal)))
    }
}
