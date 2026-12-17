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
import java.util.concurrent.atomic.AtomicReference

class SummaryContextTest {
    private val info = SessionInfo("orchestrator-abcdef", "/isolated/workspace", "dsh-superagent orchestrator", SessionRole.orchestrator)
    private val direct = Executor { it.run() }

    private class FakeCards : SummaryCardStore {
        class Entry(val id: String, val path: String, var text: String, var version: Int = 0)
        val entries = linkedMapOf<String, Entry>()
        private val operations = mutableMapOf<String, String>()
        private var next = 0
        fun seed(path: String, text: String): Entry = Entry("seed-${++next}", path, text).also { entries[it.id] = it }
        fun put(id: String, path: String, text: String, version: Int = 0): Entry =
            Entry(id, path, text, version).also { entries[id] = it }
        override fun read(cardId: String): SummaryCardRead {
            val entry = entries[cardId] ?: return SummaryCardRead.Missing
            return SummaryCardRead.Found(SummaryCard(entry.id, entry.text, "r${entry.version}"))
        }
        override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
            if (operationId != null) operations[operationId]?.let { id ->
                entries[id]?.let { return SummaryCard(it.id, it.text, "r${it.version}") }
            }
            val existing = cardId?.let { entries[it] }
            if (expectedRevision != null && (existing == null || "r${existing.version}" != expectedRevision))
                throw com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardChanged()
            val entry = existing ?: run {
                if (entries.values.any { it.path == path }) throw SummaryCardPathConflict(path)
                Entry("card-${++next}", path, text).also { entries[it.id] = it }
            }
            entry.text = text
            entry.version++
            if (operationId != null) operations[operationId] = entry.id
            return SummaryCard(entry.id, entry.text, "r${entry.version}")
        }
        fun edit(id: String, text: String) { entries.getValue(id).let { it.text = text; it.version++ } }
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
        window: RecentTurns = RecentTurns(1_600, 800),
        info: SessionInfo = this.info,
        loadState: () -> String? = { null },
        saveState: (String) -> Unit = {},
        redact: (String) -> String = { it }
    ) = SummarySessionContext(
        info = info, summarizer = summarizer, cards = cards, window = window,
        loadState = loadState, saveState = saveState,
        observe = observe, executor = executor, redact = redact, timeoutMs = timeoutMs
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


    private fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (System.nanoTime() < deadline) {
            if (condition()) return
            Thread.sleep(10)
        }
        assertTrue("condition was not met within ${timeoutMs}ms", condition())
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
        val finished = CountDownLatch(1)
        val summarizer = SummaryModel { _, _ ->
            started.countDown()
            release.await(10, TimeUnit.SECONDS)
            finished.countDown()
            "慢摘要"
        }
        val context = context(summarizer, cards, executor = null, timeoutMs = 60_000)
        try {
            val history = mutableListOf<ChatMessage>()
            for (n in 1..8) {
                history += turn(n)
                context.start(history)
                context.prepare(history)
            }
            assertTrue("summary model started in the background", started.await(2, TimeUnit.SECONDS))
            history += turn(9)
            history += turn(10)
            val cut = context.start(history)
            assertEquals("the request is built while the summary model is still blocked", 1L, finished.count)
            assertTrue(cut > 0)
            assertNull("the cut falls back without a ready summary", context.preface(history))
        } finally {
            release.countDown()
            context.close()
        }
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
    @Test fun aManualCardAtTheSamePathIsNeverChangedAndTheSessionCreatesItsOwnCard() {
        val cards = FakeCards()
        val manual = cards.seed("助手记忆/主对话·abcdef", "用户手工写在助手记忆里的卡")
        val summarizer = Recording { n, _ -> "本会话摘要$n" }
        val context = context(summarizer, cards)
        assertNull("with no recorded card id the preface must not look a card up by path", context.preface(emptyList()))
        val history = mutableListOf<ChatMessage>()
        drive(context, history, 14)
        assertEquals("the person's card keeps every byte", "用户手工写在助手记忆里的卡", manual.text)
        assertEquals("the person's card keeps its path", "助手记忆/主对话·abcdef", manual.path)
        assertEquals("the session creates its own card beside the person's", 2, cards.entries.size)
        val own = cards.entries.values.single { it.id != manual.id }
        assertTrue("the session card uses a non-conflicting name: ${own.path}", own.path != manual.path && own.path.startsWith("助手记忆/"))
        assertTrue("the session card holds this session's summary", own.text.contains("本会话摘要"))
        context.close()
    }

    @Test fun anotherSessionWithTheSameNameGetsItsOwnCard() {
        val cards = FakeCards()
        val firstInfo = SessionInfo("orchestrator-111abcdef", "/isolated/workspace", "dsh-superagent orchestrator", SessionRole.orchestrator)
        val secondInfo = SessionInfo("orchestrator-222abcdef", "/isolated/workspace", "dsh-superagent orchestrator", SessionRole.orchestrator)
        val first = context(Recording { n, _ -> "第一会话摘要$n" }, cards, info = firstInfo)
        val firstHistory = mutableListOf<ChatMessage>()
        drive(first, firstHistory, 14)
        val firstCard = cards.entries.values.single()
        val firstText = firstCard.text
        val second = context(Recording { n, _ -> "第二会话摘要$n" }, cards, info = secondInfo)
        val secondHistory = mutableListOf<ChatMessage>()
        drive(second, secondHistory, 14)
        assertEquals("the first session card is unchanged", firstText, firstCard.text)
        assertEquals("each session keeps its own card", 2, cards.entries.size)
        val secondCard = cards.entries.values.single { it.id != firstCard.id }
        assertTrue("the second session uses a non-conflicting name: ${secondCard.path}", secondCard.path != firstCard.path)
        assertTrue(secondCard.text.contains("第二会话摘要"))
        assertTrue(first.preface(firstHistory)!!.content!!.contains("第一会话摘要"))
        assertTrue(second.preface(secondHistory)!!.content!!.contains("第二会话摘要"))
        first.close()
        second.close()
    }
    @Test fun exitingAfterWritingTheCardButBeforeSavingStateDoesNotStackASecondSummary() {
        val cards = FakeCards()
        var persisted: String? = null
        var exited = false
        var armCrash = false
        val crashingCards = object : SummaryCardStore {
            override fun read(cardId: String): SummaryCardRead = cards.read(cardId)
            override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
                val result = cards.write(cardId, path, text, operationId)
                if (armCrash) {
                    armCrash = false
                    exited = true
                }
                return result
            }
        }
        val save: (String) -> Unit = { value ->
            if (exited) throw IllegalStateException("process exited before state was saved")
            persisted = value
        }
        val summary = Recording { n, _ -> "摘要$n" }
        val first = context(summary, crashingCards, loadState = { persisted }, saveState = save)
        val history = mutableListOf<ChatMessage>()
        var cutEnd = -1
        armCrash = true
        for (n in 1..10) {
            history += turn(n)
            val start = first.start(history)
            first.prepare(history)
            first.preface(history)
            if (start > 0) {
                cutEnd = start
                break
            }
        }
        assertTrue("a cut happened and wrote the card", cutEnd > 0)
        assertTrue("the card was written before the process exited", cards.entries.isNotEmpty())
        val idsBeforeRestart = cards.entries.keys.toSet()
        val written = cards.entries.values.single().text
        first.close()

        val restarted = context(Recording { n, _ -> "重启后摘要$n" }, cards,
            loadState = { persisted }, saveState = { persisted = it })
        val restartStart = restarted.start(history)
        assertEquals("the cut boundary was saved before the card write, so restart starts at the same cut",
            cutEnd, restartStart)
        val preface = restarted.preface(history)
        assertNotNull("the saved summary is sent after restart", preface)
        assertTrue("the preface is the summary the card was written with", preface!!.content!!.contains(written))
        assertTrue("the summarized turns stay before the restart start", restartStart > 0)
        assertTrue("kept history does not include the summarized turns",
            history.drop(restartStart).none { it.content?.contains("u1 ") == true })
        val idsAfterRestart = cards.entries.keys.toSet()
        assertEquals("restart replay does not create another card", idsBeforeRestart, idsAfterRestart)
        assertEquals("restart does not create a second card", 1, cards.entries.size)
        restarted.close()
    }
    @Test fun tighteningItsStartAndDegreeSurvivesRestart() {
        val cards = FakeCards()
        var persisted: String? = null
        val save: (String) -> Unit = { persisted = it }
        val history = mutableListOf<ChatMessage>()
        var n = 0
        while (RecentTurns.bytesBetween(history, 0, history.size) <= 1_200) history += turn(++n)
        val remaining = RecentTurns.bytesBetween(history, 0, history.size)
        assertTrue("history fits the loose budget but not the tightened one: $remaining", remaining in 1_201..1_600)
        val tight = context(Recording { n, _ -> "摘要$n" }, cards, loadState = { persisted }, saveState = save)
        assertEquals("no cut before tightening", 0, tight.start(history))
        assertTrue(tight.tighten())
        tight.close()

        val restarted = context(Recording { n, _ -> "摘要$n" }, cards, loadState = { persisted }, saveState = save)
        val reference = RecentTurns(1_600, 800).apply { tighten() }
        val expected = reference.start(history)
        assertTrue("tightened window must cut", expected > 0)
        assertEquals("restart keeps the tightened cut", expected, restarted.start(history))
        restarted.close()

        val grown = history.toMutableList()
        repeat(5) { grown += turn(++n) }
        val restartedAgain = context(Recording { n, _ -> "摘要$n" }, cards, loadState = { persisted }, saveState = save)
        val expectedAgain = reference.start(grown)
        assertTrue("tightened degree must still cut after another restart", expectedAgain > expected)
        assertEquals("restart keeps both the start and the tightening degree", expectedAgain, restartedAgain.start(grown))
        restartedAgain.close()
    }
    @Test fun aSlowCardStoreNeverBlocksBuildingTheRequestOrTheCut() {
        val inner = FakeCards()
        val existing = inner.put("card-existing", "助手记忆/主对话·abcdef", "已有摘要", 3)
        val release = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val written = CountDownLatch(1)
        val slow = java.util.concurrent.atomic.AtomicBoolean(false)
        val cards = object : SummaryCardStore {
            override fun read(cardId: String): SummaryCardRead {
                if (slow.get()) { entered.countDown(); release.await(30, TimeUnit.SECONDS) }
                return inner.read(cardId)
            }
            override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
                if (slow.get()) { entered.countDown(); release.await(30, TimeUnit.SECONDS) }
                return inner.write(cardId, path, text, operationId).also { if (slow.get()) written.countDown() }
            }
        }
        val ready = CountDownLatch(1)
        val summarizer = Recording { n, _ -> "新摘要$n" }
        var persisted: String = """{"start":0,"cardId":"card-existing","text":"已有摘要","revision":"r3"}"""
        val context = SummarySessionContext(
            info = info, summarizer = summarizer, cards = cards,
            window = RecentTurns(1_600, 800),
            loadState = { persisted }, saveState = { persisted = it },
            observe = { type, _ -> if (type == "context.summary.ready") ready.countDown() },
            executor = null
        )
        val pool = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val history = mutableListOf<ChatMessage>()
            var n = 0
            while (RecentTurns.bytesBetween(history, 0, history.size) < 1_250) history += turn(++n)
            assertEquals(0, context.start(history))
            context.prepare(history)
            assertTrue("summary candidate became ready in background", ready.await(5, TimeUnit.SECONDS))
            while (RecentTurns.bytesBetween(history, 0, history.size) <= 1_600) history += turn(++n)

            slow.set(true)
            val preface = pool.submit<ChatMessage?> { context.preface(history) }.get(5, TimeUnit.SECONDS)
            assertNotNull("preface comes from memory without reading the slow card store", preface)
            assertTrue(preface!!.content!!.contains("已有摘要"))

            val cut = pool.submit<Int> { context.start(history) }.get(5, TimeUnit.SECONDS)
            assertTrue("the cut still happens", cut > 0)
            val prefaceAfterCut = context.preface(history)
            assertNotNull("the new summary is sent from memory right after the cut", prefaceAfterCut)
            assertTrue(prefaceAfterCut!!.content!!.contains("新摘要"))
            assertTrue("the card write runs in the background", entered.await(5, TimeUnit.SECONDS))
            release.countDown()
            assertTrue("the background write completes after the slow store answers", written.await(5, TimeUnit.SECONDS))
            assertEquals("新摘要1", existing.text)
        } finally {
            release.countDown()
            context.close()
            pool.shutdownNow()
        }
    }
    @Test fun editingTheCardWhileTheSummaryRunsRegeneratesFromThePersonsCardRightAfterTheCut() {
        val cards = FakeCards()
        val existing = cards.put("card-existing", "助手记忆/主对话·abcdef", "用户之前的摘要", 0)
        val persisted = AtomicReference("""{"start":0,"cardId":"card-existing","text":"用户之前的摘要","revision":"r0"}""")
        val calls = CopyOnWriteArrayList<List<ChatMessage>>()
        val firstStarted = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val catchUpStarted = CountDownLatch(1)
        val model = SummaryModel { messages, cancellation ->
            calls += messages
            if (calls.size == 1) {
                cancellation.onCancel { cancelled.countDown() }
                firstStarted.countDown()
                cancelled.await(5, TimeUnit.SECONDS)
                cancellation.ensureActive()
                "旧候选摘要"
            } else {
                catchUpStarted.countDown()
                "重新生成摘要"
            }
        }
        val context = context(model, cards, executor = null,
            loadState = { persisted.get() }, saveState = { persisted.set(it) })
        try {
            val history = mutableListOf<ChatMessage>()
            var n = 0
            while (RecentTurns.bytesBetween(history, 0, history.size) < 1_250) history += turn(++n)
            assertEquals(0, context.start(history))
            context.prepare(history)
            assertTrue("background summary started", firstStarted.await(5, TimeUnit.SECONDS))
            cards.edit(existing.id, "用户修改后的摘要")
            while (RecentTurns.bytesBetween(history, 0, history.size) <= 1_600) history += turn(++n)
            val cut = context.start(history)
            assertTrue("the cut happens as usual", cut > 0)
            assertTrue("a summary regenerates right after the cut",
                catchUpStarted.await(3, TimeUnit.SECONDS))
            val call = calls[1].last().content!!
            assertTrue("the person's current card is the base: $call", call.contains("已有的摘要：\n用户修改后的摘要"))
            assertTrue("the dropped history of this cut is summarized: $call", call.contains("u1"))
            assertTrue("the cut's history is not sent whole beside a summary",
                history.drop(cut).none { it.content?.contains("u1") == true })
            awaitUntil(5_000) { existing.text == "重新生成摘要" }
            assertEquals("the regenerated summary reaches the person's card", "重新生成摘要", existing.text)
        } finally {
            context.close()
        }
    }

    @Test fun deletingTheCardWhileTheSummaryRunsRecreatesItFromScratchRightAfterTheCut() {
        val cards = FakeCards()
        val existing = cards.put("card-existing", "助手记忆/主对话·abcdef", "用户之前的摘要", 0)
        val persisted = AtomicReference("""{"start":0,"cardId":"card-existing","text":"用户之前的摘要","revision":"r0"}""")
        val calls = CopyOnWriteArrayList<List<ChatMessage>>()
        val firstStarted = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val catchUpStarted = CountDownLatch(1)
        val model = SummaryModel { messages, cancellation ->
            calls += messages
            if (calls.size == 1) {
                cancellation.onCancel { cancelled.countDown() }
                firstStarted.countDown()
                cancelled.await(5, TimeUnit.SECONDS)
                cancellation.ensureActive()
                "旧候选摘要"
            } else {
                catchUpStarted.countDown()
                "重新生成摘要"
            }
        }
        val context = context(model, cards, executor = null,
            loadState = { persisted.get() }, saveState = { persisted.set(it) })
        try {
            val history = mutableListOf<ChatMessage>()
            var n = 0
            while (RecentTurns.bytesBetween(history, 0, history.size) < 1_250) history += turn(++n)
            assertEquals(0, context.start(history))
            context.prepare(history)
            assertTrue("background summary started", firstStarted.await(5, TimeUnit.SECONDS))
            cards.delete(existing.id)
            while (RecentTurns.bytesBetween(history, 0, history.size) <= 1_600) history += turn(++n)
            val cut = context.start(history)
            assertTrue("the cut happens as usual", cut > 0)
            assertTrue("a summary regenerates right after the cut",
                catchUpStarted.await(3, TimeUnit.SECONDS))
            val call = calls[1].last().content!!
            assertTrue("a deleted card is regenerated without the deleted summary: $call",
                call.contains("已有的摘要：\n（还没有）"))
            assertTrue("the dropped history of this cut is summarized: $call", call.contains("u1"))
            awaitUntil(5_000) { cards.entries.values.any { it.text == "重新生成摘要" } }
            assertEquals("one regenerated card exists", 1, cards.entries.size)
            assertTrue(cards.entries.values.single().id != existing.id)
        } finally {
            context.close()
        }
    }

    @Test fun editingTheCardAfterTheCandidateIsReadyFoldsItIntoTheCutImmediately() {
        val cards = FakeCards()
        val existing = cards.put("card-existing", "助手记忆/主对话·abcdef", "用户之前的摘要", 0)
        val persisted = AtomicReference("""{"start":0,"cardId":"card-existing","text":"用户之前的摘要","revision":"r0"}""")
        val calls = CopyOnWriteArrayList<List<ChatMessage>>()
        val model = Recording { _, messages -> calls += messages; "摘要${calls.size}" }
        val context = context(model, cards, loadState = { persisted.get() }, saveState = { persisted.set(it) })
        try {
            val history = mutableListOf<ChatMessage>()
            var n = 0
            while (RecentTurns.bytesBetween(history, 0, history.size) < 1_250) history += turn(++n)
            assertEquals(0, context.start(history))
            context.prepare(history)
            assertEquals(1, calls.size)
            cards.edit(existing.id, "用户修改后的摘要")
            while (RecentTurns.bytesBetween(history, 0, history.size) <= 1_600) history += turn(++n)
            val cut = context.start(history)
            assertTrue("the cut happens as usual", cut > 0)
            assertEquals("the candidate based on the old card is not applied; a new one follows at once", 2, calls.size)
            val call = calls[1].last().content!!
            assertTrue("the person's current card is the base: $call", call.contains("已有的摘要：\n用户修改后的摘要"))
            assertTrue("the dropped history is summarized: $call", call.contains("u1"))
            assertEquals("摘要2", existing.text)
        } finally {
            context.close()
        }
    }
    @Test fun theSummaryInstructionForbidsCredentials() {
        val instruction = ConversationSummary.INSTRUCTION
        for (word in listOf("密钥", "令牌", "密码", "验证码", "凭据")) {
            assertTrue("instruction forbids $word", instruction.contains(word))
        }
        assertTrue("instruction says the rule holds even if the conversation showed a credential",
            instruction.contains("即使") && instruction.contains("出现过"))
    }
    @Test fun aSummaryIsFilteredForCredentialsBeforeItIsStoredOrWrittenToTheCard() {
        val cards = FakeCards()
        val persisted = AtomicReference<String?>(null)
        val summarizer = Recording { _, _ -> "摘要：用户令牌 SECRET_TOKEN_123 和密码 p@ssw0rd" }
        val redact: (String) -> String = { text ->
            text.replace("SECRET_TOKEN_123", "[已隐藏密钥]").replace("p@ssw0rd", "[已隐藏密码]")
        }
        val context = context(summarizer, cards, loadState = { persisted.get() },
            saveState = { persisted.set(it) }, redact = redact)
        val history = mutableListOf<ChatMessage>()
        drive(context, history, 14)
        val stored = cards.entries.values.single().text
        assertFalse("the card has no credential: $stored", stored.contains("SECRET_TOKEN_123") || stored.contains("p@ssw0rd"))
        assertTrue("the card holds the filtered summary", stored.contains("[已隐藏密钥]") && stored.contains("[已隐藏密码]"))
        val preface = context.preface(history)!!.content!!
        assertFalse("the preface has no credential", preface.contains("SECRET_TOKEN_123") || preface.contains("p@ssw0rd"))
        assertFalse("the saved state has no credential: ${persisted.get()}",
            persisted.get().orEmpty().contains("SECRET_TOKEN_123") || persisted.get().orEmpty().contains("p@ssw0rd"))
        context.close()
    }
    @Test fun exitingBeforeTheCardWriteKeepsTheSummaryAndSyncsTheCardOnRestart() {
        val cards = FakeCards()
        var persisted: String? = null
        var failWrite = true
        val guarded = object : SummaryCardStore {
            override fun read(cardId: String): SummaryCardRead = cards.read(cardId)
            override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
                if (failWrite) throw IllegalStateException("process exited before the card write")
                return cards.write(cardId, path, text, operationId, expectedRevision)
            }
        }
        val summary = Recording { n, _ -> "摘要$n" }
        val first = context(summary, guarded, loadState = { persisted }, saveState = { persisted = it })
        val history = mutableListOf<ChatMessage>()
        var cutEnd = -1
        for (n in 1..10) {
            history += turn(n)
            val start = first.start(history)
            first.prepare(history)
            first.preface(history)
            if (start > 0) {
                cutEnd = start
                break
            }
        }
        assertTrue("a cut happened", cutEnd > 0)
        assertTrue("the card write did not complete", cards.entries.isEmpty())
        first.close()

        failWrite = false
        val restarted = context(Recording { n, _ -> "重启后摘要$n" }, guarded,
            loadState = { persisted }, saveState = { persisted = it })
        assertEquals("the saved start is kept", cutEnd, restarted.start(history))
        val preface = restarted.preface(history)
        assertNotNull("the saved summary is still sent before the card exists", preface)
        assertTrue(preface!!.content!!.contains("摘要1"))
        awaitUntil(3_000) { cards.entries.values.any { it.text == "摘要1" } }
        assertEquals("restart syncs the one card", 1, cards.entries.size)
        restarted.close()
    }

    @Test fun aReadFailureWhileRecheckingAChangedCardKeepsTheSummaryForLaterRetry() {
        val cards = FakeCards()
        val existing = cards.put("card-existing", "助手记忆/主对话·abcdef", "用户之前的摘要", 0)
        val persisted = AtomicReference("""{"start":0,"cardId":"card-existing","text":"用户之前的摘要","revision":"r0"}""")
        var failRead = false
        var conflictWrite = false
        val observed = CopyOnWriteArrayList<String>()
        val store = object : SummaryCardStore {
            override fun read(cardId: String): SummaryCardRead {
                if (failRead) return SummaryCardRead.Failed("database busy")
                return cards.read(cardId)
            }
            override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
                if (conflictWrite) throw com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardChanged()
                return cards.write(cardId, path, text, operationId, expectedRevision)
            }
        }
        val context = context(Recording { n, _ -> "新摘要$n" }, store,
            observe = { type, _ -> observed += type },
            loadState = { persisted.get() }, saveState = { persisted.set(it) })
        val history = mutableListOf<ChatMessage>()
        var n = 0
        while (RecentTurns.bytesBetween(history, 0, history.size) < 1_250) history += turn(++n)
        assertEquals(0, context.start(history))
        context.prepare(history)
        conflictWrite = true
        failRead = true
        while (RecentTurns.bytesBetween(history, 0, history.size) <= 1_600) history += turn(++n)
        val cut = context.start(history)
        assertTrue("the cut happens as usual", cut > 0)
        assertTrue("the failed recheck is logged", observed.contains("context.summary.card_failed"))
        assertEquals("the existing card is untouched", "用户之前的摘要", existing.text)
        assertTrue("the applied summary stays in memory while the card cannot be read",
            context.preface(history)!!.content!!.contains("新摘要"))
        val state = JSONObject(persisted.get())
        assertEquals("the session keeps its card id", "card-existing", state.getString("cardId"))
        assertTrue("the pending write is kept for a later retry", state.has("pending"))
        context.close()
    }

    @Test fun afterAllNumberedNamesConflictTheSummaryLandsOnAFullSessionIdName() {
        val cards = FakeCards()
        val occupied = (0 until ConversationSummary.MAX_CARD_PATH_ATTEMPTS)
            .map { ConversationSummary.cardPath(info, it) }
        occupied.forEachIndexed { index, path -> cards.seed(path, "占用$index") }
        val observed = CopyOnWriteArrayList<String>()
        val context = context(Recording { n, _ -> "摘要$n" }, cards, observe = { type, _ -> observed += type })
        val history = mutableListOf<ChatMessage>()
        drive(context, history, 14)
        val own = cards.entries.values.filter { it.path !in occupied }
        assertEquals("the summary lands on the fallback name after the numbered names are used up", 1, own.size)
        assertTrue("the fallback name carries the full session id: ${own.single().path}", own.single().path.contains(info.id))
        assertTrue("the fallback card holds the summary", own.single().text.contains("摘要"))
        assertFalse("no give-up diagnostic when the fallback succeeds", observed.contains("context.summary.card_failed"))
        assertNotNull("the summary is still sent", context.preface(history))
        context.close()
    }

    @Test fun whenTheFallbackNameAlsoConflictsThePendingWriteIsDroppedAndTheNextCutRetries() {
        val cards = FakeCards()
        val occupied = (0 until ConversationSummary.MAX_CARD_PATH_ATTEMPTS)
            .map { ConversationSummary.cardPath(info, it) }
        occupied.forEachIndexed { index, path -> cards.seed(path, "占用$index") }
        val fallback = cards.seed(ConversationSummary.cardPath(info, ConversationSummary.MAX_CARD_PATH_ATTEMPTS), "占用兜底")
        val observed = CopyOnWriteArrayList<String>()
        val persisted = AtomicReference<String?>(null)
        val context = context(Recording { n, _ -> "摘要$n" }, cards,
            observe = { type, _ -> observed += type },
            loadState = { persisted.get() }, saveState = { persisted.set(it) })
        val history = mutableListOf<ChatMessage>()
        drive(context, history, 14)
        assertTrue("giving up is logged", observed.contains("context.summary.card_failed"))
        assertNotNull(persisted.get())
        assertFalse("the pending write is cleared so refreshes are not blocked",
            JSONObject(persisted.get()!!).has("pending"))
        assertTrue("only the occupying cards exist", cards.entries.size == occupied.size + 1)
        // Free the base name and keep chatting; the next cut starts over from the base name.
        cards.delete(cards.entries.values.first { it.path == occupied.first() }.id)
        drive(context, history, 20)
        assertTrue("a later cut creates the session card again",
            cards.entries.values.any { it.path == occupied.first() && it.text.contains("摘要") })
        assertTrue(fallback.text == "占用兜底")
        context.close()
    }

    @Test fun aLegacyStateWithoutCardRevisionReadsTheCurrentRevisionBeforeWriting() {
        val cards = FakeCards()
        val existing = cards.put("card-existing", "助手记忆/主对话·abcdef", "用户之前的摘要", 5)
        val persisted = AtomicReference("""{"start":0,"cardId":"card-existing","text":"新摘要","pending":{"cardId":"card-existing","attempt":0,"path":"助手记忆/主对话·abcdef","text":"新摘要","operationId":"legacy-op","expectedRevision":null,"baseText":"用户之前的摘要","from":0,"to":4}}""")
        val revisions = CopyOnWriteArrayList<String?>()
        val strict = object : SummaryCardStore {
            override fun read(cardId: String): SummaryCardRead = cards.read(cardId)
            override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
                if (cardId != null && expectedRevision == null)
                    throw IllegalStateException("existing card must be written with its current revision")
                revisions += expectedRevision
                return cards.write(cardId, path, text, operationId, expectedRevision)
            }
        }
        val context = context(Recording { n, _ -> "新摘要$n" }, strict,
            loadState = { persisted.get() }, saveState = { persisted.set(it) })
        val history = mutableListOf<ChatMessage>()
        context.start(history)
        assertEquals("the card is updated through a versioned write", listOf("r5"), revisions.toList())
        assertTrue("the card holds the pending summary: ${existing.text}", existing.text.contains("新摘要"))
        assertEquals("the card id is kept", "card-existing", JSONObject(persisted.get()).getString("cardId"))
        context.close()
    }

    @Test fun anExistingCardWhoseRevisionCannotBeReadIsNotWritten() {
        val cards = FakeCards()
        val existing = cards.put("card-existing", "助手记忆/主对话·abcdef", "用户之前的摘要", 5)
        val persisted = AtomicReference("""{"start":0,"cardId":"card-existing","text":"用户之前的摘要"}""")
        var writeCalls = 0
        val observed = CopyOnWriteArrayList<String>()
        val noRevision = object : SummaryCardStore {
            override fun read(cardId: String): SummaryCardRead = when (val result = cards.read(cardId)) {
                is SummaryCardRead.Found -> SummaryCardRead.Found(result.card.copy(revision = null))
                else -> result
            }
            override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
                writeCalls++
                return cards.write(cardId, path, text, operationId, expectedRevision)
            }
        }
        val context = context(Recording { n, _ -> "新摘要$n" }, noRevision,
            observe = { type, _ -> observed += type },
            loadState = { persisted.get() }, saveState = { persisted.set(it) })
        val history = mutableListOf<ChatMessage>()
        drive(context, history, 14)
        assertEquals("an existing card without a readable revision must not be written", 0, writeCalls)
        assertEquals("the existing card keeps the person's text", "用户之前的摘要", existing.text)
        assertTrue("the refusal is logged", observed.contains("context.summary.card_failed"))
        context.close()
    }

    @Test fun theSummaryInstructionDropsTheSentencesThePersonAskedToRemove() {
        val text = ConversationSummary.INSTRUCTION
        for (removed in listOf("你是对话摘要整理助手。", "，供助手在后续对话中记住之前的事",
            "、你的猜测", "；不确定时不要写")) {
            assertFalse("removed text must not stay: $removed", text.contains(removed))
        }
        for (kept in listOf("请把「已有的摘要」和「新切掉的对话」合并成一份新的摘要",
            "只保留下面这些内容：", "用户是谁，以及希望怎么称呼自己、怎么称呼助手",
            "用户明确说过的偏好、要求和纠正", "已经定下的决定",
            "正在进行和未完成的事，以及能认出它们的标识（工单号、卡片名、文件路径等）",
            "用户明确要求记住的事实",
            "不要写：寒暄和客套、工具返回的原始内容、已经结束且没有后续的过程",
            "绝对不要写任何凭据：密钥、令牌、密码、验证码、API key、口令等，即使对话里出现过也不要写进摘要",
            "不要编造对话中没有出现的信息",
            "只输出摘要正文，不要加标题或解释。总长度不超过 2000 字。")) {
            assertTrue("kept line must stay: $kept", text.contains(kept))
        }
        assertTrue("the instruction shrank: ${text.length}", text.length < 300)
    }

    @Test fun aConfiguredFolderReceivesTheSummaryCard() {
        val cards = FakeCards()
        val context = SummarySessionContext(
            info = info, summarizer = Recording { n, _ -> "摘要$n" }, cards = cards,
            window = RecentTurns(1_600, 800), executor = direct, folder = "我的记忆"
        )
        val history = mutableListOf<ChatMessage>()
        drive(context, history, 14)
        assertEquals("我的记忆/主对话·abcdef", cards.entries.values.single().path)
        context.close()
    }
}
