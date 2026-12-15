package com.mindtravel.reduction.checks.application.feature.chat.data

import com.mindtravel.reduction.runtime.api.materials.BlobHash
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class CardTransactionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun batchAndFolderDeleteNotifyTheirAffectedIdsOnce() {
        val directory = temporary.newFolder()
        val cards = testCards(directory)
        val events = mutableListOf<String>()
        cards.onChange = { events += it }
        val first = cards.create("A", "first").value
        val second = cards.create("B", "second").value
        events.clear()
        cards.batch {
            cards.save(first, "changed first")
            cards.save(second, "changed second")
            cards.save(first, "changed first again")
        }
        assertEquals(1, events.size)
        assertEquals(setOf(first, second), org.json.JSONObject(events.single()).keySet())

        val folderIds = (0 until 3).map { cards.create("文件夹/$it", "body $it").value }
        events.clear()
        val receipt = cards.deleteFolder("文件夹", java.util.UUID.randomUUID().toString())
        assertEquals("deleted-folder", receipt.getString("status"))
        assertEquals(1, events.size)
        assertEquals(folderIds.toSet(), org.json.JSONObject(events.single()).keySet())
    }

    @Test fun saveAndSyncRejectAPurposeWriteThatWouldSplitTheCard() {
        val directory = temporary.newFolder()
        val cards = testCards(directory)
        val a = cards.create("A","first","intent")
        val events = mutableListOf<String>()
        cards.onChange = { events += it }
        assertThrows(IllegalArgumentException::class.java) {
            cards.save(a.value,"![missing](media:maaaaaaaaaaaa.png)","new intent")
        }
        val reopened = testCards(directory)
        assertEquals("first",reopened.read(a.value))
        assertEquals("intent",reopened.purpose(a.value))
        assertTrue(events.isEmpty())
    }
}
