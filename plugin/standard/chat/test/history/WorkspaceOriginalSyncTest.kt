package com.mindtravel.reduction.plugin.standard.chat.history

import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.AttachmentId




import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class WorkspaceOriginalSyncTest {
    @get:Rule val temp = TemporaryFolder()
    private inner class Fixture(attachment: Boolean = false) {
        val root = temp.newFolder()
        val store = PersonalStore(JdbcLedger(File(root, "personal.sqlite3")))
        val bytes = "原始文件\n完整字节 😀".toByteArray()
        val message = store.transaction {
            val attachments = if (attachment) listOf(AttachmentRef(AttachmentId.new(), "原始 资料.txt",
                "text/plain", putBlob(bytes.inputStream()))) else emptyList()
            PersonalMessage(MessageId.new(), "user", "请核对原件，不要改写我的要求。", 123, attachments).also { put(it) }
        }
        val origin = HistoryRepository(store, File(root, "context")) { null }.dispatchOrigin(message.id.value, message.at)
        var calls = 0
        var returned: ChiefDispatchOrigin? = null
        fun run(origin: ChiefDispatchOrigin = this.origin, signal: CancelSignal = CancelSignal(), sync: () -> Unit = {}): ChiefDispatchOrigin =
            synchronizeWorkspaceOriginal(store, origin, signal) { calls++; sync() }.also { returned = it }
        fun record(name: String, edge: String) {
            System.getProperty("workspaceReceiptEvidence")?.let { dir ->
                val snapshot = store.transaction { libraryId.value to message(message.id) }
                val observation = JSONObject().put("event", edge).put("state", if (returned == null) "Saved" else "Ready")
                    .put("returned", returned?.let { JSONObject().put("libraryId", it.libraryId).put("messageId", it.messageId) } ?: JSONObject.NULL)
                    .put("beforeLibrary", origin.libraryId).put("afterLibrary", snapshot.first)
                    .put("sameMessage", snapshot.second == message).put("syncCalls", calls)
                File(dir).mkdirs(); File(dir, "sync-$name.json").writeText(JSONObject().put("trace", JSONArray().put(observation)).toString(2))
            }
        }
    }
    @Test fun textOnlyMessageStillSynchronizesAndReturnsPersistedIdentity() {
        val f = Fixture()
        assertEquals(f.origin, f.run())
        assertEquals(1, f.calls)
        f.record("same", "SX01")
    }
    @Test fun libraryAdoptionReturnsIdentityReadAfterRealMigrationAndPreservesOriginalBytes() {
        val f = Fixture(true)
        val adopted = LibraryId.new()
        val received = f.run { f.store.transaction { adoptLibraryId(libraryId, adopted) } }
        assertEquals(adopted.value, received.libraryId)
        assertEquals(f.origin.messageId, received.messageId)
        assertEquals(f.origin.attachments, received.attachments)
        assertEquals(f.message, f.store.transaction { message(f.message.id) })
        assertArrayEquals(f.bytes, f.store.openOriginal(f.message.attachments.single().id).use { it.readBytes() })
        val independent = PersonalStore(JdbcLedger(File(f.root, "personal.sqlite3")))
        assertEquals(adopted, independent.libraryId)
        assertEquals(f.message, independent.transaction { message(f.message.id) })
        f.record("adopted", "SX02")
    }
    @Test fun wrongLibraryConversationTimestampAndManifestCannotStartSync() {
        val f = Fixture(true)
        val wrong = listOf(f.origin.copy(libraryId = "foreign-library"),
            f.origin.copy(conversationId = "foreign-conversation"), f.origin.copy(at = 124),
            f.origin.copy(attachments = emptyList()))
        for (origin in wrong) assertThrows(IllegalArgumentException::class.java.takeIf { origin.conversationId != f.origin.conversationId }
            ?: IllegalStateException::class.java) { f.run(origin) }
        assertEquals(0, f.calls)
        assertNull(f.returned)
        f.record("identity", "SX04")
    }
    @Test fun synchronizationMustNotChangeTheCapturedBodyTimestampRoleOrAttachments() {
        val mutations: List<(PersonalMessage) -> PersonalMessage> = listOf(
            { it.copy(content = "different body") }, { it.copy(at = it.at + 1) },
            { it.copy(role = "assistant") }, { it.copy(attachments = emptyList()) })
        for ((index, mutation) in mutations.withIndex()) {
            val f = Fixture(true)
            assertThrows(IllegalStateException::class.java) {
                f.run {
                    f.store.transaction {
                        adoptLibraryId(libraryId, LibraryId.new())
                        put(mutation(f.message))
                    }
                }
            }
            assertNull(f.returned)
            f.record("changed-$index", "SX04")
        }
    }
    @Test fun failedOrCancelledSyncCannotReturnASubmittableReference() {
        val failed = Fixture()
        assertThrows(IllegalStateException::class.java) { failed.run { error("transport unavailable") } }
        assertNull(failed.returned); failed.record("failed", "SX03")
        val cancelled = Fixture(true)
        val signal = CancelSignal()
        assertThrows(CancellationException::class.java) { cancelled.run(signal = signal) { signal.cancel() } }
        assertNull(cancelled.returned); cancelled.record("cancelled", "SX03")
    }
}
