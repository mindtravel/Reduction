package com.mindtravel.reduction.feature.chat.data

import com.mindtravel.reduction.cards.library.CardPatch

import com.mindtravel.reduction.runtime.materials.BlobHash
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class CardTransactionTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun aFailedBatchDoesNotNotifyOrChangeAnyCard() {
        val cards = testCards(temporary.newFolder())
        val a = cards.create("A","first","intent")
        val before = cards.store.snapshot()
        val events = mutableListOf<String>()
        cards.onChange = { events += it }
        assertThrows(CardPatch.Invalid::class.java) {
            cards.patch("*** Move Card: A -> B\n*** Delete Card: missing")
        }
        assertEquals(before,cards.store.snapshot())
        assertTrue(events.isEmpty())
        cards.patch("*** Move Card: A -> B")
        assertEquals(a,cards.idOf("B"))
        assertEquals(listOf(a.value),events)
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
