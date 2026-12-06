package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * JdbcLedger keeps one connection per transaction rather than one per thread: the desktop has no
 * owner that closes the personal store, several independent stores open the same file, and tests
 * create transient stores. This test states the property that decision must preserve: after a
 * transaction returns, no handle is left that would stop the Windows installer from replacing the
 * file, and two stores on the same file do not corrupt each other.
 */
class PersonalStoreConnectionOwnershipTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun store(file: File) = PersonalStore(JdbcLedger(file))

    @Test fun finishedTransactionsReleaseTheDatabaseFile() {
        val database = File(temporary.root, "personal.sqlite3")
        val store = store(database)
        val id = CardId.new()
        store.transaction { put(Card(id, "可替换", document = "安装前保存")) }
        repeat(20) { store.cardDirectory() }
        assertEquals("安装前保存", store.card(id)?.document)

        val backup = File(temporary.root, "personal.sqlite3.backup")
        Files.move(database.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertTrue("The finished transaction left the database file open", backup.isFile)

        val reopened = store(backup)
        assertEquals("安装前保存", reopened.card(id)?.document)
    }

    @Test fun independentStoresOnOneFileSeeEachOthersCommittedWrites() {
        val database = File(temporary.root, "shared.sqlite3")
        val first = store(database)
        val second = store(database)
        val id = CardId.new()
        first.transaction { put(Card(id, "第一份", document = "初稿")) }
        assertEquals("初稿", second.card(id)?.document)
        second.transaction { put(Card(id, "第二份", document = "二稿")) }
        assertEquals("二稿", first.card(id)?.document)
        assertEquals("二稿", store(database).card(id)?.document)
    }
}
