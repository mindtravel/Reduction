package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistenceShutdownTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun closingTheStoreLeavesOneStandaloneDatabaseWithoutWal() {
        val directory = temporary.newFolder()
        val database = File(directory, "personal.sqlite3")
        val store = PersonalStore(JdbcLedger(database))
        val id = CardId.new()
        store.transaction { put(Card(id, "卡", document = "<p>正文</p>")) }
        val library = store.libraryId
        store.close()
        assertFalse("clean shutdown must remove the WAL side file", Files.exists(File(directory, "personal.sqlite3-wal").toPath()))
        assertFalse("clean shutdown must remove the SHM side file", Files.exists(File(directory, "personal.sqlite3-shm").toPath()))
        val reopened = PersonalStore(JdbcLedger(database))
        assertEquals(library, reopened.libraryId)
        assertEquals("<p>正文</p>", reopened.card(id)?.document)
        reopened.close()
    }
}
