package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.library.Blob
import com.mindtravel.reduction.data.storage.library.CardSuggestion
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.MemoId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMemo
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalPreferences
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.storage.library.SharingPolicy
import com.mindtravel.reduction.data.storage.library.SuggestionId
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.data.storage.JdbcLedger
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PersonalStoreTest {
    @get:Rule val temporary = TemporaryFolder()
    private fun db(name: String = "personal.sqlite") = File(temporary.root, name)
    private fun open(name: String = "personal.sqlite") = PersonalStore(JdbcLedger(db(name)))

    @Test fun cardIdentityAttachmentsAndEverySavedMessageSurviveReopenAndCopy() {
        val lib = open()
        val a = CardId.new()
        val b = CardId.new()
        val body = "🍵个人资料".repeat(20000)
        val file = ByteArray(350079) { (it * 37).toByte() }
        val notice = AtomicInteger()
        val observed = lib.observe { notice.incrementAndGet() }
        val first = lib.transaction {
            put(Card(a, "A", "个人", body, "原件检查"))
            put(Card(b, "B", document = "独立卡"))
            val pdf = attach(a, "原件.pdf", "application/pdf", file.inputStream())
            val second = attach(a, "副本.pdf", "application/pdf", file.inputStream())
            assertNotEquals(pdf.id, second.id)
            assertEquals(pdf.content, second.content)
            renameCard(a, "B")
            assertEquals(setOf(a,b), cards().filter { it.title == "B" }.map { it.id }.toSet())
            renameCard(a, "C")
            repeat(125) { put(PersonalMessage(MessageId("message-$it"), "user", "已保存 $it", it.toLong())) }
            put(PersonalMemo(MemoId("memo"), "买菜", "2026-11-25", "MORNING"))
            put(CardSuggestion(SuggestionId("suggest"), a, "个人", "", "", "保留", false, 10))
            setPreferences(PersonalPreferences("zh", "night"))
            setSharingPolicy(SharingPolicy(publicCards = setOf(b), privateCards = setOf(a)))
            setMeta("device", "DEVICE_KEY_MARKER")
            pdf
        }
        assertEquals(1, notice.get())
        observed.close()
        assertArrayEquals(file, lib.openOriginal(first.id).use(InputStream::readBytes))
        val saved = open().snapshot()
        assertEquals(125, saved.messages.size)
        assertEquals(1, saved.blobs.size)
        assertEquals(body, (saved.cards.getValue(a) as Record.Present).value.document)
        assertEquals("C", (saved.cards.getValue(a) as Record.Present).value.title)
        assertEquals("独立卡", (saved.cards.getValue(b) as Record.Present).value.document)
        val peer = PersonalStore(JdbcLedger(db("peer.sqlite")), saved.libraryId)
        peer.transaction { replace(saved) }
        assertEquals(saved, peer.snapshot())
        assertNull(peer.transaction { meta("device") })
        assertArrayEquals(file, peer.openOriginal(first.id).use(InputStream::readBytes))
    }

    @Test fun incompleteOrForeignSnapshotAndPartialUploadRollBack() {
        val lib = open()
        val id = CardId.new()
        lib.transaction { put(Card(id, "before")); attach(id, "first.jpg", "image/jpeg", byteArrayOf(11,22).inputStream()) }
        val before = lib.snapshot()
        val notice = AtomicInteger()
        lib.observe { notice.incrementAndGet() }
        val variants = listOf(
            before.copy(libraryId = LibraryId.new()),
            before.copy(blobs = emptyMap()),
            before.copy(blobs = before.blobs.mapValues { Blob(byteArrayOf(44)) }),
            before.copy(cards = emptyMap(), blobs = emptyMap())
        )
        for (bad in variants) {
            assertThrows(IllegalArgumentException::class.java) {
                lib.transaction { setMeta("baseline", "late"); replace(bad) }
            }
            assertEquals(before, open().snapshot())
            assertNull(lib.transaction { meta("baseline") })
        }
        val broken = object : InputStream() {
            var parts = 0
            override fun read(): Int = throw IOException("interrupted")
            override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                if (++parts > 2) throw IOException("interrupted")
                bytes.fill(9, off, off + len)
                return len
            }
        }
        assertThrows(IOException::class.java) {
            lib.transaction { renameCard(id, "tentative"); attach(id, "broken.pdf", "application/pdf", broken) }
        }
        assertEquals(0, notice.get())
        assertEquals(before, open().snapshot())
    }

    @Test fun deletesAreExplicitAndOnlyReachableBytesLeaveTheLibrary() {
        val lib = open()
        val id = CardId.new()
        val message = MessageId.new()
        val bytes = "user-visible".toByteArray()
        val ref = lib.transaction {
            put(Card(id, "draft"))
            val ref = attach(id, "reply.txt", "text/plain", bytes.inputStream())
            put(PersonalMessage(message, "assistant", "published", 3, listOf(ref)))
            putBlob("workspace-only".byteInputStream())
            ref
        }
        assertEquals(setOf(ref.content), lib.snapshot().blobs.keys)
        lib.transaction { deleteCard(id) }
        assertEquals(Record.Deleted, lib.snapshot().cards[id])
        assertArrayEquals(bytes, lib.openOriginal(ref.id).use(InputStream::readBytes))
        lib.transaction { deleteMessage(message) }
        val after = lib.snapshot()
        assertEquals(Record.Deleted, after.messages[message])
        assertTrue(after.blobs.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { lib.openOriginal(ref.id) }
        assertThrows(IllegalArgumentException::class.java) { lib.transaction { replace(after.copy(cards = emptyMap())) } }
        assertEquals(after, open().snapshot())
    }

    @Test fun pairingAndNestedWriteFailureRollbackAndReadersSeeWholeCommits() {
        val writer = open()
        val reader = open()
        val original = writer.libraryId
        val adopted = LibraryId.new()
        assertThrows(IllegalStateException::class.java) {
            writer.transaction {
                adoptLibraryId(original, adopted)
                runCatching { writer.transaction { setMeta("forbidden", "partial"); error("abort") } }
            }
        }
        assertEquals(original, reader.libraryId)
        assertNull(reader.transaction { meta("forbidden") })
        val first = Card(CardId.new(), "one")
        val second = Card(CardId.new(), "two")
        val halfway = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val write = pool.submit {
                writer.transaction {
                    put(first)
                    halfway.countDown()
                    check(finish.await(5, TimeUnit.SECONDS))
                    put(second)
                }
            }
            assertTrue(halfway.await(5, TimeUnit.SECONDS))
            assertEquals(emptySet<CardId>(), reader.snapshot().cards.keys)
            finish.countDown()
            write.get(5, TimeUnit.SECONDS)
            assertEquals(setOf(first.id, second.id), reader.snapshot().cards.keys)
        } finally {
            finish.countDown()
            pool.shutdownNow()
        }
    }

    @Test fun aMemoRepeatRuleSurvivesSnapshotAndAnOldRowReadsAsNonRepeating() {
        val lib = open()
        lib.transaction {
            put(PersonalMemo(MemoId("weekly"), "交周报", "2026-11-17", repeat = "WEEKLY"))
            put(PersonalMemo(MemoId("old"), "换灯泡", "2026-11-18"))
        }
        val saved = open().snapshot()
        val weekly = (saved.memos.getValue(MemoId("weekly")) as Record.Present).value
        val old = (saved.memos.getValue(MemoId("old")) as Record.Present).value
        assertEquals("WEEKLY", weekly.repeat)
        assertNull(old.repeat)
        val peer = PersonalStore(JdbcLedger(db("peer.sqlite")), saved.libraryId)
        peer.transaction { replace(saved) }
        val copied = peer.snapshot()
        assertEquals("WEEKLY", (copied.memos.getValue(MemoId("weekly")) as Record.Present).value.repeat)
        assertNull((copied.memos.getValue(MemoId("old")) as Record.Present).value.repeat)
    }

    @Test fun aMessageSavedBeforeThePointerContextStillLoads() {
        open().transaction { put(PersonalMessage(MessageId("m1"), "user", "早上好", 5)) }
        // Rewrite the stored row to the three fields every earlier version wrote.
        java.sql.DriverManager.getConnection("jdbc:sqlite:" + db().path).use { raw ->
            raw.createStatement().use { it.executeUpdate("UPDATE content_parts SET body='[\"user\",\"早上好\",5]' WHERE kind='message' AND id='m1'") }
        }
        val message = open().messages().single()
        assertEquals("早上好", message.content)
        assertNull(message.pointerContext)
    }
}
