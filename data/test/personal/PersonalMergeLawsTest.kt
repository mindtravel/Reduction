package com.mindtravel.reduction.data.personal

import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalSnapshot
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.sync.PersonalBaseline
import com.mindtravel.reduction.data.sync.PersonalMerge
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.CardId

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Laws are intentionally scoped: conflicting edits keep a primary, so general commutativity is not promised. */
class PersonalMergeLawsTest {
    private val a = CardId("law-card-a")
    private val b = CardId("law-card-b")
    private val initial = PersonalSnapshot(LibraryId("law-library"), cards = mapOf(
        a to Record.Present(Card(a, "A", document = "base-a")),
        b to Record.Present(Card(b, "B", document = "base-b"))
    ))
    private val baseline = PersonalBaseline.from(initial)

    private fun edit(id: CardId, value: String) = initial.copy(cards = initial.cards +
        (id to Record.Present((initial.cards.getValue(id) as Record.Present).value.copy(document = value))))

    @Test fun disjointEntityEditsCommuteAndPreserveBothIndependentChanges() {
        for (left in listOf("", "short", "汉字🍵".repeat(64))) {
            for (right in listOf("", "other", "second\nbody")) {
                val primary = edit(a, left)
                val other = edit(b, right)
                val merged = PersonalMerge.merge(baseline, primary, other)
                assertEquals(merged, PersonalMerge.merge(baseline, other, primary))
                assertEquals(left, (merged.cards.getValue(a) as Record.Present).value.document)
                assertEquals(right, (merged.cards.getValue(b) as Record.Present).value.document)
                assertTrue(merged.conflicts.isEmpty())
                assertEquals("base-a", (initial.cards.getValue(a) as Record.Present).value.document)
                merged.validate()
            }
        }
    }

    @Test fun replayingTheSameConflictDoesNotCreateMoreCopiesOrDiscardEitherBody() {
        for (body in listOf("phone", "汉字🍵", "line1\nline2")) {
            val primary = edit(a, "desktop")
            val other = edit(a, body)
            val committed = PersonalMerge.merge(baseline, primary, other)
            assertEquals(1, committed.conflicts.size)
            assertEquals(setOf("desktop", body), committed.cards.values
                .filterIsInstance<Record.Present<Card>>().map { it.value }
                .filter { it.id != b }.map { it.document }.toSet())
            repeat(5) {
                assertEquals(committed, PersonalMerge.merge(baseline, committed, other))
            }
        }
    }

    @Test fun identicalSnapshotsAreIdempotentIncludingExplicitTombstones() {
        val deleted = initial.copy(cards = initial.cards + (a to Record.Deleted))
        for (snapshot in listOf(initial, edit(a, "new"), deleted)) {
            assertEquals(snapshot, PersonalMerge.merge(baseline, snapshot, snapshot))
        }
        assertEquals(Record.Deleted, PersonalMerge.merge(baseline, deleted, deleted).cards[a])
    }
}
