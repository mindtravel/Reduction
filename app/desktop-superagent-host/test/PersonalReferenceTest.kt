package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** docs/plugin/harness/assistant-live-conversation.md BF01, BF02, BF05: the host reads a named file. */
class PersonalReferenceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun store(): PersonalStore = PersonalStore(JdbcLedger(File(folder.newFolder(), "personal.sqlite3")))

    private fun PersonalStore.attachment(id: String, at: Long, bytes: ByteArray) = transaction {
        val hash = putBlob(bytes.inputStream())
        val ref = AttachmentRef(AttachmentId(id), "$id.txt", "text/plain", hash)
        put(PersonalMessage(MessageId("message-$at"), "user", "用户原话", at, listOf(ref)))
        ref
    }

    @Test fun bf01AUserFileOnThisMessageKeepsItsMessageIdentity() {
        val store = store()
        val bytes = "用户发来的报告".toByteArray()
        val ref = store.attachment("att-1", 1L, bytes)
        val current = listOf(OriginAttachment(ref.id.value, ref.filename, ref.mediaType, ref.content.value))
        val resolved = PersonalReference.resolve(store, store.libraryId.value, "att-1", current)
        assertArrayEquals(bytes, resolved.bytes)
        assertEquals("att-1", resolved.original)
    }

    @Test fun bf02ACardOrEarlierFileIsReadByItsIdWithoutClaimingThisMessage() {
        val store = store()
        val bytes = byteArrayOf(0x25, 0x50, 0x44, 0x46)
        store.attachment("card-att-9", 2L, bytes)
        val resolved = PersonalReference.resolve(store, store.libraryId.value, "media:card-att-9", emptyList())
        assertArrayEquals(bytes, resolved.bytes)
        assertNull(resolved.original)
    }

    @Test fun bf05AFileOutsideThePersonalLibraryIsRefusedWithTheReason() {
        val store = store()
        val failure = assertThrows(IllegalArgumentException::class.java) {
            PersonalReference.resolve(store, store.libraryId.value, "workspace-internal", emptyList())
        }
        assertTrue(failure.message.orEmpty().contains("读不到"))
    }

    @Test fun aChangedLibraryOrMalformedReferenceIsRefused() {
        val store = store()
        val ref = store.attachment("att-1", 1L, "x".toByteArray())
        val current = listOf(OriginAttachment(ref.id.value, ref.filename, ref.mediaType, ref.content.value))
        assertThrows(IllegalArgumentException::class.java) {
            PersonalReference.resolve(store, "another-library", "att-1", current)
        }
        assertThrows(IllegalArgumentException::class.java) {
            PersonalReference.resolve(store, store.libraryId.value, "att-1\u0000", current)
        }
    }
}
