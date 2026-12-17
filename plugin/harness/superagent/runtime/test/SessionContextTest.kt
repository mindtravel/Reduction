package com.mindtravel.reduction.plugin.harness.superagent.runtime

import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.RecentTurns
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionContextTest {
    private fun turn(n: Int, size: Int): List<ChatMessage> = listOf(
        ChatMessage(Role.USER, "u$n"),
        ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("call-$n", "search", "{}"))),
        ChatMessage(Role.TOOL, "x".repeat(size), toolCallId = "call-$n"),
        ChatMessage(Role.ASSISTANT, "a$n"))
    private fun sent(history: List<ChatMessage>, start: Int) = history.drop(start).sumOf(RecentTurns::bytes)

    @Test fun aShortHistoryIsSentWhole() {
        val history = (1..5).flatMap { turn(it, 100) }
        assertEquals(0, RecentTurns(10_000, 5_000).start(history))
    }

    @Test fun aLongHistoryIsCutToTheBudgetAtAUserMessage() {
        val history = (1..200).flatMap { turn(it, 1_000) }
        val start = RecentTurns(50_000, 20_000).start(history)
        assertTrue(start > 0)
        assertEquals(Role.USER, history[start].role)
        assertTrue(sent(history, start) <= 20_000)
        // Cutting one turn earlier would already be over the low mark: nothing recent was given up needlessly.
        assertTrue(sent(history, start - 4) > 20_000)
    }

    @Test fun theRequestKeepsItsBeginningUntilTheNextCut() {
        val window = RecentTurns(50_000, 20_000)
        val history = (1..200).flatMap { turn(it, 1_000) }.toMutableList()
        val first = window.start(history)
        history += turn(201, 1_000)
        assertEquals(first, window.start(history))
        for (n in 202..260) history += turn(n, 1_000)
        val later = window.start(history)
        assertTrue(later > first)
        assertTrue(sent(history, later) <= 20_000)
    }

    @Test fun theLatestTurnIsSentWholeEvenWhenItAloneIsOverTheBudget() {
        val history = (1..3).flatMap { turn(it, 100) } + turn(4, 90_000)
        val start = RecentTurns(50_000, 20_000).start(history)
        assertEquals(12, start)
        assertEquals("u4", history[start].content)
    }

    @Test fun aToolResultThatArrivesMidTurnTriggersTheCutBeforeTheNextStep() {
        val window = RecentTurns(50_000, 20_000)
        val history = (1..40).flatMap { turn(it, 1_000) }.toMutableList()
        assertEquals(0, window.start(history))
        history += ChatMessage(Role.USER, "u41")
        history += ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("call-41", "search", "{}")))
        history += ChatMessage(Role.TOOL, "x".repeat(15_000), toolCallId = "call-41")
        val start = window.start(history)
        assertTrue(start > 0)
        assertTrue(sent(history, start) <= 20_000)
        assertEquals(Role.USER, history[start].role)
    }

    @Test fun aRefusalForLengthHalvesWhatIsSentAndStopsAtAFloor() {
        val window = RecentTurns(50_000, 20_000)
        val history = (1..200).flatMap { turn(it, 1_000) }
        val before = window.start(history)
        assertTrue(window.tighten())
        val after = window.start(history + turn(201, 100_000).take(1))
        assertTrue(after >= before)
        repeat(3) { assertTrue(window.tighten()) }
        assertFalse(window.tighten())
    }

    @Test fun aPictureMessageIsCountedAtItsRealBase64Size() {
        val picture = ChatImage("screen.png", "image/png", "A".repeat(100_000))
        val history = (1..2).flatMap { turn(it, 100) } + listOf(
            ChatMessage(Role.USER, "p1", images = listOf(picture)),
            ChatMessage(Role.USER, "p2", images = listOf(picture)))
        val start = RecentTurns(150_000, 100_100).start(history)
        assertTrue("两张 100 000 字符的图片应触发裁剪", start > 0)
        assertTrue(sent(history, start) <= 100_100)
    }

    @Test fun aPictureOnlyHistoryIsTrimmedByRealBase64Size() {
        val picture = ChatImage("screen.png", "image/png", "A".repeat(100_000))
        val history = (1..4).map { ChatMessage(Role.USER, "画面$it", images = listOf(picture)) }
        val start = RecentTurns(250_000, 150_000).start(history)
        assertTrue("纯图片历史应触发裁剪", start > 0)
        assertTrue(sent(history, start) <= 150_000)
    }
}
