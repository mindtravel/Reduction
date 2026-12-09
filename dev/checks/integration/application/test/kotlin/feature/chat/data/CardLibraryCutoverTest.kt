package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId

import com.mindtravel.reduction.plugin.standard.cards.CardPatch

import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

class CardLibraryCutoverTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun batchRenamePreservesBothIdsAndUnmountedOriginalAcrossRestart() {
        val dir = temporary.newFolder()
        val cards = testCards(dir)
        val a = cards.create("A","source")
        val b = cards.create("B","different")
        val data = byteArrayOf(0,1,-1,10)
        val original = cards.attach(a.value,"source.pdf","application/pdf",data.inputStream())
        assertThrows(CardPatch.Invalid::class.java) { cards.patch("*** Move Card: " + a.value + " -> B") }
        assertEquals(a,cards.idOf("A"))
        assertEquals("different",cards.read(b.value))
        cards.patch("*** Move Card: " + a.value + " -> B\n*** Move Card: B -> C")
        val reopened = testCards(dir)
        assertEquals(a, reopened.idOf("C"))
        assertEquals(b, reopened.idOf("B"))
        assertEquals("different",reopened.read(b.value))
        assertEquals(listOf(original),reopened.listAttachments(a.value))
        assertArrayEquals(data,reopened.openOriginal(original.id).use { it.readBytes() })
        assertEquals(setOf(a,b),reopened.store.snapshot().cards.keys)
    }

    @Test fun movingByIdTwiceReleasesTheIntermediateNameBeforeDeletingByName() {
        val dir = temporary.newFolder()
        val cards = testCards(dir)
        val moving = cards.create("A", "moving")
        val independent = cards.create("B", "independent")
        val bytes = byteArrayOf(1, 0, -1)
        val original = cards.attach(moving.value, "source.pdf", "application/pdf", bytes.inputStream())

        cards.patch("""*** Move Card: ${moving.value} -> B
            |*** Move Card: ${moving.value} -> C
            |*** Delete Card: B""".trimMargin())

        val reopened = testCards(dir)
        assertEquals("C", reopened.pathOf(moving.value))
        assertEquals("moving", reopened.read(moving.value))
        assertNull(reopened.read(independent.value))
        assertEquals(Record.Deleted, reopened.store.snapshot().cards[independent])
        assertEquals(listOf(original), reopened.listAttachments(moving.value))
        assertArrayEquals(bytes, reopened.openOriginal(original.id).use { it.readBytes() })
    }

    @Test fun aTemporaryTitleMatchingAnotherCardIdCannotRedirectAnExplicitDelete() {
        val cards = testCards(temporary.newFolder())
        val first = cards.create("A", "keep")
        val second = cards.create("B", "delete")
        assertThrows(CardPatch.Invalid::class.java) {
            cards.patch("""*** Move Card: ${first.value} -> ${second.value}
                |*** Delete Card: ${second.value}
                |*** Delete Card: ${second.value}""".trimMargin())
        }
        assertEquals(first, cards.idOf("A"))
        assertEquals(second, cards.idOf("B"))
        cards.patch("""*** Move Card: ${first.value} -> ${second.value}
            |*** Delete Card: ${second.value}""".trimMargin())
        assertEquals(second.value, cards.pathOf(first.value))
        assertEquals("keep", cards.read(first.value))
        assertEquals(Record.Deleted, cards.store.snapshot().cards[second])
        assertNull(cards.read(second.value))
        assertEquals("", cards.resolveLink(second.value))
        assertFalse(cards.delete(second.value))
        assertFalse(cards.save(second.value, "late edit"))
        assertEquals("keep", cards.read(first.value))
    }

    @Test fun desktopAttachmentAndOfflinePhoneRenameConvergeThroughTwoCompleteExchanges() {
        val computer = testCards(temporary.newFolder())
        val phone = testCards(temporary.newFolder())
        val desktopSync = SealedPersonalExchange(computer.store)
        val phoneSync = SealedPersonalExchange(phone.store)
        val library = computer.store.libraryId
        val peer = "1".repeat(64)
        val reply = desktopSync.pairDirect(org.json.JSONObject().put("library", library.value).put("phone", peer))
        val pairing = phoneSync.saveDirectPairing(reply, library, peer) { true }
        fun exchange() = phoneSync.transfer(pairing, { true }) { packet, part -> desktopSync.acceptTransfer(packet, part).payload }
        val id = computer.create("old","body")
        exchange()
        val data = ByteArray(240003) { (it * 37).toByte() }
        val mounted = computer.attach(id.value,"unembedded.pdf","application/pdf",data.inputStream())
        assertTrue(phone.rename(id.value,"folder/new"))
        repeat(2) { exchange() }
        for (replica in listOf(phone,computer)) {
            assertEquals(id,replica.idOf("folder/new"))
            assertEquals(listOf(mounted),replica.listAttachments(id.value))
            assertArrayEquals(data,replica.openOriginal(mounted.id).use { it.readBytes() })
            assertEquals(1,replica.store.cards().size)
            assertTrue(replica.store.snapshot().conflicts.isEmpty())
        }
    }

    @Test fun linkAndSuggestionFollowTheirSelectedCardAfterAnotherCardTakesItsName() {
        val cards = testCards(temporary.newFolder())
        val target = cards.create("target","old")
        val source = cards.create("source","<!doctype html><html><body><p><a href=\"#card=target\">link</a></p></body></html>")
        val suggestion = java.util.UUID.randomUUID().toString()
        cards.addSuggestion(target.value,JSONObject().put("id",suggestion).put("quote","old")
            .put("before","").put("after","").put("note","review"))
        assertTrue(cards.rename(target.value,"moved"))
        val other = cards.create("target","other")
        val second = cards.create("another/target","second")
        val choices=assertThrows(IllegalArgumentException::class.java) { cards.idOf("target") }.message.orEmpty()
        assertTrue(choices.contains(other.value) && choices.contains(second.value))
        assertTrue(cards.read(source.value).orEmpty().contains("#card=" + target.value))
        assertEquals(suggestion,cards.suggestions.list(target.value).getJSONObject(0).getString("id"))
        assertEquals(0,cards.suggestions.list(other.value).length())
    }

    @Test fun failedEmbeddedAttachmentEditRollsBackTheMountAndPublishesNoNotification() {
        val cards = testCards(temporary.newFolder())
        val owner = cards.create("card","old")
        val events = mutableListOf<String>()
        cards.onChange = { events += it }
        assertThrows(IllegalStateException::class.java) {
            cards.batch {
                cards.attach(owner.value,"source.txt","text/plain","original".byteInputStream())
                error("editor failed")
            }
        }
        assertTrue(events.isEmpty())
        assertTrue(cards.listAttachments(owner.value).isEmpty())
        assertTrue(cards.store.snapshot().blobs.isEmpty())
    }
    @Test fun stagedOriginalBelongsToTheCardOnlyAfterSaveAndCanBeRetriedAfterRestart() {
        val directory = temporary.newFolder()
        val cards = testCards(directory)
        val bytes = byteArrayOf(0, 12, -1, 42)
        val key = cards.stageAttachment("无扩展名", "image/png", bytes)
        val document = """<!doctype html><html><body><img data-attachment="media:$key">
            <pre>media:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa and media:maaaaaaaaaaaa.png are source text</pre></body></html>"""
        assertEquals("image/png", cards.heldMediaType("file/$key"))
        assertArrayEquals(bytes, requireNotNull(cards.heldFile("file/$key")).readBytes())
        assertNull(cards.attachment(key))
        val isPublic = com.mindtravel.reduction.plugin.standard.cards.privacy.PublicCardPrivacy.mediaReferenceFilter(document)
        assertTrue(isPublic(key))
        assertFalse(isPublic("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"))
        assertFalse(isPublic("maaaaaaaaaaaa.png"))
        assertThrows(IllegalStateException::class.java) {
            cards.batch { cards.create("附件", document); error("undo transaction") }
        }
        assertTrue(cards.store.snapshot().cards.isEmpty())
        assertTrue(cards.store.snapshot().blobs.isEmpty())
        assertNotNull(cards.stagedAttachment(key))

        val reopened = testCards(directory)
        val owner = reopened.create("附件", document)
        assertTrue(reopened.save(owner.value, document))
        val attached = reopened.listAttachments(owner.value).single()
        assertEquals(AttachmentId(key), attached.id)
        assertEquals("无扩展名", attached.filename)
        assertEquals("image/png", attached.mediaType)
        assertEquals(BlobHash.of(bytes), attached.content)
        assertNull(reopened.stagedAttachment(key))
        assertArrayEquals(bytes, reopened.openOriginal(attached.id).use { it.readBytes() })
        assertArrayEquals(bytes, requireNotNull(reopened.heldFile("file/$key")).readBytes())
    }

    @Test fun editorReceiptReplaysTheAttachmentsClaimedByTheOriginalSave() {
        val directory = temporary.newFolder()
        val cards = testCards(directory)
        val mounted = cards.stageAttachment("图.png", "image/png", byteArrayOf(7))
        val unused = cards.stageAttachment("示例.png", "image/png", byteArrayOf(8))
        val request = JSONObject().put("action", "create").put("path", "回执")
            .put("content", """<!doctype html><html><body><img src="media&#58;$mounted"><pre>media:$unused</pre><!--media:$unused--></body></html>""")
            .put("scope", cards.cardWriteScope()).put("operationId", java.util.UUID.randomUUID().toString()).toString()
        val receipt = JSONObject(cards.submitCardWrite(request))
        assertEquals("created", receipt.getString("status"))
        assertEquals(listOf(mounted), receipt.getJSONArray("attachmentIds").let { ids -> (0 until ids.length()).map(ids::getString) })
        val reopened = testCards(directory)
        assertEquals(receipt.getJSONArray("attachmentIds").toString(),
            JSONObject(reopened.submitCardWrite(request)).getJSONArray("attachmentIds").toString())
        assertArrayEquals(byteArrayOf(7), reopened.openOriginal(AttachmentId(mounted)).use { it.readBytes() })
        assertNotNull(reopened.stagedAttachment(unused))
        assertTrue(reopened.releaseStagedAttachment(mounted))
        assertArrayEquals(byteArrayOf(7), reopened.openOriginal(AttachmentId(mounted)).use { it.readBytes() })
    }

    @Test fun oldMarkdownClaimsItsMediaLinksAndLeavesCodeAndCommentsAsText() {
        val cards = testCards(temporary.newFolder())
        val legacy = requireNotNull(cards.saveMedia(byteArrayOf(7), "png"))
        val source = "![picture](media:$legacy)\n\n`media:maaaaaaaaaaaa.png`\n\n<!--media:mbbbbbbbbbbbb.png-->"
        val id = cards.create("旧稿", source)
        assertEquals(listOf(legacy), cards.listAttachments(id.value).map { it.id.value })
        assertArrayEquals(byteArrayOf(7), cards.openOriginal(AttachmentId(legacy)).use { it.readBytes() })
    }

    @Test fun failedStagingCleanupCanRetryAfterRestart() {
        val directory = temporary.newFolder()
        val cards = testCards(directory)
        val id = cards.stageAttachment("file.bin", "application/octet-stream", byteArrayOf(42))
        val bytes = requireNotNull(cards.heldFile("file/$id"))
        assertTrue(bytes.delete())
        assertTrue(bytes.mkdir())
        val obstruction = File(bytes, "occupied").apply { writeText("occupied") }
        assertFalse(cards.releaseStagedAttachment(id))
        val reopened = testCards(directory)
        assertNotNull(reopened.stagedAttachment(id))
        assertTrue(obstruction.delete())
        assertTrue(reopened.releaseStagedAttachment(id))
        assertNull(reopened.stagedAttachment(id))
        assertFalse(bytes.exists())
    }

    @Test fun stagedOriginalSupportsEmptyFilesAndPdfPageCaching() {
        val cards = testCards(temporary.newFolder())
        val empty = cards.stageAttachment("空.txt", "", byteArrayOf())
        val pdf = cards.stageAttachment("来源.pdf", "application/pdf", "%PDF-1.4".toByteArray())
        val owner = cards.create("单附件", """<a data-attachment="media:$empty">空.txt</a>""")
        assertEquals(0L, requireNotNull(cards.heldFile("file/$empty")).length())
        assertEquals("text/plain", cards.listAttachments(owner.value).single().mediaType)
        assertTrue(cards.savePage(pdf, 1, byteArrayOf(42)))
        assertEquals(1, cards.pages(pdf).size)
        assertArrayEquals(byteArrayOf(42), requireNotNull(cards.heldFile("${pdf}.p1.jpg")).readBytes())
        assertTrue(cards.releaseStagedAttachment(pdf))
        assertTrue(cards.pages(pdf).isEmpty())
        assertFalse(cards.savePage(pdf, 1, byteArrayOf(42)))
    }

    @Test fun discardingAnInsertionReleasesOnlyItsOwnBytesAndCanBeRetried() {
        val cards = testCards(temporary.newFolder())
        val bytes = byteArrayOf(10, 20)
        val discarded = cards.stageAttachment("same.png", "image/png", bytes)
        val kept = cards.stageAttachment("same.png", "image/png", bytes)
        val beforeDiscard = requireNotNull(cards.heldFile("file/$discarded"))
        assertTrue(cards.releaseStagedAttachment(discarded))
        assertTrue(cards.releaseStagedAttachment(discarded))
        assertFalse(beforeDiscard.exists())
        assertNull(cards.heldFile("file/$discarded"))
        assertArrayEquals(bytes, requireNotNull(cards.heldFile("file/$kept")).readBytes())
        val card = cards.create("保留", """<img data-attachment="media:$kept">""")
        assertTrue(cards.releaseStagedAttachment(kept))
        assertEquals(AttachmentId(kept), cards.listAttachments(card.value).single().id)
        assertArrayEquals(bytes, requireNotNull(cards.heldFile("file/$kept")).readBytes())
    }

    @Test fun readableCopyPreservesTheAttachmentMediaTypeForAndroidRendering() {
        val cards = testCards(temporary.newFolder())
        val owner = cards.create("card","source")
        val ref = cards.attach(owner.value,"source.svg","image/svg+xml","<svg/>".byteInputStream())
        val file = requireNotNull(cards.heldFile("file/" + ref.id.value))
        assertEquals("svg",file.extension)
        assertEquals("<svg/>",file.readText())
    }
}
