package com.mindtravel.reduction.plugin.standard.chat.conversation

import com.mindtravel.reduction.plugin.standard.chat.conversation.SyncedTurns.Line
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The pure decisions behind PE03/PE04 and OB04/OB05, and the phone's read-once record (PE07/PE08). */
class SyncedTurnsTest {
    @get:Rule val temporary = TemporaryFolder()
    private val now = 1_000_000L
    private val window = 60_000L

    private fun user(id: String, at: Long = now, settled: Boolean = false) = Line(id, true, at, settled)
    private fun reply(id: String, at: Long = now) = Line(id, false, at)

    @Test fun pe03AFreshUnansweredQuestionFromThePhoneIsAnsweredOnce() {
        val lines = listOf(user("u0", now - 10), reply("r0", now - 9), user("u1"))
        assertEquals(SyncedTurns.Plan(emptyList(), listOf("u1")), SyncedTurns.plan(setOf("u0", "r0"), lines, now, window))
    }

    @Test fun pe04AQuestionAlreadyHereOrSettledOrAnsweredIsNotSubmittedAgain() {
        val lines = listOf(user("u1"))
        assertEquals(SyncedTurns.Plan(emptyList(), emptyList()), SyncedTurns.plan(setOf("u1"), lines, now, window))
        assertEquals(SyncedTurns.Plan(emptyList(), emptyList()), SyncedTurns.plan(emptySet(), listOf(user("u1", settled = true)), now, window))
        // Answered by the computer before the phone's copy arrived: only a reply after it counts.
        assertEquals(emptyList<String>(), SyncedTurns.plan(emptySet(), listOf(user("u1"), reply("r1")), now, window).answer)
    }

    @Test fun anOldBacklogArrivingAtTheFirstSyncAfterAnUpgradeIsLeftAlone() {
        val lines = listOf(user("old", now - window - 1), reply(SyncedTurns.BRANCH + "old", now - window - 1), user("late", now - window - 1))
        assertEquals(SyncedTurns.Plan(emptyList(), emptyList()), SyncedTurns.plan(emptySet(), lines, now, window))
    }

    @Test fun ob04AnOfflineBranchIsKeptAsHistoryWithoutARequest() {
        val lines = listOf(reply("r0", now - 50), user("q1", now - 5), user("q2", now - 4), reply(SyncedTurns.BRANCH + "a", now - 3))
        assertEquals(SyncedTurns.Plan(listOf("q1", "q2", SyncedTurns.BRANCH + "a"), emptyList()),
            SyncedTurns.plan(setOf("r0"), lines, now, window))
    }

    @Test fun ob05ABranchThatLeftWorkWakesTheMainLineOnItsQuestion() {
        val todo = SyncedTurns.BRANCH_TODO + "a"
        val lines = listOf(user("q1", now - 5), reply(todo, now - 4), user("q2", now - 3))
        assertEquals(SyncedTurns.Plan(listOf("q1", todo), listOf("q1", "q2")), SyncedTurns.plan(emptySet(), lines, now, window))
    }

    @Test fun pe07AndPe08EachReplyIsTakenOnceAcrossRestartsAndOlderOnesNever() {
        var clock = 100L
        val file = File(temporary.root, "heard.json")
        val first = HeardOnce(file) { clock }
        assertEquals(emptyList<String>(), first.take(listOf("before" to 99L)))
        clock = 200
        assertEquals(listOf("a"), first.take(listOf("a" to 150L)))
        assertEquals(emptyList<String>(), first.take(listOf("a" to 150L)))
        val reopened = HeardOnce(file) { clock }
        assertEquals(emptyList<String>(), reopened.take(listOf("a" to 150L)))
        assertEquals(listOf("b"), reopened.take(listOf("a" to 150L, "b" to 160L)))
    }
}
