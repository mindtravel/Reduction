package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

class SummaryContextTest {
    private val info = SessionInfo("orchestrator-abcdef", "/isolated/workspace", "dsh-superagent orchestrator", SessionRole.orchestrator)
    private val direct = Executor { it.run() }

    private class FakeCards : SummaryCardStore {
        class Entry(val id: String, val path: String, var text: String)
        val entries = linkedMapOf<String, Entry>()
        private var next = 0
        override fun read(cardId: String?, path: String): SummaryCard? {
            val entry = if (cardId != null) entries[cardId] ?: return null
            else entries.values.firstOrNull { it.path == path } ?: return null
            return SummaryCard(entry.id, entry.text)
        }
        override fun write(cardId: String?, path: String, text: String): SummaryCard {
            val existing = cardId?.let { entries[it] } ?: entries.values.firstOrNull { it.path == path }
            val entry = existing ?: Entry("card-${++next}", path, text).also { entries[it.id] = it }
            entry.text = text
            return SummaryCard(entry.id, text)
        }
        fun edit(id: String, text: String) { entries.getValue(id).text = text }
        fun delete(id: String) { entries.remove(id) }
    }

    private class Recording(private val answer: (Int, List<ChatMessage>) -> String) : SummaryModel {
        val calls = CopyOnWriteArrayList<List<ChatMessage>>()
        override fun summarize(messages: List<ChatMessage>, cancellation: CancelSignal): String {
            calls += messages
            cancellation.ensureActive()
            return answer(calls.size, messages)
        }
    }

    private fun turn(n: Int, toolSecret: String = "TOOL_SECRET_$n") = listOf(
        ChatMessage(Role.USER, "u$n 请记住卡片名 计划卡$n 路径 /work/plan$n"),
        ChatMessage(Role.ASSISTANT, null, listOf(ToolCall("call-$n", "read", "{\"path\":\"/work/plan$n\"}"))),
        ChatMessage(Role.TOOL, toolSecret, toolCallId = "call-$n"),
        ChatMessage(Role.ASSISTANT, "a$n 收到，已经完成第 $n 件")
    )

    private fun context(
        summarizer: SummaryModel,
        cards: SummaryCardStore,
        observe: (String, JSONObject) -> Unit = { _, _ -> },
        executor: Executor? = direct,
        timeoutMs: Long = 60_000,
        window: RecentTurns = RecentTurns(1_600, 800)
    ) = SummarySessionContext(
        info = info, summarizer = summarizer, cards = cards, window = window,
        observe = observe, executor = executor, timeoutMs = timeoutMs
    )

    private fun drive(context: SummarySessionContext, history: MutableList<ChatMessage>, turns: Int,
                      each: (Int, Int, ChatMessage?) -> Unit = { _, _, _ -> }) {
        for (n in 1..turns) {
            history += turn(n)
            val first = context.start(history)
            context.prepare(history)
            each(n, first, context.preface(history))
        }
    }

    @Test fun aCutMergesDroppedTurnsAndThePreviousSummaryIntoOneUpdatedCard() {
        val cards = FakeCards()
        val summarizer = Recording { n, messages -> "摘要$n-${if (messages.last().content!!.contains("已有的摘要：\n（还没有）")) "first" else "next"}" }
        val context = context(summarizer, cards)
        val history = mutableListOf<ChatMessage>()
        val starts = mutableListOf<Pair<Int, Int>>()
        drive(context, history, 14) { n, first, preface ->
            starts += n to first
            if (first > 0) assertNotNull("a summary is sent after the cut at turn $n", preface)
        }
        val cuts = starts.zipWithNext().filter { (a, b) -> b.second > a.second }
        assertEquals("two cuts should happen in this history", 2, cuts.size)
        val firstCutTurn = cuts[0].second.first
        val secondCutTurn = cuts[1].second.first

        assertEquals("one rolling card, not one card per cut", 1, cards.entries.size)
        val entry = cards.entries.values.single()
        assertEquals("助手记忆/主对话·abcdef", entry.path)
        assertTrue("both cuts asked the summary model", summarizer.calls.size >= 2)
        val firstPrompt = summarizer.calls.first().last().content!!
        assertTrue(firstPrompt.contains("（还没有）"))
        assertTrue("dropped user text reaches the summary model", firstPrompt.contains("u1"))
        assertFalse("kept turns stay out of the summary input", firstPrompt.contains("u${firstCutTurn + 1}"))
        val rollingPrompt = summarizer.calls.last().last().content!!
        assertTrue("the previous summary is folded into the next summary", rollingPrompt.contains("已有的摘要：\n摘要"))
        assertTrue("new dropped turns are folded into the next summary", rollingPrompt.contains("u${firstCutTurn + 1}").not())
        assertEquals(entry.id, cards.entries.keys.single())
        val lastPreface = context.preface(history)
        assertNotNull(lastPreface)
        assertTrue(lastPreface!!.content!!.startsWith(ConversationSummary.PREFACE))
        assertTrue("the card holds the latest summary", entry.text.isNotEmpty())
        assertEquals("the stored history is never changed", 14 * 4, history.size)
        context.close()
    }

    @Test fun theRequestPrefaceAndStartStayByteStableBetweenCuts() {
        val cards = FakeCards()
        val summarizer = Recording { n, _ -> "摘要$n" }
        val context = context(summarizer, cards)
        val history = mutableListOf<ChatMessage>()
        var firstCutTurn = -1
        var secondCutTurn = -1
        val snapshots = mutableListOf<Triple<Int, String?, String?>>()
        drive(context, history, 14) { n, first, preface ->
            if (first > 0 && firstCutTurn < 0) firstCutTurn = n
            else if (first > 0 && firstCutTurn > 0 && secondCutTurn < 0 && n > firstCutTurn) {
                val previous = snapshots.last()
                if (first != previous.first || preface?.content != previous.third) secondCutTurn = n
            }
            snapshots += Triple(first, preface?.toJson()?.toString(), preface?.content)
        }
        assertTrue("expected two cuts", secondCutTurn > firstCutTurn)
        val between = snapshots.filter { it.third != null }
        val stable = between.takeWhile { it.first == between.first().first && it.third == between.first().third }
        assertTrue("there must be several requests between the cuts", stable.size >= 3)
        assertEquals("every request between the cuts has the same preface bytes", 1, stable.map { it.second }.distinct().size)
        assertEquals(1, stable.map { it.first }.distinct().size)
        context.close()
    }

    @Test fun aUserEditedCardIsSentAndFoldedIntoTheNextSummary() {
        val cards = FakeCards()
        val summarizer = Recording { n, _ -> "摘要$n" }
        val context = context(summarizer, cards)
        val history = mutableListOf<ChatMessage>()
        var cutAt = -1
        drive(context, history, 14) { n, first, _ ->
            if (first > 0 && cutAt < 0) cutAt = n
            if (n == cutAt) {
                val id = cards.entries.keys.single()
                cards.edit(id, "用户改写的摘要")
            }
            if (n == cutAt + 1) {
                val preface = context.preface(history)
                assertNotNull(preface)
                assertTrue("the person's edit is what the next request sends", preface!!.content!!.contains("用户改写的摘要"))
            }
        }
        assertTrue(cutAt > 0)
        assertTrue("the person's edit is the previous summary at the next cut",
            summarizer.calls.any { it.last().content!!.contains("已有的摘要：\n用户改写的摘要") })
        assertEquals(1, cards.entries.size)
        context.close()
    }

    @Test fun aDeletedCardStopsBeingSentUntilTheNextCutRegeneratesIt() {
        val cards = FakeCards()
        val summarizer = Recording { n, _ -> "摘要$n" }
        val context = context(summarizer, cards)
        val history = mutableListOf<ChatMessage>()
        var cutAt = -1
        var deletedId = ""
        var callsBeforeDelete = 0
        var deadlineCut = false
        drive(context, history, 14) { n, first, preface ->
            if (first > 0 && cutAt < 0) {
                cutAt = n
                deletedId = cards.entries.keys.single()
                cards.delete(deletedId)
                callsBeforeDelete = summarizer.calls.size
                assertNull("a deleted card is not sent", context.preface(history))
            } else if (cutAt > 0 && n > cutAt) {
                if (!deadlineCut && first > 0 && cards.entries.isNotEmpty()) {
                    deadlineCut = true
                    assertTrue("a deleted card is recreated at the next cut", cards.entries.keys.single() != deletedId)
                    assertNotNull(context.preface(history))
                }
            }
        }
        assertTrue(cutAt > 0)
        assertTrue("the next cut regenerates the card", deadlineCut)
        assertEquals(1, cards.entries.size)
        val afterDelete = summarizer.calls.drop(callsBeforeDelete)
        assertTrue("regeneration starts without the deleted summary",
            afterDelete.any { it.last().content!!.contains("已有的摘要：\n（还没有）") })
        assertTrue("the deleted summary is not folded in",
            afterDelete.none { it.last().content!!.contains("已有的摘要：\n摘要1") })
        context.close()
    }

    @Test fun aFailingSummaryModelFallsBackToThePlainCutAndLogsOneDiagnostic() {
        val cards = FakeCards()
        val observed = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val summarizer = SummaryModel { _, _ -> throw IllegalStateException("model down") }
        val context = context(summarizer, cards, observe = { type, data -> observed += type to data })
        val history = mutableListOf<ChatMessage>()
        val plainHistory = mutableListOf<ChatMessage>()
        val plain = RecentTurns(1_600, 800)
        val starts = mutableListOf<Int>()
        for (n in 1..14) {
            history += turn(n)
            plainHistory += turn(n)
            val first = context.start(history)
            context.prepare(history)
            starts += first
            assertEquals("the plain cut is unchanged when the summary fails", plain.start(plainHistory), first)
            assertNull(context.preface(history))
        }
        assertTrue(starts.any { it > 0 })
        assertTrue(cards.entries.isEmpty())
        assertTrue("failure writes a diagnostic log", observed.any { it.first == "context.summary.failed" })
        context.close()
    }

    @Test fun aSummaryTimeoutIsLoggedAndTheCutStillHappens() {
        val cards = FakeCards()
        val observed = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val summarizer = SummaryModel { _, cancellation ->
            cancellation.onCancel { cancelled.countDown() }
            started.countDown()
            cancelled.await(5, TimeUnit.SECONDS)
            cancellation.ensureActive()
            "late summary"
        }
        val context = context(summarizer, cards, observe = { type, data -> observed += type to data },
            executor = null, timeoutMs = 80)
        val history = mutableListOf<ChatMessage>()
        for (n in 1..8) {
            history += turn(n)
            assertEquals(0, context.start(history))
            context.prepare(history)
        }
        assertTrue("summary model was called near the limit", started.await(2, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (observed.none { it.first == "context.summary.timeout" } && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("timeout writes a diagnostic log: $observed", observed.any { it.first == "context.summary.timeout" })
        history += turn(9)
        history += turn(10)
        val cut = context.start(history)
        assertTrue("the cut still happens after a timeout", cut > 0)
        assertNull("no summary is sent after a failed summary", context.preface(history))
        context.close()
    }

    @Test fun aSlowSummaryNeverDelaysTheCutRequest() {
        val cards = FakeCards()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val summarizer = SummaryModel { _, _ ->
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            "慢摘要"
        }
        val context = context(summarizer, cards, executor = null, timeoutMs = 60_000)
        val history = mutableListOf<ChatMessage>()
        for (n in 1..8) {
            history += turn(n)
            context.start(history)
            context.prepare(history)
        }
        assertTrue("summary model started in the background", started.await(2, TimeUnit.SECONDS))
        history += turn(9)
        history += turn(10)
        val begin = System.nanoTime()
        val cut = context.start(history)
        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin)
        assertTrue("the cut must not wait for the summary model (took ${elapsedMs}ms)", elapsedMs < 1500)
        assertTrue(cut > 0)
        assertNull("the cut falls back without a ready summary", context.preface(history))
        release.countDown()
        context.close()
    }

    @Test fun theSummaryInstructionNamesWhatToKeepAndWhatToLeaveOutAndCapsTheLength() {
        val cards = FakeCards()
        val summarizer = Recording { _, _ -> "长".repeat(3_000) }
        val context = context(summarizer, cards)
        val history = mutableListOf<ChatMessage>()
        drive(context, history, 14)
        val call = summarizer.calls.first()
        assertEquals(Role.SYSTEM, call.first().role)
        val instruction = call.first().content!!
        for (word in listOf("用户", "偏好", "纠正", "决定", "未完成", "工单号", "卡片名", "文件路径", "记住", "寒暄", "工具", "编造", "2000")) {
            assertTrue("instruction mentions $word", instruction.contains(word))
        }
        val prompt = call.last().content!!
        assertTrue("transcript keeps the user's words and identifiers", prompt.contains("u1 请记住卡片名 计划卡1 路径 /work/plan1"))
        assertTrue("transcript keeps the assistant's words", prompt.contains("a1 收到"))
        assertFalse("raw tool output is not handed to the summary model", prompt.contains("TOOL_SECRET_1"))
        val stored = cards.entries.values.single().text
        assertTrue("the stored summary respects the length cap: ${stored.length}", stored.codePointCount(0, stored.length) <= ConversationSummary.MAX_CHARS)
        context.close()
    }
}
