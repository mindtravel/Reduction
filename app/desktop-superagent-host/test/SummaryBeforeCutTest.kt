package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.ConversationSummary
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessions
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.RecentTurns
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardRead
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPlan
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolEnforcement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class SummaryBeforeCutTest {
    @get:Rule val folder = TemporaryFolder()

    private class FakeCards : SummaryCardStore {
        private class Entry(val id: String, val path: String, var text: String, var version: Int = 0)
        private val entries = linkedMapOf<String, Entry>()
        private val operations = mutableMapOf<String, String>()
        private var next = 0
        @Synchronized override fun read(cardId: String): SummaryCardRead {
            val entry = entries[cardId] ?: return SummaryCardRead.Missing
            return SummaryCardRead.Found(SummaryCard(entry.id, entry.text, "r${entry.version}"))
        }
        @Synchronized override fun write(cardId: String?, path: String, text: String, operationId: String?, expectedRevision: String?): SummaryCard {
            if (operationId != null) operations[operationId]?.let { id ->
                entries[id]?.let { return SummaryCard(it.id, it.text, "r${it.version}") }
            }
            val existing = cardId?.let { entries[it] }
            if (expectedRevision != null && (existing == null || "r${existing.version}" != expectedRevision))
                throw com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardChanged()
            val entry = existing ?: run {
                if (entries.values.any { it.path == path })
                    throw com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SummaryCardPathConflict(path)
                Entry("card-${++next}", path, text).also { entries[it.id] = it }
            }
            entry.text = text
            entry.version++
            if (operationId != null) operations[operationId] = entry.id
            return SummaryCard(entry.id, entry.text, "r${entry.version}")
        }
        @Synchronized fun snapshot(): List<Triple<String, String, String>> = entries.values.map { Triple(it.id, it.path, it.text) }
    }

    private inner class Fixture(
        val summarizer: SummaryModel,
        val cards: FakeCards = FakeCards(),
        val window: () -> RecentTurns = { RecentTurns(2_000, 1_000) },
        val summaryExecutor: java.util.concurrent.Executor? = java.util.concurrent.Executor { it.run() },
        val desktopSettings: (() -> AppSettings)? = null
    ) : AutoCloseable {
        val summaryRequests = CopyOnWriteArrayList<List<ChatMessage>>()
        private val desktopSummary = desktopSettings?.let { DesktopSummarySettings(it, cards) }
        private val desktopSummarySession = object : ModelSession {
            override val binding = ModelBinding("fixture", "fixture", "fixture")
            override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.NONE)
            override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                summaryRequests += input.messages
                emit(ChatStreamEvent.Content("桌面摘要"))
                emit(ChatStreamEvent.Finished("stop"))
                emit(ChatStreamEvent.Done)
            }
            override fun importContinuation(value: ModelContinuation) {}
            override fun exportContinuation(): ModelContinuation? = null
            override fun close() {}
        }
        val inbox = SessionInbox(JdbcSqliteDatabase(File(folder.root, "inbox-${java.util.UUID.randomUUID()}.sqlite")))
        val control = Executors.newSingleThreadExecutor()
        val requests = CopyOnWriteArrayList<List<String>>()
        val outputs = CopyOnWriteArrayList<String>()
        val errors = CopyOnWriteArrayList<Throwable>()
        val observed = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        val info = SessionInfo("orchestrator-abcdef", "/isolated/workspace", "dsh-superagent orchestrator", SessionRole.orchestrator)
        lateinit var sessions: NativeSessions

        private val host = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession = object : ModelSession {
                override val binding = ModelBinding("fixture", "fixture", "fixture")
                override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.NONE)
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    requests += input.messages.map { it.toJson().toString() }
                    emit(ChatStreamEvent.Content("ok"))
                    emit(ChatStreamEvent.Finished("stop"))
                    emit(ChatStreamEvent.Done)
                }
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() {}
            }
            override fun tools(info: SessionInfo, cancellation: CancelSignal): HarnessTools = object : HarnessTools {
                override fun declarations(): List<ToolSpec> = emptyList()
                override fun execute(call: ToolCall, executionId: String, requestId: String) = HarnessToolResult("unused", false)
            }
            override fun systemPrompt(info: SessionInfo) = "SYSTEM"
            override fun checkActive(info: SessionInfo) {}
            override fun recoverToolResult(info: SessionInfo, intent: SessionToolIntent): HarnessToolResult? = null
            override fun observe(info: SessionInfo, type: String, data: JSONObject) { observed += type to JSONObject(data.toString()) }
            override fun summaryModel(info: SessionInfo): SummaryModel? =
                if (desktopSummary != null) desktopSummary.model { desktopSummarySession } else summarizer
            override fun summaryCards(info: SessionInfo): SummaryCardStore? =
                if (desktopSummary != null) desktopSummary.cards() else cards
            override fun summaryFolder(info: SessionInfo): String =
                desktopSummary?.folder() ?: ConversationSummary.FOLDER
        }

        init {
            sessions = NativeSessions(inbox, host, control, summaryWindow = { window() },
                summaryExecutor = { summaryExecutor })
            sessions.subscribe(object : NativeSessionListener {
                override fun output(sessionId: String, text: String) { outputs += text }
                override fun error(sessionId: String, failure: Throwable) { errors += failure }
            })
        }

        fun prompt(n: Int) {
            sessions.prompt(info.id, "request-$n", "用户消息 $n：请记住卡片名 计划卡$n 路径 /work/$n", DeliveryMode.Queue)
                .get(5, TimeUnit.SECONDS)
            sessions.whenIdle(info.id).get(5, TimeUnit.SECONDS)
            assertTrue("unexpected session error: ${errors.firstOrNull()}", errors.isEmpty())
        }

        override fun close() {
            sessions.close()
            control.shutdownNow()
            control.awaitTermination(5, TimeUnit.SECONDS)
            inbox.close()
        }
    }

    private fun prefaced(request: List<String>) =
        request.size >= 2 && request[1].contains(ConversationSummary.PREFACE)

    private fun requests() = CopyOnWriteArrayList<List<String>>()

    private fun extends(previous: List<String>, next: List<String>) =
        next.size >= previous.size && next.subList(0, previous.size) == previous

    @Test(timeout = 60_000)
    fun summaryIsPrependedBeforeTheKeptHistoryAndThePrefixStaysByteStableBetweenCuts() {
        val summarizer = SummaryModel { messages, _ -> "摘要${messages.last().content!!.length}" }
        val cards = FakeCards()
        Fixture(summarizer, cards).use { f ->
            f.sessions.ensure(f.info).get(5, TimeUnit.SECONDS)
            for (n in 1..40) f.prompt(n)
            val requests = f.requests
            assertTrue("model requests were recorded", requests.size == 40)
            val withSummary = requests.filter { prefaced(it) }
            assertTrue("a summary message is sent after a cut", withSummary.isNotEmpty())
            // System prompt stays first; the summary comes before kept history.
            assertTrue(requests.all { it.first().contains("SYSTEM") })
            val stored = f.inbox.messages(f.info.id, SessionBox.history)
            assertEquals("stored history is never rewritten by cuts", 80, stored.size)
            assertTrue("the oldest stored message stays in the library", stored.first().message().getString("content").contains("用户消息 1"))
            assertFalse("dropped history is no longer sent", withSummary.any { it.any { row -> row.contains("用户消息 1：") } })
            var stablePairs = 0
            var cuts = 0
            for (i in 1 until requests.size) {
                val prev = requests[i - 1]
                val next = requests[i]
                if (extends(prev, next)) {
                    if (prefaced(prev)) {
                        stablePairs++
                        assertEquals("the preface is byte-identical between cuts", prev[1], next[1])
                    }
                } else {
                    cuts++
                }
            }
            assertTrue("requests between two cuts share their exact prefix", stablePairs >= 2)
            assertTrue("at least one cut changed the request beginning", cuts >= 1)
            val card = cards.snapshot().single()
            assertTrue(card.second.startsWith("${ConversationSummary.FOLDER}/"))
            assertTrue(card.third.isNotBlank())
        }
    }

    @Test(timeout = 60_000)
    fun summarySurvivesRestartAndASessionWithoutStateStillWorks() {
        val summarizer = SummaryModel { messages, _ -> "摘要${messages.last().content!!.length}" }
        val cards = FakeCards()
        val file = folder.newFile("restart.sqlite")
        val control = Executors.newSingleThreadExecutor()
        val firstRequests = CopyOnWriteArrayList<List<String>>()
        val info = SessionInfo("orchestrator-abcdef", "/isolated/workspace", "dsh-superagent orchestrator", SessionRole.orchestrator)
        val inbox = SessionInbox(JdbcSqliteDatabase(file))
        fun host(requests: CopyOnWriteArrayList<List<String>>) = object : NativeSessionsHost {
            override fun openModel(info: SessionInfo): ModelSession = object : ModelSession {
                override val binding = ModelBinding("fixture", "fixture", "fixture")
                override fun negotiate(input: ModelInput) = ModelPlan(ToolEnforcement.NONE)
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    requests += input.messages.map { it.toJson().toString() }
                    emit(ChatStreamEvent.Content("ok")); emit(ChatStreamEvent.Finished("stop")); emit(ChatStreamEvent.Done)
                }
                override fun importContinuation(value: ModelContinuation) {}
                override fun exportContinuation(): ModelContinuation? = null
                override fun close() {}
            }
            override fun tools(info: SessionInfo, cancellation: CancelSignal): HarnessTools = object : HarnessTools {
                override fun declarations(): List<ToolSpec> = emptyList()
                override fun execute(call: ToolCall, executionId: String, requestId: String) = HarnessToolResult("unused", false)
            }
            override fun systemPrompt(info: SessionInfo) = "SYSTEM"
            override fun checkActive(info: SessionInfo) {}
            override fun recoverToolResult(info: SessionInfo, intent: SessionToolIntent): HarnessToolResult? = null
            override fun summaryModel(info: SessionInfo): SummaryModel = summarizer
            override fun summaryCards(info: SessionInfo): SummaryCardStore = cards
        }
        try {
            NativeSessions(inbox, host(firstRequests), control, summaryWindow = { RecentTurns(1_200, 600) }, summaryExecutor = { java.util.concurrent.Executor { it.run() } }).use { sessions ->
                sessions.ensure(info).get(5, TimeUnit.SECONDS)
                for (n in 1..20) {
                    sessions.prompt(info.id, "r-$n", "用户消息 $n：请记住卡片名 计划卡$n 路径 /work/$n", DeliveryMode.Queue).get(5, TimeUnit.SECONDS)
                    sessions.whenIdle(info.id).get(5, TimeUnit.SECONDS)
                    if (firstRequests.any { prefaced(it) }) break
                }
            }
            val lastBefore = firstRequests.last { prefaced(it) }
            val secondRequests = requests()
            NativeSessions(inbox, host(secondRequests), control, summaryWindow = { RecentTurns(1_200, 600) }, summaryExecutor = { java.util.concurrent.Executor { it.run() } }).use { sessions ->
                sessions.ensure(info).get(5, TimeUnit.SECONDS)
                sessions.prompt(info.id, "after-restart", "用户消息 99：继续", DeliveryMode.Queue).get(5, TimeUnit.SECONDS)
                sessions.whenIdle(info.id).get(5, TimeUnit.SECONDS)
            }
            val firstAfter = secondRequests.first()
            assertTrue("the saved summary is still sent after a restart", prefaced(firstAfter))
            assertEquals("the same summary text is sent", lastBefore[1], firstAfter[1])
            assertTrue("history already summarized is not sent again", extends(lastBefore, firstAfter))
            assertFalse("dropped history is not sent again after restart", firstAfter.any { it.contains("用户消息 1：") })

            // Old session: persisted history but no summary state.
            val old = SessionInfo("old-session", "/isolated/workspace", "旧会话", SessionRole.orchestrator)
            inbox.ensure(old)
            inbox.atomic {
                val first = JSONObject().put("role", "user").put("content", "旧消息一")
                    .put("toolCalls", org.json.JSONArray()).put("toolCallId", JSONObject.NULL).put("images", org.json.JSONArray())
                val second = JSONObject().put("role", "assistant").put("content", "旧回复")
                    .put("toolCalls", org.json.JSONArray()).put("toolCallId", JSONObject.NULL).put("images", org.json.JSONArray())
                inbox.append(old.id, SessionMessage("old-1", first, JSONObject().put("kind", "dsh-superagent").put("form", "relay")), SessionBox.history)
                inbox.append(old.id, SessionMessage("old-2", second, JSONObject().put("kind", "dsh-superagent").put("form", "relay")), SessionBox.history)
            }
            val oldRequests = requests()
            NativeSessions(inbox, host(oldRequests), control, summaryWindow = { RecentTurns(1_200, 600) }, summaryExecutor = { java.util.concurrent.Executor { it.run() } }).use { sessions ->
                sessions.ensure(old).get(5, TimeUnit.SECONDS)
                sessions.prompt(old.id, "old-turn", "旧会话的新问题", DeliveryMode.Queue).get(5, TimeUnit.SECONDS)
                sessions.whenIdle(old.id).get(5, TimeUnit.SECONDS)
            }
            val oldRequest = oldRequests.first()
            assertFalse("an old session without a summary sends no summary message", prefaced(oldRequest))
            assertTrue(oldRequest.any { it.contains("旧消息一") })
            assertTrue(oldRequest.any { it.contains("旧回复") })
        } finally {
            control.shutdownNow()
            control.awaitTermination(5, TimeUnit.SECONDS)
            inbox.close()
        }
    }

    @Test(timeout = 60_000)
    fun aSlowSummaryNeverDelaysAUserReplyOrTheCut() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val summarizer = SummaryModel { _, _ ->
            started.countDown()
            release.await(15, TimeUnit.SECONDS)
            "慢摘要"
        }
        Fixture(summarizer, summaryExecutor = null).use { f ->
            f.sessions.ensure(f.info).get(5, TimeUnit.SECONDS)
            for (n in 1..40) f.prompt(n)
            assertTrue("the summary model was called near the limit", started.await(2, TimeUnit.SECONDS))
            assertEquals(40, f.outputs.size)
            assertTrue("a cut still happened", (1 until f.requests.size).any { !extends(f.requests[it - 1], f.requests[it]) })
            assertTrue("slow summary never yields a summary message", f.requests.none { prefaced(it) })
            release.countDown()
        }
    }

    @Test fun desktopSummarySettingsFollowTheSwitchAndFolder() {
        val cards = FakeCards()
        var settings = AppSettings(summaryBeforeCut = false)
        val summary = DesktopSummarySettings({ settings }, cards)
        assertNull("disabled: no summary model", summary.model { error("must not open a model") })
        assertNull("disabled: no summary cards", summary.cards())
        settings = AppSettings(summaryBeforeCut = true, summaryFolder = "我的记忆")
        assertNotNull("enabled: summary model is available", summary.model { error("lazy") })
        assertEquals("enabled: summary cards are available", cards, summary.cards())
        assertEquals("我的记忆", summary.folder())
    }

    @Test(timeout = 60_000)
    fun turningSummariesOffUsesRecentTurnsWithoutACardOrASummaryCall() {
        val settings = AppSettings(summaryBeforeCut = false)
        val cards = FakeCards()
        Fixture(SummaryModel { _, _ -> "不应调用" }, cards, desktopSettings = { settings }).use { f ->
            f.sessions.ensure(f.info).get(5, TimeUnit.SECONDS)
            for (n in 1..30) f.prompt(n)
            assertEquals(30, f.outputs.size)
            assertTrue("the summary model is never called", f.summaryRequests.isEmpty())
            assertTrue("no summary card is created", cards.snapshot().isEmpty())
            assertTrue("no summary preface is sent", f.requests.none { prefaced(it) })
            assertEquals("no summary state is saved", null, f.inbox.state(f.info.id, "context-summary"))
            assertTrue("the plain recent-turns context still sends the whole history",
                f.requests.last().any { row -> row.contains("用户消息 1：") })
        }
    }

    @Test(timeout = 60_000)
    fun aConfiguredFolderHoldsTheSummaryCard() {
        val settings = AppSettings(summaryBeforeCut = true, summaryFolder = "我的记忆")
        val cards = FakeCards()
        Fixture(SummaryModel { _, _ -> "不应调用" }, cards, desktopSettings = { settings }).use { f ->
            f.sessions.ensure(f.info).get(5, TimeUnit.SECONDS)
            for (n in 1..40) f.prompt(n)
            assertTrue("the summary model ran", f.summaryRequests.isNotEmpty())
            val card = cards.snapshot().single()
            assertTrue("the card lives in the configured folder: ${card.second}",
                card.second.startsWith("我的记忆/"))
            assertTrue("the card holds the summary", card.third.contains("桌面摘要"))
            assertTrue("the summary is sent as the preface", f.requests.any { prefaced(it) })
        }
    }

    @Test(timeout = 60_000)
    fun aFailingSummaryModelIsLoggedAndTheConversationContinues() {
        val summarizer = SummaryModel { _, _ -> throw IllegalStateException("model unavailable") }
        Fixture(summarizer).use { f ->
            f.sessions.ensure(f.info).get(5, TimeUnit.SECONDS)
            for (n in 1..30) f.prompt(n)
            assertEquals(30, f.outputs.size)
            assertTrue("failure is written to the host diagnostic observations", f.observed.any { it.first == "context.summary.failed" })
            assertTrue("the cut still happens", f.requests.any { !it.any { row -> row.contains("用户消息 1：") } })
            assertTrue(f.requests.none { prefaced(it) })
        }
    }
}
