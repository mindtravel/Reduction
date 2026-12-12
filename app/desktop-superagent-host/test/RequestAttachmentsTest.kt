package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopsuperagent.superagent.RequestAttachments
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Request attachments are frozen bytes addressed to exactly one receiving workspace. */
class RequestAttachmentsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun bytesReadEqualBytesSentAndOnlyTheAddressedWorkspaceSeesThem() {
        val root = temporary.newFolder()
        val store = RequestAttachments(root)
        val text = "交接验收 正文 📎\n第二行"
        val entry = store.record("library", "message", "demo", "personal", "交接验收.txt", text)

        assertEquals(text, entry.targetWorkspace.let { personal ->
            val objects = File(root, "personal-state").apply { mkdirs() }
            store.find("library", "message", personal).single().also { store.ensureObject(it, objects) }
            File(objects, entry.sha256).readText()
        })
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), File(File(root, "objects"), entry.sha256).readBytes())
        assertEquals(64, entry.sha256.length)
        assertEquals(text.toByteArray(Charsets.UTF_8).size.toLong(), entry.size)

        assertEquals(0, store.find("library", "message", "demo").size)
        assertEquals(0, store.find("library", "another-message", "personal").size)
        assertEquals(0, store.find("other-library", "message", "personal").size)
    }

    @Test fun recordingTheSameAttachmentTwiceKeepsOneRecordAndDiscardRemovesOnlyThatRecord() {
        val root = temporary.newFolder()
        val store = RequestAttachments(root)
        val first = store.record("library", "message", "assistant", "personal", "notes.txt", "same bytes")
        val again = store.record("library", "message", "assistant", "personal", "notes.txt", "same bytes")

        assertEquals(first.id, again.id)
        assertEquals(1, store.find("library", "message", "personal").size)
        assertEquals("same bytes", File(File(root, "objects"), first.sha256).readText())

        store.discard(again)
        assertTrue(store.find("library", "message", "personal").isEmpty())
        assertTrue(File(File(root, "objects"), first.sha256).isFile)
    }
}
