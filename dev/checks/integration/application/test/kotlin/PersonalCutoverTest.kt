package com.mindtravel.reduction.checks.application

import com.mindtravel.reduction.plugin.standard.cards.openPersonalLibrary
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersonalCutoverTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun oldFilesWithoutACurrentDatabaseCannotCreateAnEmptyLibrary() {
        for (name in listOf("memos.json", "chat_history.json", "appearance.json", "backup-before-personal")) {
            val root = temp.newFolder()
            val source = File(root, name).apply { writeText("original bytes") }
            var connected = false
            assertThrows(IllegalStateException::class.java) {
                openPersonalLibrary(root) { connected = true; JdbcLedger(File(root, "personal.sqlite3")) }
            }
            assertFalse(connected)
            assertFalse(File(root, "personal.sqlite3").exists())
            assertEquals("original bytes", source.readText())
        }
    }

    @Test fun oldCardDirectoryAndZeroLengthDatabaseAreNotAFreshInstallation() {
        val root = temp.newFolder()
        val original = File(root,"cards/saved.md").apply { parentFile.mkdirs(); writeText("keep me") }
        val empty = File(root,"personal.sqlite3").apply { createNewFile() }
        assertThrows(IllegalStateException::class.java) { openPersonalLibrary(root) { error("must not connect") } }
        assertEquals(0L, empty.length())
        assertEquals("keep me", original.readText())
    }

    @Test fun currentDatabaseRemainsAuthoritativeWithArchivedFilesPresent() {
        val root = temp.newFolder()
        fun open() = openPersonalLibrary(root) { JdbcLedger(File(root,"personal.sqlite3")) }
        val store = open()
        store.transaction { put(PersonalMessage(MessageId("saved"), "user", "current", 7)) }
        File(root,"chat_history.json").writeText("[not parsed]")
        File(root,"cards").mkdir()
        assertEquals(store.snapshot(),open().snapshot())
        assertEquals("[not parsed]", File(root,"chat_history.json").readText())
    }

    @Test fun failedOldImportCannotMakeAnEmptyCurrentDatabaseAuthoritative() {
        val root = temp.newFolder()
        val store = PersonalStore(JdbcLedger(File(root,"personal.sqlite3")))
        val source = File(root,"chat_history.json").apply { writeText("preserve this source") }
        assertThrows(IllegalStateException::class.java) {
            openPersonalLibrary(root) { JdbcLedger(File(root,"personal.sqlite3")) }
        }
        assertNull(store.transaction { meta("library.runtime.schema") })
        assertTrue(store.messages().isEmpty())
        assertEquals("preserve this source",source.readText())
    }

    @Test fun unreadableExistingDatabaseCannotFallBackToAnEmptyLibrary() {
        val root = temp.newFolder()
        val file = File(root,"personal.sqlite3").apply { writeText("not a database") }
        val before = file.readBytes()
        assertThrows(Exception::class.java) { openPersonalLibrary(root) { JdbcLedger(file) } }
        assertArrayEquals(before,file.readBytes())
    }
}
