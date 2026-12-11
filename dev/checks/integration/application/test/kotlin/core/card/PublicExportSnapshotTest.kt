package com.mindtravel.reduction.checks.application.core.card

import com.mindtravel.reduction.checks.application.core.card.editorDelete
import com.mindtravel.reduction.checks.application.core.card.editorMove
import com.mindtravel.reduction.checks.application.core.card.editorRestore

import com.mindtravel.reduction.plugin.standard.cards.privacy.publicExportSnapshot

import com.mindtravel.reduction.checks.application.feature.chat.data.testCards
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PublicExportSnapshotTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun visualMediaReadsOnlyReferencedMountedOriginalsOrLegacyInlineMedia() {
        val cards = testCards(temp.newFolder())
        val card = cards.create("资料/海报", "poster").value
        val other = cards.create("资料/底稿", "unrelated").value
        fun attach(id: String, name: String) = cards.attach(id, name, "image/png", name.byteInputStream()).id.value
        val allowed = attach(card, "poster.png")
        val unreferenced = attach(card, "spare.png")
        val foreign = attach(other, "unrelated.png")
        val legacy = "m0123456789ab.png"
        val body = """<html><body><img src="media:$allowed"><img src="/card-media/file/$foreign">
            <img src="media:$legacy"><code>media:$unreferenced</code></body></html>"""
        val snapshot = cards.publicExportSnapshot(card, { it }, draft = { _, _ -> body })
        assertEquals("file/$allowed", snapshot.readVisibleMedia("file/$allowed") { it })
        assertEquals(legacy, snapshot.readVisibleMedia(legacy) { it })
        for (path in listOf("file/$foreign", "file/$unreferenced", "file/$legacy", "m000000000000.png", "../$legacy")) {
            assertNull(snapshot.readVisibleMedia<String>(path) { error("Unrelated original opened: $path") })
        }
    }

    @Test fun publishRechecksTheSavedCardDraftAttachmentsAndProjection() {
        val cards = testCards(temp.newFolder())
        val id = cards.create("资料/会议", "saved").value
        val hidden = cards.attach(id, "hidden.txt", "text/plain", "hidden".byteInputStream())
        val staged = cards.stageAttachment("draft.txt", "text/plain", "draft".toByteArray())
        var draft = """<html><body><p>SECRET</p><a href="media:$staged">file</a></body></html>"""
        var replacement = "public"
        fun snapshot() = cards.publicExportSnapshot(id, { it.replace("SECRET", replacement) }, cards::pathOf,
            { _, _ -> draft }, { _, body -> cards.embeddedFileIds(body).mapNotNull(cards::stagedAttachment) })

        val original = snapshot()
        assertEquals("card", original.name)
        assertEquals(draft.replace("SECRET", "public"), original.body)
        assertEquals(listOf(staged), original.attachments.map { it.id.value })
        original.requireCurrent()
        draft += "changed"
        assertThrows(IllegalStateException::class.java) { original.requireCurrent() }
        val beforePolicy = snapshot()
        replacement = "new projection"
        assertThrows(IllegalStateException::class.java) { beforePolicy.requireCurrent() }
        val beforeRelease = snapshot()
        cards.releaseStagedAttachment(staged)
        assertThrows(IllegalStateException::class.java) { beforeRelease.requireCurrent() }
        val saved = cards.publicExportSnapshot(id, { it }, cards::pathOf)
        assertEquals("资料/会议", saved.name)
        assertEquals(listOf(hidden), saved.attachments)
        cards.attach(id, "additional.txt", "text/plain", "new".byteInputStream())
        assertThrows(IllegalStateException::class.java) { saved.requireCurrent() }
        val beforeEdit = snapshot()
        check(cards.save("资料/会议", "edited"))
        assertThrows(IllegalStateException::class.java) { beforeEdit.requireCurrent() }
        val beforeMove = snapshot()
        check(cards.editorMove(id, "个人/会议"))
        assertThrows(IllegalArgumentException::class.java) { beforeMove.requireCurrent() }
        assertThrows(IllegalArgumentException::class.java) { snapshot() }
    }
}
