package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.conversation.acceptWorkspaceNotification

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.plugin.harness.shared.QuestionStore
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.plugin.standard.chat.context.ContextBudget
import com.mindtravel.reduction.plugin.standard.chat.context.ContextLine
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.plugin.standard.voice.ReplyStreamer
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.mindtravel.reduction.runtime.api.audio.SpeechOutput
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.plugin.standard.voice.model.TtsCache
import com.mindtravel.reduction.plugin.standard.voice.model.TtsSynthesizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import com.mindtravel.reduction.checks.application.testLibrary
import com.mindtravel.reduction.checks.application.blockPersonalWrites
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.sync.PersonalWire
import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ConversationHistoryTest {
    @get:Rule val temp = TemporaryFolder()

    private val answer = "用第二份资料。\n按原计划继续。"
    private val handoff = "助手的问题：要采用哪份资料？\n用户答复：$answer\n请按这次答复继续对话。"

    @Test
    fun retriesRecordedFailuresAcrossRestartWithoutDuplicatingOrSyncingPrivateText() {
        val dir = temp.newFolder()
        val other = handoff.replace("哪份资料", "哪个方案")
        val requests = LinkedBlockingQueue<Pair<String, String>>()
        val redraws = LinkedBlockingQueue<NativeEvent>()
        val events = { event: NativeEvent -> if (event == NativeEvent.HistoryChanged) redraws.add(event); Unit }
        val offline = open(dir, events) { _, _ -> throw NetworkException("测试连接失败") }
        assertTrue(offline.submit(handoff, answer, emptyList(), trace = "first", deliveryId = "answer-first", privateRouting = true))
        assertEquals(NativeEvent.HistoryChanged, redraws.poll(5, TimeUnit.SECONDS))
        assertTrue(offline.submit(other, answer, emptyList(), trace = "second", deliveryId = "answer-second", privateRouting = true))
        assertEquals(NativeEvent.HistoryChanged, redraws.poll(5, TimeUnit.SECONDS))

        val engine = { req: ChatRequest, callbacks: ChatCallbacks ->
            requests.add(req.turnId to requireNotNull(req.messages.last().content))
            callbacks.onInitialInputAccepted()
            callbacks.onCompleted("已收到答复。")
        }
        val conversation = open(dir, events, runEngine = engine)
        val visible = JSONArray(conversation.historyJson())
        assertTrue(visible.getJSONObject(0).getBoolean("retryTaskAnswer"))
        assertTrue(visible.getJSONObject(1).getBoolean("retryTaskAnswer"))
        assertFalse(testLibrary(dir).messages().toString().contains("retryTaskAnswer"))
        assertFalse(testLibrary(dir).messages().toString().contains("助手的问题"))
        assertFalse(conversation.retryTaskAnswer("answer-absent"))
        assertTrue(conversation.retryTaskAnswer("answer-first"))
        assertFalse(conversation.retryTaskAnswer("answer-first"))
        assertEquals("first" to handoff, requests.poll(5, TimeUnit.SECONDS))
        assertEquals(NativeEvent.HistoryChanged, redraws.poll(5, TimeUnit.SECONDS))

        val reopened = open(dir, events, runEngine = engine)
        assertFalse(reopened.retryTaskAnswer("answer-first"))
        assertTrue(JSONArray(reopened.historyJson()).getJSONObject(2).getBoolean("retryTaskAnswer"))
        assertTrue(reopened.retryTaskAnswer("answer-second"))
        assertEquals("second" to other, requests.poll(5, TimeUnit.SECONDS))
        assertEquals(NativeEvent.HistoryChanged, redraws.poll(5, TimeUnit.SECONDS))
        assertFalse(reopened.historyJson().contains("retryTaskAnswer"))
        assertEquals(4, JSONArray(reopened.historyJson()).length())
    }

    @Test
    fun sendingAToolEffectClosesAutomaticAnswerRecovery() {
        val dir = temp.newFolder()
        val notes = LinkedBlockingQueue<String>()
        val redraws = LinkedBlockingQueue<NativeEvent>()
        val conversation = open(dir, events = { event ->
            if (event is NativeEvent.ChatError) notes.add(event.message)
            if (event == NativeEvent.HistoryChanged) redraws.add(event)
        }) { req, callbacks ->
            if (req.messages.last().content?.endsWith("先有工具") == true) {
                callbacks.onInitialInputAccepted()
                assertTrue(callbacks.beforeToolExecution())
            }
            throw NetworkException("测试连接失败")
        }
        assertTrue(conversation.submit(handoff, answer, emptyList(), deliveryId = "answer-before", privateRouting = true))
        assertTrue(notes.poll(5, TimeUnit.SECONDS).contains("答复已保存"))
        assertEquals(NativeEvent.HistoryChanged, redraws.poll(5, TimeUnit.SECONDS))
        assertTrue(JSONArray(conversation.historyJson()).getJSONObject(0).getBoolean("retryTaskAnswer"))
        assertTrue(conversation.submit(handoff + "先有工具", answer, emptyList(), deliveryId = "answer-after", privateRouting = true))
        assertFalse(notes.poll(5, TimeUnit.SECONDS).contains("答复已保存"))
        val reopened = JSONArray(open(dir).historyJson())
        assertTrue(reopened.getJSONObject(0).getBoolean("retryTaskAnswer"))
        assertFalse(reopened.getJSONObject(1).has("retryTaskAnswer"))
    }

    @Test
    fun explicitlyInterruptedAnswersStayStoppedAfterRestart() {
        val dir = temp.newFolder()
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val chat = open(dir) { _, _ -> started.countDown(); release.await(5, TimeUnit.SECONDS) }
        try {
            assertTrue(chat.submit(handoff, answer, emptyList(), deliveryId = "answer-active", privateRouting = true))
            assertTrue(started.await(5, TimeUnit.SECONDS))
            assertTrue(chat.submit(handoff, answer, emptyList(), deliveryId = "answer-queued", privateRouting = true))
            assertTrue(chat.interrupt())
        } finally { release.countDown() }
        val reopened = open(dir)
        reopened.resumePendingTaskAnswers()
        assertFalse(reopened.retryTaskAnswer("answer-active"))
        assertFalse(reopened.retryTaskAnswer("answer-queued"))
        assertEquals(2, JSONArray(reopened.historyJson()).length())
        assertFalse(reopened.historyJson().contains("retryTaskAnswer"))
    }

    @Test
    fun reopensAnAnswerThatWasSavedButNeverHandled() {
        val dir = temp.newFolder()
        val accepted = LinkedBlockingQueue<String>()
        val first = open(dir) { req, _ -> accepted.add(req.turnId); Unit }
        assertTrue(first.submit(handoff, answer, emptyList(), trace = "outbox", deliveryId = "answer-pending", privateRouting = true))
        assertEquals("outbox", accepted.poll(5, TimeUnit.SECONDS))
        val recovered = LinkedBlockingQueue<String>()
        val second = open(dir) { req, cb ->
            cb.onCompleted("已处理。")
            recovered.add(req.turnId)
            Unit
        }
        second.resumePendingTaskAnswers()
        assertEquals("outbox", recovered.poll(5, TimeUnit.SECONDS))
        assertFalse(open(dir).historyJson().contains("retryTaskAnswer"))
    }

    @Test
    fun revokedAnswerCannotSendToTheModelOrStartATool() {
        val dir = temp.newFolder()
        val grant = java.util.concurrent.atomic.AtomicBoolean(true)
        val ready = LinkedBlockingQueue<ChatCallbacks>()
        val original = open(dir, answerAuthorization = { { grant.get() } }) { _, cb -> ready.put(cb) }
        assertTrue(original.submit(handoff, answer, emptyList(), deliveryId = "answer-revoked", privateRouting = true))
        val callbacks = requireNotNull(ready.poll(5, TimeUnit.SECONDS))
        grant.set(false)
        assertFalse(callbacks.beforeToolExecution())
        org.junit.Assert.assertThrows(IllegalStateException::class.java) { callbacks.beforeModelRequest() }
        val stopped = LinkedBlockingQueue<String>()
        val recovered = open(dir, events = { if (it is NativeEvent.ChatError) stopped.add(it.message) },
            answerAuthorization = { { grant.get() } }) { _, _ -> ready.add(callbacks) }
        recovered.resumePendingTaskAnswers()
        assertTrue(requireNotNull(stopped.poll(5, TimeUnit.SECONDS)).contains("授权已变化"))
        assertTrue(ready.isEmpty())
    }

    @Test
    fun onlyOneRecoveredSessionCanStartATool() {
        val dir = temp.newFolder()
        val firstCallbacks = LinkedBlockingQueue<ChatCallbacks>()
        val first = open(dir) { _, callbacks -> firstCallbacks.put(callbacks) }
        assertTrue(first.submit(handoff, answer, emptyList(), trace = "session", deliveryId = "answer-race", privateRouting = true))
        val firstRun = requireNotNull(firstCallbacks.poll(5, TimeUnit.SECONDS))

        val secondCallbacks = LinkedBlockingQueue<ChatCallbacks>()
        val second = open(dir) { _, callbacks -> secondCallbacks.put(callbacks) }
        second.resumePendingTaskAnswers()
        val secondRun = requireNotNull(secondCallbacks.poll(5, TimeUnit.SECONDS))
        assertTrue(firstRun.beforeToolExecution())
        assertFalse(secondRun.beforeToolExecution())
        assertFalse(open(dir).historyJson().contains("retryTaskAnswer"))
        assertTrue(first.submit(handoff, answer, emptyList(), deliveryId = "answer-race", privateRouting = true))
        assertFalse(first.submit("另一条答复", "另一条答复", emptyList(), deliveryId = "answer-race", privateRouting = true))
    }

    @Test
    fun taskAnswerOutboxReplaysAfterReceptionWithoutDuplicatingMessageOrTool() {
        // engineering-contracts.md: 会话持久接收后清除待发送内容。Stop between those two commits.
        for (handledBeforeRestart in listOf(false, true)) {
            val dir = temp.newFolder()
            val ordersFile = File(dir, "orders.sqlite3")
            val orders = QuestionStore(JdbcLedger(ordersFile))
            val grant = QuestionStore.AnswerBinding("study", "original-scope", "phone/original-grant")
            val delivery = QuestionStore.AnswerDelivery("interrupted-answer", grant, handoff, answer)
            val receipt = JSONArray(listOf(grant.project, "order", "input", answer)).toString()
            orders.recordAnswer(delivery.version, receipt, "选哪份？", "选哪份？", delivery)
            val deliveryId = "answer-${delivery.version}"
            val session = java.util.UUID.nameUUIDFromBytes(deliveryId.toByteArray(Charsets.UTF_8)).toString()
            val cardId = CardRepository(testLibrary(dir), File(dir, ".cards-render")).create("重投原件", "READ_ONCE").value
            val requests = java.util.concurrent.CopyOnWriteArrayList<String>()
            val toolResults = java.util.concurrent.CopyOnWriteArrayList<String>()
            val finished = LinkedBlockingQueue<String>()
            fun engine(handle: Boolean) = object : ChatEngine {
                override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                    requests += request.turnId
                    assertEquals(handoff, request.messages.last().content)
                    if (handle) {
                        callbacks.onInitialInputAccepted()
                        assertTrue(callbacks.beforeToolExecution())
                        val result = tools.executeWithOutcome("read_card", JSONObject().put("card_ref", cardId).toString())
                        assertEquals(ToolExecution.Status.SUCCEEDED, result.status)
                        toolResults += result.text
                        callbacks.onCompleted("已读取原件。")
                    }
                    finished.put(request.turnId)
                }
            }
            val first = open(dir, engineOverride = engine(handledBeforeRestart))
            assertTrue(first.submit(delivery.message, delivery.note, emptyList(), trace = session, deliveryId = deliveryId, privateRouting = true))
            assertEquals(session, finished.poll(5, TimeUnit.SECONDS))
            // No finishDelivery: the process loses the acknowledgement after durable reception.
            val reopenedOrders = QuestionStore(JdbcLedger(ordersFile))
            val pending = reopenedOrders.pendingDeliveries().single()
            assertEquals(delivery, pending)
            assertEquals(receipt, reopenedOrders.answer(pending.version))
            val recovered = open(dir, engineOverride = engine(true))
            repeat(2) {
                assertTrue(recovered.submit(pending.message, pending.note, emptyList(), trace = session,
                    deliveryId = "answer-${pending.version}", privateRouting = true))
            }
            assertEquals(1, requests.size) // A duplicate receipt must not start another model/tool turn.
            reopenedOrders.finishDelivery(pending.version)
            recovered.resumePendingTaskAnswers()
            if (!handledBeforeRestart) assertEquals(session, finished.poll(5, TimeUnit.SECONDS))
            open(dir, engineOverride = engine(true)).resumePendingTaskAnswers()
            assertEquals(List(if (handledBeforeRestart) 1 else 2) { session }, requests.toList())
            assertEquals(1, toolResults.size)
            assertTrue(toolResults.single().contains("READ_ONCE"))
            val saved = JSONArray(open(dir).historyJson())
            val users = (0 until saved.length()).map(saved::getJSONObject).filter { it.getString("role") == "user" }
            assertEquals(listOf(deliveryId), users.map { it.getString("id") })
            assertEquals(answer, users.single().getString("content"))
            assertEquals(1, testLibrary(dir).messages().count { it.id.value == deliveryId })
            val finalOrders = QuestionStore(JdbcLedger(ordersFile))
            assertTrue(finalOrders.pendingDeliveries().isEmpty())
            assertEquals(grant, finalOrders.answerBinding(delivery.version))
        }
    }

    @Test
    fun rejectedTaskAnswerReceptionKeepsTheOriginalOutboxForRetry() {
        val dir = temp.newFolder()
        val ordersFile = File(dir, "orders.sqlite3")
        val grant = QuestionStore.AnswerBinding("study", "original-scope", "phone/original-grant")
        val delivery = QuestionStore.AnswerDelivery("rejected-answer", grant, handoff, answer)
        val receipt = JSONArray(listOf(grant.project, "order", "input", answer)).toString()
        QuestionStore(JdbcLedger(ordersFile)).recordAnswer(delivery.version, receipt, "选哪份？", "选哪份？", delivery)
        val deliveryId = "answer-${delivery.version}"
        val requests = LinkedBlockingQueue<String>()
        val first = open(dir) { request, callbacks ->
            requests.add(request.turnId)
            callbacks.onCompleted("不应在拒写期间执行。")
        }
        blockPersonalWrites(dir, "records").use {
            assertFalse(first.submit(delivery.message, delivery.note, emptyList(), trace = "original-session",
                deliveryId = deliveryId, privateRouting = true))
            assertTrue(requests.isEmpty())
            assertTrue(testLibrary(dir).messages().isEmpty())
            val rejectedOrders = QuestionStore(JdbcLedger(ordersFile))
            assertEquals(listOf(delivery), rejectedOrders.pendingDeliveries())
            assertEquals(receipt, rejectedOrders.answer(delivery.version))
            assertEquals(grant, rejectedOrders.answerBinding(delivery.version))
        }
        val reopenedOrders = QuestionStore(JdbcLedger(ordersFile))
        val pending = reopenedOrders.pendingDeliveries().single()
        val recovered = open(dir) { request, callbacks ->
            callbacks.onInitialInputAccepted()
            callbacks.onCompleted("已接收原答复。")
            requests.add(request.turnId)
        }
        assertTrue(recovered.submit(pending.message, pending.note, emptyList(), trace = "original-session",
            deliveryId = "answer-${pending.version}", privateRouting = true))
        assertEquals("original-session", requests.poll(5, TimeUnit.SECONDS))
        reopenedOrders.finishDelivery(pending.version)
        assertTrue(QuestionStore(JdbcLedger(ordersFile)).pendingDeliveries().isEmpty())
        val saved = JSONArray(open(dir).historyJson())
        val users = (0 until saved.length()).map(saved::getJSONObject).filter { it.getString("role") == "user" }
        assertEquals(listOf(deliveryId), users.map { it.getString("id") })
        assertEquals(answer, users.single().getString("content"))
    }

    @Test
    fun startupQueuesPendingAnswersBehindAnActiveTurnOnlyOnce() {
        val dir = temp.newFolder()
        val saved = LinkedBlockingQueue<String>()
        val first = open(dir) { req, _ -> saved.put(req.turnId) }
        assertTrue(first.submit(answer, answer, emptyList(), trace = "pending", deliveryId = "answer-queued", privateRouting = true))
        assertEquals("pending", saved.poll(5, TimeUnit.SECONDS))

        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val recovered = LinkedBlockingQueue<String>()
        val second = open(dir) { req, callbacks ->
            if (req.turnId == "active") {
                started.countDown()
                check(release.await(5, TimeUnit.SECONDS))
            }
            callbacks.onCompleted("收到。")
            recovered.add(req.turnId)
        }
        assertTrue(second.submit("新的消息", "新的消息", emptyList(), trace = "active"))
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(2) { second.resumePendingTaskAnswers() }
        } finally {
            release.countDown()
        }
        assertEquals("active", recovered.poll(5, TimeUnit.SECONDS))
        assertEquals("pending", recovered.poll(5, TimeUnit.SECONDS))
        val history = JSONArray(open(dir).historyJson())
        assertEquals(4, history.length())
        assertFalse(history.toString().contains("retryTaskAnswer"))
    }

    @Test
    fun orchestratorDeliveryCommitsOnceUnderItsOriginalQuestion() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("origin", "核对资料")).put(line("later", "后来问的事").put("at", 10)))
        val conversation = open(dir)
        val notifications = mutableListOf<String>()
        val onWorkspaceDelivery: (String, String) -> Unit = { id, _ -> notifications += id }
        conversation.onWorkspaceDelivery = onWorkspaceDelivery
        val blockedSave = blockPersonalWrites(dir, "content_parts")
        assertFalse(conversation.acceptWorkspaceDelivery("notice", "origin", 1, "已核对。"))
        assertEquals(2, JSONArray(conversation.historyJson()).length())
        assertTrue(notifications.isEmpty())
        blockedSave.close()
        assertTrue(conversation.acceptWorkspaceDelivery("notice", "origin", 1, "已核对。", "采用第一份吗？"))

        val reopened = open(dir)
        reopened.onWorkspaceDelivery = onWorkspaceDelivery
        assertTrue(reopened.acceptWorkspaceDelivery("notice", "origin", 1, "已核对。", "采用第一份吗？"))
        assertTrue(testLibrary(dir).messages().none { it.id.value.startsWith("workspace-result-") })
        val lines = JSONArray(reopened.historyJson())
        assertEquals(3, lines.length())
        assertEquals("origin", lines.getJSONObject(0).getString("id"))
        assertEquals("assistant", lines.getJSONObject(1).getString("role"))
        assertEquals("已核对。\n\n采用第一份吗？", lines.getJSONObject(1).getString("content"))
        assertEquals("later", lines.getJSONObject(2).getString("id"))
        assertEquals(listOf(lines.getJSONObject(1).getString("id")), notifications)
    }

    @Test
    fun orchestratorDeliveryAppendsAfterRetentionWithoutRepeatingAfterItsOwnLineAgesOut() {
        val dir = temp.newFolder()
        val rows = JSONArray()
        repeat(105) { index -> rows.put(line("question-$index", "问题").put("at", index + 1)) }
        seed(dir, rows)
        val conversation = open(dir)
        assertTrue(conversation.acceptWorkspaceDelivery("old", "question-0", 1, "长期任务的结果"))
        assertEquals("长期任务的结果", JSONArray(conversation.historyJson()).getJSONObject(99).getString("content"))

        val laterAt = System.currentTimeMillis() + 1000
        testLibrary(dir).transaction {
            repeat(105) { index -> put(PersonalMessage(MessageId("later-" + index), "user", "新问题", laterAt + index)) }
        }
        conversation.reloadPersonalMessages()
        assertEquals(210, testLibrary(dir).messages().size)
        val reopened = open(dir)
        assertFalse(reopened.historyJson().contains("长期任务的结果"))
        assertTrue(reopened.acceptWorkspaceDelivery("old", "question-0", 1, "长期任务的结果"))
        assertFalse(reopened.historyJson().contains("长期任务的结果"))

        reopened.clear()
        assertTrue(reopened.acceptWorkspaceDelivery("cleared", "question-104", 105, "清空前的结果"))
        assertEquals(0, JSONArray(reopened.historyJson()).length())
    }

    @Test fun deliverySummarizesOnceAndPreservesOriginalLinksAndQuestion() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "比较论文")))
        var calls = 0
        val conversation = open(dir, summarize = { request, reply ->
            calls++
            assertEquals("比较论文", request)
            assertEquals("完成核对", reply)
            "两页的图表一致。"
        })
        val event = JSONObject().put("id", "finished").put("originMessageId", "source").put("originAt", 1)
            .put("kind", "delivery").put("summary", "完成核对\n\n[论文](#card=paper)").put("question", "要导出吗？")
        assertTrue(conversation.acceptWorkspaceNotification(event))
        assertTrue(conversation.acceptWorkspaceNotification(event))
        assertEquals(1, calls)
        assertEquals("两页的图表一致。\n\n[论文](#card=paper)\n\n要导出吗？",
            JSONArray(conversation.historyJson()).getJSONObject(1).getString("content"))
    }

    @Test fun summaryKeepsDistinctInlineAndStandaloneCardTargets() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source","整理财务三卡")))
        val summary = "已核实[汇总](#card=summary)。示例：`[明细](#card=base)`"
        val chat = open(dir,summarize = { _,_ -> summary })
        val event = JSONObject().put("id","links").put("originMessageId","source").put("originAt",1)
            .put("kind","delivery").put("summary","请读[汇总](#card=summary)，并查[九章](#card=base)与[算力](#card=gpu)。\n\n[原汇总](#card=summary)")
        assertTrue(chat.acceptWorkspaceNotification(event))
        assertEquals(summary+"\n\n[九章](#card=base)\n\n[算力](#card=gpu)",
            JSONArray(chat.historyJson()).getJSONObject(1).getString("content"))
    }

    @Test fun notificationUsesOnlyItsFrozenCardTargetsAfterSummarization() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source","读取测试结果")))
        val chat = open(dir,summarize = { _,_ -> "结果来自[虚构标签](#card=invented)。" })
        val event = JSONObject().put("id","typed-links").put("originMessageId","source").put("originAt",1)
            .put("kind","delivery").put("summary","结果已就绪。示例：`[额外](#card=example)`\n\n[原件](#card=known)")
            .put("cardLinks",JSONArray().put(JSONObject().put("title","原件").put("href","#card=known")))
        assertTrue(chat.acceptWorkspaceNotification(event))
        val content = JSONArray(chat.historyJson()).getJSONObject(1).getString("content")
        assertTrue(content.contains("虚构标签"))
        assertEquals(setOf("#card=known"),com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown.targets(content))
    }

    @Test fun deliveryPersistsItsFullReportLinkAcrossSummaryAndRestart() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source","列出全部发票")))
        val chat = open(dir,summarize = { _,_ -> "已完成盘点。" })
        val href = "#chief-report=06b2c7bd-1548-4994-9430-b0ac62141f00&project=lab&revision=" + "a".repeat(64)
        val event = JSONObject().put("id","full-report").put("originMessageId","source").put("originAt",1)
            .put("kind","delivery").put("summary","原汇报摘要").put("reportHref",href).put("cardLinks",JSONArray())
        assertTrue(chat.acceptWorkspaceNotification(event))
        val expected = "已完成盘点。\n\n[查看完整结果]($href)"
        assertEquals(expected,JSONArray(chat.historyJson()).getJSONObject(1).getString("content"))
        val reopened = open(dir,summarize = { _,_ -> error("A delivered report must not be summarized again") })
        assertTrue(reopened.acceptWorkspaceNotification(event))
        assertEquals(expected,JSONArray(reopened.historyJson()).getJSONObject(1).getString("content"))
        assertEquals(2,JSONArray(reopened.historyJson()).length())
    }

    @Test fun savingAnotherMessagePreservesAnAlreadyMergedEdit() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("first", "original")))
        val chat = open(dir, runEngine = { _, _ -> })
        testLibrary(dir).transaction {
            put(requireNotNull(message(MessageId("first"))).copy(content = "merged edit"))
        }
        assertTrue(chat.submit("second"))
        assertEquals(listOf("merged edit", "second"), testLibrary(dir).messages().sortedBy { it.at }.map { it.content })
    }

    @Test fun pictureOriginalSurvivesTypedStorageRestartAndTransfer() {
        val dir = temp.newFolder()
        val bytes = ByteArray(140_000) { (it * 31).toByte() }
        val history = HistoryRepository(testLibrary(dir), File(dir, "conversation.context"))
        val writer = history.load { }
        val photo = HistoryRepository.Entry("photo", "user", "笔记", 1,
            originals = listOf(HistoryRepository.Original("photo.png", "image/png", bytes)))
        assertEquals(HistoryRepository.SaveResult.SAVED, writer.save(HistoryRepository.Snapshot(listOf(photo),0,emptySet()),false))
        val peer = temp.newFolder()
        val received = testLibrary(peer)
        val snapshot = PersonalWire.decode(PersonalWire.encode(testLibrary(dir).snapshot())).copy(libraryId = received.libraryId)
        received.transaction { replace(snapshot) }
        val chat = open(peer)
        val row = JSONArray(chat.historyJson()).getJSONObject(0)
        assertEquals("笔记", row.getString("content"))
        val attachment = row.getJSONArray("attachments").getJSONObject(0)
        val original = requireNotNull(chat.original("photo", attachment.getString("id")))
        assertEquals("image/png", original.first)
        org.junit.Assert.assertArrayEquals(bytes, original.second.use { it.readBytes() })
        assertTrue(chat.original("another-message", attachment.getString("id")) == null)
    }

    private fun seed(dir: File, rows: JSONArray, clearedAt: Long = 0) {
        val repository = HistoryRepository(testLibrary(dir), File(dir, "conversation.context"))
        val entries = (0 until rows.length()).map { index ->
            val row = rows.getJSONObject(index)
            HistoryRepository.Entry(row.getString("id"), row.getString("role"), row.getString("content"), row.getLong("at"))
        }
        assertEquals(HistoryRepository.SaveResult.SAVED,
            repository.load { }.save(HistoryRepository.Snapshot(entries,clearedAt,emptySet()),false))
    }

    private fun line(id: String, content: String) = JSONObject()
        .put("id", id).put("at", 1).put("role", "user").put("content", content)

    @Test fun failedSaveKeepsStoredHistoryAndDoesNotSendTheNewMessage() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("old-message", "Keep this")))
        val original = testLibrary(dir).messages()
        val messages = mutableListOf<String>()
        val conversation = open(dir, events = { if (it is NativeEvent.Error) messages.add(it.message) })
        blockPersonalWrites(dir, "content_parts").use { assertFalse(conversation.submit("Do not send")) }
        assertEquals(listOf("保存对话失败，请重试。"), messages)
        assertEquals(original, testLibrary(dir).messages())
        assertTrue(open(dir).historyJson().contains("Keep this"))
        assertFalse(conversation.historyJson().contains("Do not send"))
    }

    @Test fun clearPublishesNeitherEmptyHistoryNorClearTimeUntilSaved() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("old", "Keep until clear commits").put("at", 7)), clearedAt = 3)
        val conversation = open(dir)
        val before = conversation.historyJson()
        blockPersonalWrites(dir, "content_parts", "DELETE").use {
            assertFalse(conversation.clear())
            assertEquals(before, open(dir).historyJson())
        }
        assertTrue(conversation.clear())
        assertEquals(0, JSONArray(open(dir).historyJson()).length())
        assertEquals(Record.Deleted, testLibrary(dir).snapshot().messages[MessageId("old")])
    }

    @Test fun unreadableHistoryCannotBeReplacedAndRecoversInSameSession() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("old", "keep me")))
        val store = testLibrary(dir)
        store.transaction { setMeta("history.header", "{") }
        val chat = open(dir)
        assertFalse(chat.acceptWorkspaceDelivery("late","old",1,"new reply"))
        assertFalse(chat.clear())
        assertTrue(runCatching { chat.historyJson() }.isFailure)
        assertEquals("keep me",store.messages().single().content)
        store.transaction { setMeta("history.header", "{}") }
        assertTrue(chat.acceptWorkspaceDelivery("late","old",1,"new reply"))
        val saved = JSONArray(open(dir).historyJson())
        assertTrue((0 until saved.length()).any { saved.getJSONObject(it).optString("content") == "keep me" })
        assertTrue((0 until saved.length()).any { saved.getJSONObject(it).optString("content") == "new reply" })
    }

    @Test fun unavailableDatabaseRecoversBeforeNextWrite() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("old", "original")))
        val underlying = com.mindtravel.reduction.data.storage.JdbcLedger(File(dir,"personal.sqlite3"))
        var unavailable = false
        val connection = object : com.mindtravel.reduction.runtime.api.storage.LedgerConnection {
            override fun <T> transaction(work: (com.mindtravel.reduction.runtime.api.storage.LedgerSql) -> T): T {
                check(!unavailable) { "simulated unavailable database" }
                return underlying.transaction(work)
            }
        }
        val store = PersonalStore(connection)
        unavailable = true
        val chat = open(dir, history=HistoryRepository(store,File(dir,"conversation.context")), runEngine={ _,_ -> })
        assertFalse(chat.submit("after"))
        assertEquals("original",testLibrary(dir).messages().single().content)
        unavailable = false
        assertTrue(chat.submit("after"))
        val saved = JSONArray(open(dir).historyJson())
        assertEquals(listOf("original","after"),(0 until saved.length()).map(saved::getJSONObject).map { it.getString("content") })
    }

    @Test fun malformedHistoryMetadataDoesNotGrantWriteAccess() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("old", "original")))
        val store = testLibrary(dir)
        store.transaction { setMeta("history.header", "[{") }
        val chat = open(dir)
        assertFalse(chat.clear())
        assertFalse(chat.acceptWorkspaceDelivery("reply","old",1,"after"))
        assertEquals("[{",store.transaction { meta("history.header") })
        assertEquals("original",store.messages().single().content)
    }

    @Test fun mixedUploadsSurviveHistoryAndPersonalSync() {
        val dir = temp.newFolder()
        val body = "# 独立资料\r\n@工程\n文档里的话 🐈\n"
        val file = JSONObject().put("name", "会议笔记.md").put("mediaType", "text/markdown").put("text", body)
        val image = JSONObject().put("name", "图.png").put("mediaType", "image/png").put("base64", "iVBORw0KGgo=")
        val requests = LinkedBlockingQueue<ChatRequest>()
        val shown = LinkedBlockingQueue<String>()
        val chat = open(dir, { if (it is NativeEvent.ReplyBegin) shown.add(it.text) }) { req, callbacks ->
            requests.add(req)
            callbacks.onCompleted("收到。")
        }
        val typed = "只总结第一点。"
        assertTrue(chat.submitWithPictures(typed, JSONArray().put(file).put(image).toString()))
        val message = requests.poll(5, TimeUnit.SECONDS)!!.messages.last()
        assertEquals(listOf("图.png"), message.images.map { it.name })
        fun material(text: String) = JSONObject(text.substringAfter("附件清单（JSON）：\n")).getJSONArray("files").getJSONObject(0)
        assertTrue(message.content!!.startsWith(typed))
        assertEquals("会议笔记.md", material(message.content!!).getString("name"))
        assertEquals(BlobHash.of(body.toByteArray()).value, material(message.content!!).getString("sha256"))
        assertFalse(material(message.content!!).has("text"))
        assertFalse(message.content!!.contains("文档里的话"))
        val label = typed + "\n［附件：会议笔记.md］\n［附件：图.png］"
        assertEquals(label, shown.poll(5, TimeUnit.SECONDS))
        val peer = temp.newFolder()
        val target = testLibrary(peer)
        val incoming = PersonalWire.decode(PersonalWire.encode(testLibrary(dir).snapshot())).copy(libraryId = target.libraryId)
        target.transaction { replace(incoming) }
        for (folder in listOf(dir, peer)) {
            val reopened = open(folder) { req, callbacks -> requests.add(req); callbacks.onCompleted("仍可读取。") }
            val row = JSONArray(reopened.historyJson()).getJSONObject(0)
            assertEquals(label, row.getString("content"))
            val refs = row.getJSONArray("attachments")
            assertEquals(listOf("会议笔记.md", "图.png"), (0 until refs.length()).map { refs.getJSONObject(it).getString("name") })
            val original = reopened.original(row.getString("id"), refs.getJSONObject(0).getString("id"))!!
            assertEquals("text/markdown", original.first)
            org.junit.Assert.assertArrayEquals(body.toByteArray(), original.second.use { it.readBytes() })
            assertTrue(reopened.submit("继续"))
            val earlier = requests.poll(5, TimeUnit.SECONDS)!!.messages.first { it.role.wire == "user" }.content!!
            assertEquals(BlobHash.of(body.toByteArray()).value, material(earlier).getString("sha256"))
            assertFalse(earlier.contains("文档里的话"))
        }
    }

    @Test fun voiceAndInvalidUploadsUseTheNormalSubmissionContract() {
        val dir = temp.newFolder()
        val observed = LinkedBlockingQueue<NativeEvent>()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val chat = open(dir, { observed.add(it) }) { req, cb -> requests.add(req); cb.onCompleted("收到。") }
        val file = JSONObject().put("name", "空.md").put("mediaType", "text/markdown").put("text", "")
        val image = JSONObject().put("name", "图.png").put("mediaType", "image/png").put("base64", "iVBORw0KGgo=")
        fun files(vararg rows: Any) = JSONArray(rows.toList()).toString()
        val invalid = listOf(
            "[", files(file) + " trailing", files(file, 1), files(file, file, file, file, file),
            files(file, JSONObject(image.toString()).put("base64", ":")),
            files(file, JSONObject(file.toString()).put("name", "a/b.md")),
            files(file, JSONObject(file.toString()).put("text", 1)),
            files(file, JSONObject(file.toString()).put("base64", "YQ==")),
            files(file, JSONObject(file.toString()).put("mediaType", "application/pdf")),
            files(file, JSONObject(file.toString()).put("text", "é".repeat(524289)))
        )
        for (payload in invalid) {
            assertFalse(chat.submitWithPictures("保留这段草稿", payload))
            assertTrue(observed.poll(5,TimeUnit.SECONDS) is NativeEvent.Error)
        }
        assertTrue(requests.isEmpty())
        assertEquals(0, JSONArray(chat.historyJson()).length())
        assertEquals(1048576, com.mindtravel.reduction.plugin.standard.chat.history.ChatUpload.parse(files(JSONObject(file.toString()).put("text", "é".repeat(524288)))).single().bytes.size)
        assertTrue(chat.submitVoice("voice-doc", "", files(file)))
        val first = requests.poll(5, TimeUnit.SECONDS)!!
        assertEquals("voice-doc", first.turnId)
        assertTrue(first.messages.last().images.isEmpty())
        val manifest = JSONObject(first.messages.last().content!!.substringAfter("附件清单（JSON）：\n")).getJSONArray("files")
        assertEquals(BlobHash.of(byteArrayOf()).value, manifest.getJSONObject(0).getString("sha256"))
        assertFalse(manifest.getJSONObject(0).has("text"))
        assertEquals("［附件：空.md］", JSONArray(chat.historyJson()).getJSONObject(0).getString("content"))
        assertTrue(chat.submitVoice("voice-image", "原有图片路径", files(image)))
        val next = requests.poll(5, TimeUnit.SECONDS)!!
        assertEquals("voice-image", next.turnId)
        assertEquals("图.png", next.messages.last().images.single().name)
        assertTrue(chat.submitVoice("voice-only", "原有语音路径", "[]"))
        assertEquals("原有语音路径", requests.poll(5, TimeUnit.SECONDS)!!.messages.last().content)
    }

    @Test fun rawAttachmentsKeepTheirBytesAndTrustedIdentitiesAcrossReopenAndSync() {
        val dir = temp.newFolder()
        val content = listOf(
            "%PDF-1.7\nopaque scanned document\n".toByteArray() + byteArrayOf(0,-1,2),
            "%PDF-1.7\ndifferent document with the same filename\n".toByteArray(),
            byteArrayOf(0,-1,-2,3),
            "# PRIVATE_FILE_BODY\r\nOnly an agent reading the original should see this.".toByteArray())
        val names = listOf("扫描件.pdf","扫描件.pdf","data.bin","notes.md")
        val types = listOf("application/pdf","application/pdf","application/octet-stream","text/markdown")
        val payload = JSONArray(content.mapIndexed { index, bytes -> JSONObject().put("name",names[index])
            .put("mediaType",types[index]).put("base64",java.util.Base64.getEncoder().encodeToString(bytes)) }).toString()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val origins = LinkedBlockingQueue<com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin>()
        val chat = open(dir, observeOrigin = { origins.add(it) }) { request, cb -> requests.add(request); cb.onCompleted("已保存原件。") }
        assertTrue(chat.submitWithPictures("交给工作区读取",payload))
        val request = requests.poll(5,TimeUnit.SECONDS)!!
        val origin = origins.poll(5,TimeUnit.SECONDS)!!
        assertTrue(request.messages.last().images.isEmpty())
        val modelText = request.messages.last().content!!
        assertFalse(modelText.contains("PRIVATE_FILE_BODY"))
        assertFalse(modelText.contains("opaque scanned document"))
        val manifest = JSONObject(modelText.substringAfter("附件清单（JSON）：\n"))
        assertEquals(origin.messageId,manifest.getString("messageId"))
        assertEquals(names,origin.attachments.map { it.name })
        assertEquals(content.map { BlobHash.of(it).value },origin.attachments.map { it.sha256 })
        assertEquals(4,origin.attachments.map { it.id }.toSet().size)
        assertTrue(origin.attachmentsJson().similar(manifest.getJSONArray("files")))
        val peer = temp.newFolder()
        val target = testLibrary(peer)
        target.transaction { replace(PersonalWire.decode(PersonalWire.encode(testLibrary(dir).snapshot())).copy(libraryId=target.libraryId)) }
        for (folder in listOf(dir,peer)) {
            val reopened = open(folder) { req, cb -> requests.add(req); cb.onCompleted("仍在聊天中。") }
            val row = JSONArray(reopened.historyJson()).getJSONObject(0)
            val refs = row.getJSONArray("attachments")
            assertEquals(origin.messageId,row.getString("id"))
            for (index in content.indices) {
                assertEquals(origin.attachments[index].id,refs.getJSONObject(index).getString("id"))
                val original = requireNotNull(reopened.original(origin.messageId,origin.attachments[index].id))
                assertEquals(types[index],original.first)
                assertArrayEquals(content[index],original.second.use { it.readBytes() })
            }
            assertTrue(reopened.submit("继续"))
            val earlier = requests.poll(5,TimeUnit.SECONDS)!!.messages.first { it.role == Role.USER }.content!!
            assertTrue(manifest.similar(JSONObject(earlier.substringAfter("附件清单（JSON）：\n"))))
        }
    }

    @Test fun rawAttachmentSaveFailureDoesNotStartAModelAndCanRetry() {
        val dir = temp.newFolder()
        val bytes = byteArrayOf(0,1,-1,2)
        val payload = JSONArray().put(JSONObject().put("name","raw.pdf").put("mediaType","application/pdf")
            .put("base64",java.util.Base64.getEncoder().encodeToString(bytes))).toString()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val chat = open(dir) { request, cb -> requests.add(request); cb.onCompleted("收到。") }
        blockPersonalWrites(dir,"content_parts").use { assertFalse(chat.submitWithPictures("读取原件",payload)) }
        assertTrue(requests.isEmpty())
        assertTrue(testLibrary(dir).messages().isEmpty())
        assertTrue(chat.submitWithPictures("读取原件",payload))
        assertTrue(requests.poll(5,TimeUnit.SECONDS) != null)
        val message = testLibrary(dir).messages().single { it.role == "user" }
        assertArrayEquals(bytes,testLibrary(dir).openOriginal(message.attachments.single().id).use { it.readBytes() })
    }

    @Test fun messageRemovalAfterCommitCannotLeaveTheConversationBusy() {
        val dir = temp.newFolder()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val chat = open(dir) { request, cb -> requests.add(request); cb.onCompleted("收到。") }
        chat.onChange = {
            testLibrary(dir).transaction { messages().filter { it.role == "user" }.forEach { deleteMessage(it.id) } }
        }
        val payload = JSONArray().put(JSONObject().put("name","original.pdf").put("mediaType","application/pdf")
            .put("base64","AAEC/w==")).toString()
        assertFalse(chat.submitWithPictures("读取原件",payload))
        assertFalse(chat.isBusy())
        assertTrue(requests.isEmpty())
        assertEquals(0,JSONArray(chat.historyJson()).length())
        chat.onChange = {}
        assertTrue(chat.submit("新的消息仍可发送"))
        assertEquals("新的消息仍可发送",requests.poll(5,TimeUnit.SECONDS)!!.messages.last().content)
    }

    @Test fun changedAttachmentCannotMixAnOldDispatchOriginWithANewModelManifest() {
        val dir = temp.newFolder()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val chat = open(dir,observeOrigin = { origin ->
            testLibrary(dir).transaction {
                val saved = requireNotNull(message(MessageId(origin.messageId)))
                val changed = saved.attachments.single().copy(content=putBlob("changed-original".byteInputStream()))
                put(saved.copy(attachments=listOf(changed)))
            }
        }) { request, cb -> requests.add(request); cb.onCompleted("不应运行") }
        chat.onWorkspaceDeliveryReady = { finished.countDown() }
        val payload = JSONArray().put(JSONObject().put("name","original.pdf").put("mediaType","application/pdf")
            .put("base64","AAEC/w==")).toString()
        assertTrue(chat.submitWithPictures("读取原件",payload))
        assertTrue(finished.await(5,TimeUnit.SECONDS))
        assertFalse(chat.isBusy())
        assertTrue(requests.isEmpty())
        val saved = testLibrary(dir).messages().single { it.role == "user" }
        assertEquals(BlobHash.of("changed-original".toByteArray()),saved.attachments.single().content)
    }

    @Test fun fileCapacityIsIndependentOfTheNativeImageLimit() {
        val bytes = ByteArray(5*1024*1024) { 7 }
        val raw = JSONObject().put("name","large.png").put("mediaType","image/png")
            .put("base64",java.util.Base64.getEncoder().encodeToString(bytes))
        val file = com.mindtravel.reduction.plugin.standard.chat.history.ChatUpload.parse(JSONArray().put(raw).toString()).single()
        assertNull(file.image)
        assertArrayEquals(bytes,file.bytes)
        // Build one wire string, without extra 100-MiB fixture copies retained by JSONArray.
        val encodedChars = (50*1024*1024+1)/3*4 // This decoded size is divisible by three.
        val chunk = "A".repeat(8192)
        val oversized = buildString(2*encodedChars+256) {
            append('[')
            repeat(2) { index ->
                if (index > 0) append(',')
                append("{\"name\":\"").append(index).append(".bin\",\"mediaType\":\"application/octet-stream\",\"base64\":\"")
                repeat(encodedChars/chunk.length) { append(chunk) }
                append(chunk,0,encodedChars%chunk.length).append("\"}")
            }
            append(']')
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            com.mindtravel.reduction.plugin.standard.chat.history.ChatUpload.parse(oversized)
        }
    }

    @Test fun localLibraryReadsAreAvailableWithoutDelegationBeforeAndAfterSync() {
        val dir = temp.newFolder()
        val cards = CardRepository(testLibrary(dir), File(dir, ".cards-render"))
        val named = "点名的卡"
        val titleInName = "文件名里的卡"
        val titleInBody = "附件里的卡"
        val idInFilename = cards.create("引用编号", "普通卡").value
        for (name in listOf(named, titleInName, titleInBody)) cards.create(name, "个人卡片内容")
        val checks = LinkedBlockingQueue<List<ToolExecution.Status>>()
        fun host(folder: File) = open(folder, hasOrchestrator = false, inspectTools = { tools ->
            assertEquals(setOf("search_cards", "read_card"), tools.specs().map { it.name }.toSet())
            val statuses = listOf(named, titleInName, titleInBody, "#card=" + idInFilename).map { name ->
                tools.executeWithOutcome("read_card", JSONObject().put("card_ref", name).toString()).status
            }
            checks.add(statuses)
        }) { _, cb -> cb.onCompleted("收到。") }
        val expected = List(4) { ToolExecution.Status.SUCCEEDED }
        val upload = JSONObject().put("name", titleInName + "-#card=" + idInFilename + ".md")
            .put("mediaType", "text/markdown").put("text", titleInBody)
        assertTrue(host(dir).submitWithPictures("阅读" + named, JSONArray().put(upload).toString()))
        assertEquals(expected, checks.poll(5, TimeUnit.SECONDS))
        val peer = temp.newFolder()
        val target = testLibrary(peer)
        val snapshot = PersonalWire.decode(PersonalWire.encode(testLibrary(dir).snapshot())).copy(libraryId = target.libraryId)
        target.transaction { replace(snapshot) }
        for (folder in listOf(dir, peer)) {
            assertTrue(host(folder).submit("继续"))
            assertEquals(expected, checks.poll(5, TimeUnit.SECONDS))
        }
    }

    @Test fun cardBodyReachesOnlyTheNextAssistantRequestWithItsCallId() {
        val scenarios = listOf("会议纪要", "采购记录", "不存在的卡").map { captureReadCardRound(it) }
        val evidence = temp.newFile("assistant-rounds.json").apply { writeText(JSONArray(scenarios).toString()) }
        val script = requireNotNull(System.getProperty("reduction.assistantRoundCheck"))
        val output = temp.newFile("assistant-round-check.txt")
        val checker = ProcessBuilder("node", script, evidence.path)
            .redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue("Assistant card round verifier timed out", checker.waitFor(30, TimeUnit.SECONDS))
            assertEquals(output.readText(), 0, checker.exitValue())
        } finally { checker.destroyForcibly() }
    }

    @Test fun assistantAndOrchestratorConsultationCanSearchThenReadWithoutCompanyDispatch() {
        val dir = temp.newFolder()
        val cards = CardRepository(testLibrary(dir), File(dir, ".cards-render"))
        val selected = cards.create("项目/需求·近期", "READ_BY_STABLE_ID", "当前开发需求").value
        val before = testLibrary(dir).cards()
        val reads = LinkedBlockingQueue<String>()
        val configured = AppSettings(autoSpeak = false).let { cfg ->
            cfg.copy(roleModels = cfg.roleModels.copy(
                assistant = cfg.roleModels.assistant.copy(plugin = "deepseek", apis = cfg.roleModels.assistant.apis +
                    ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi("https://fixture.invalid/v1", "fixture-model", "fixture-key"))),
                orchestrator = cfg.roleModels.orchestrator.copy(plugin = "deepseek", apis = cfg.roleModels.orchestrator.apis +
                    ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi("https://fixture.invalid/v1", "fixture-model", "fixture-key")))))
        }
        val engine = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                assertEquals(setOf("search_cards", "read_card"), request.tools.map { it.name }.toSet())
                val result = JSONObject(tools.execute("search_cards", """{"query":"近期"}"""))
                val id = result.getJSONArray("cards").getJSONObject(0).getString("id")
                assertEquals(selected, id)
                val body = JSONObject(tools.execute("read_card", JSONObject().put("card_ref", id).toString()))
                reads.add(body.getString("text"))
                callbacks.onCompleted("已读取需求。")
            }
        }
        val conversation = open(dir, hasOrchestrator = false, configured = configured, engineOverride = engine,
            consult = { _, _, _ -> JSONObject().put("scope", "test-workspace") })
        assertTrue(conversation.submit("查一下近期需求"))
        assertEquals("READ_BY_STABLE_ID", reads.poll(5, TimeUnit.SECONDS))
        assertTrue(conversation.submit("@demo 查一下近期需求"))
        assertEquals("READ_BY_STABLE_ID", reads.poll(5, TimeUnit.SECONDS))
        assertEquals(before, testLibrary(dir).cards())
    }

    @Test fun streamedMarkdownPreservesWhitespaceThroughCompletionAndHistoryRestart() {
        val expected = "    leading = 1\n\n" +
            "## 测试目录\n\n" +
            "| 目录 | 数量 |\n| --- | ---: |\n| **知识库** | 37 |\n\n" +
            "**三处需要你决定**\n\n" +
            "1. 第一项  \n继续说明。\n\n" +
            "```python\ndef sample():\n    return \"a b\"\n\t# tab indentation\n```\r\n"
        val fragments = mapOf(
            "whole reply" to listOf(expected),
            "separate whitespace" to Regex("\\s+|\\S+").findAll(expected).map { it.value }.toList(),
            "one character per chunk" to expected.map(Char::toString)
        )
        for ((variant, chunks) in fragments) {
            val edge = "harness-loop-contract.md H08 [$variant]"
            val dir = temp.newFolder()
            val events = java.util.concurrent.ConcurrentLinkedQueue<NativeEvent>()
            val finished = java.util.concurrent.CountDownLatch(1)
            val gateway = object : ChatGateway {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                    chunks.forEach { onEvent(ChatStreamEvent.Content(it)) }
                    onEvent(ChatStreamEvent.Finished("stop"))
                    onEvent(ChatStreamEvent.Done)
                }
            }
            val conversation = open(dir, hasOrchestrator = false, engineOverride = ChatSession(gateway),
                events = { events.add(it); Unit })
            conversation.onWorkspaceDeliveryReady = { finished.countDown() }
            assertTrue("$edge: ordinary conversation submission", conversation.submit("展示测试目录。"))
            assertTrue("$edge: reply did not finish", finished.await(5, TimeUnit.SECONDS))
            val observed = events.toList()
            assertTrue("$edge: unexpected ChatError", observed.none { it is NativeEvent.ChatError })
            val began = observed.filterIsInstance<NativeEvent.ReplyBegin>().single()
            val originId = JSONArray(conversation.historyJson()).getJSONObject(0).getString("id")
            assertEquals("$edge: reply origin must be the persisted user message identity", originId, began.originMessageId)
            assertEquals("$edge: legacy begin wire still has two arguments", 2, began.arguments.size)
            assertEquals("$edge: streaming text differs from the model reply", expected,
                observed.filterIsInstance<NativeEvent.ChatToken>().joinToString("") { it.token })
            assertEquals("$edge: completion text differs from the model reply", listOf(expected),
                observed.filterIsInstance<NativeEvent.ChatDone>().map { it.full })
            assertEquals("$edge: persisted message differs from the model reply", expected,
                testLibrary(dir).messages().single { it.role == "assistant" }.content)
            conversation.reloadPersonalMessages()
            assertEquals("$edge: reloading changed Markdown whitespace", expected,
                JSONArray(conversation.historyJson()).getJSONObject(1).getString("content"))
            val reopened = JSONArray(open(dir).historyJson())
            assertEquals("$edge: reopening changed the message count", 2, reopened.length())
            assertEquals("$edge: reopening changed the assistant role", "assistant", reopened.getJSONObject(1).getString("role"))
            assertEquals("$edge: reopening changed Markdown whitespace", expected, reopened.getJSONObject(1).getString("content"))
        }
    }

    private fun captureReadCardRound(target: String): JSONObject {
        val dir = temp.newFolder()
        val library = testLibrary(dir)
        val cards = CardRepository(library, File(dir, ".cards-render"))
        val named = "会议纪要"
        val other = "采购记录"
        val question = "请阅读会议纪要，告诉我议程校验值，别改卡。"
        val body = "议程校验值 " + java.util.UUID.randomUUID()
        val privateBody = "其他卡校验值 " + java.util.UUID.randomUUID()
        cards.create(named, body)
        cards.create(other, privateBody)
        val before = library.cards()
        val beforeTrash = library.trashedCards()
        val callId = "read-" + java.util.UUID.randomUUID()
        val events = java.util.concurrent.ConcurrentLinkedQueue<JSONObject>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val gateway = object : ChatGateway {
            private var rounds = 0
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                events.add(JSONObject().put("kind", "request").put("turn", request.turnId)
                    .put("messages", JSONArray(request.messages.map { it.toJson() }))
                    .put("tools", JSONArray(request.tools.map { it.toJson() })))
                if (++rounds == 1) {
                    onEvent(ChatStreamEvent.ToolCallDelta(0, callId, "read_card",
                        JSONObject().put("card_ref", target).toString()))
                    onEvent(ChatStreamEvent.Finished("tool_calls"))
                } else {
                    val receipt = request.messages.lastOrNull { it.role == Role.TOOL }?.content
                    onEvent(ChatStreamEvent.Content("读卡结果：" + (receipt ?: "没有工具回执")))
                    onEvent(ChatStreamEvent.Finished("stop"))
                }
                onEvent(ChatStreamEvent.Done)
            }
        }
        val conversation = open(dir, hasOrchestrator = false, engineOverride = ChatSession(gateway),
            events = { event ->
                when (event) {
                    is NativeEvent.ToolStarted, is NativeEvent.ToolFinished, is NativeEvent.ChatToken,
                    is NativeEvent.ChatDone, is NativeEvent.ChatError -> events.add(JSONObject()
                        .put("kind", event.wire).put("args", JSONArray(event.arguments.toList())))
                    else -> Unit
                }
            })
        // Completion of the queued turn follows both UI display and the conversation history write.
        conversation.onWorkspaceDeliveryReady = { finished.countDown() }
        val submitted = conversation.submit(question)
        if (submitted) finished.await(5, TimeUnit.SECONDS)
        val reopened = testLibrary(dir)
        return JSONObject().put("target", target).put("named", named).put("other", other)
            .put("question", question).put("body", body).put("privateBody", privateBody).put("callId", callId)
            .put("submitted", submitted).put("events", JSONArray(events.toList()))
            .put("cardsUnchanged", before == reopened.cards()).put("trashUnchanged", beforeTrash == reopened.trashedCards())
            .put("history", JSONArray(open(dir).historyJson()))
    }

    @Test fun ordinaryPhoneTurnAndConsultationUseTheSelectedRoleAndPreferCompleteLocalSettings() {
        val profile = com.mindtravel.reduction.runtime.api.settings.RoleModelProfile("deepseek",mapOf("deepseek" to
            com.mindtravel.reduction.runtime.api.settings.ModelApi(model="shared")))
        val base = AppSettings(autoSpeak=false).let { it.copy(roleModels=it.roleModels.copy(assistant=profile,orchestrator=profile)) }
        val responses = LinkedBlockingQueue<String>()
        fun remote(cfg: AppSettings, model: com.mindtravel.reduction.runtime.model.PairedApiModel): ChatEngine? {
            check(model.model == "shared")
            val hostProfile = profile.copy(apis=mapOf("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi(
                "http://fixture.invalid/v1","shared","desktop-only")))
            val hostRoles = cfg.roleModels.copy(assistant=hostProfile,orchestrator=hostProfile)
            return com.mindtravel.reduction.runtime.chat.ChatSession(model.gateway { bytes, signal, _, emit ->
                val body = JSONObject(String(bytes,Charsets.UTF_8))
                check(!body.toString().contains("desktop-only") && !body.toString().contains("fixture.invalid"))
                val inference = body.getJSONObject("inference")
                val upstream = object : com.mindtravel.reduction.runtime.model.ChatGateway {
                    override fun stream(request: ChatRequest, onEvent: (com.mindtravel.reduction.runtime.api.model.ChatStreamEvent) -> Unit) {
                        check(request.apiKey == "desktop-only" && request.model == "shared")
                        onEvent(com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.Content("收到。"))
                        onEvent(com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.Finished("stop"))
                        onEvent(com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.Done)
                        responses.add(inference.getString("role"))
                    }
                }
                com.mindtravel.reduction.runtime.chat.protocol.HarnessProtocol.respond(inference,hostRoles,upstream,signal,emit).toString()
            },networkAttempts=1)
        }
        val chat = open(temp.newFolder(), configured=base, pairedApi=::remote, pairedAvailability={ JSONObject() },
            consult={ _, _, _ -> JSONObject().put("scope","fixture-scope") }) { _, _ -> error("unexpected local inference") }
        assertTrue(chat.submit("普通手机问题"))
        assertEquals("assistant",responses.poll(5,TimeUnit.SECONDS))
        assertTrue(chat.submit("@demo 主管问题"))
        assertEquals("orchestrator",responses.poll(5,TimeUnit.SECONDS))
        val localProfile = profile.copy(apis=mapOf("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi(
            baseUrl="http://localhost:9000/v1",model="shared",key="local-fixture")))
        val local = open(temp.newFolder(), configured=base.copy(roleModels=base.roleModels.copy(assistant=localProfile)),
            pairedApi={ _, _ -> error("complete local configuration requested a desktop route") }) { request, cb ->
            cb.onCompleted("本机。"); responses.add(request.apiKey)
        }
        assertTrue(local.submit("用本机"))
        assertEquals("local-fixture",responses.poll(5,TimeUnit.SECONDS))
        assertFalse(open(temp.newFolder(),configured=base).submit("未配对"))
    }

    @Test fun pairedDispatchRechecksTheSameRoleFactsUsedByTheSettingsPreview() {
        val profile = com.mindtravel.reduction.runtime.api.settings.RoleModelProfile("deepseek",mapOf("deepseek" to
            com.mindtravel.reduction.runtime.api.settings.ModelApi(model="shared")))
        val base = AppSettings(autoSpeak=false).let { it.copy(roleModels=it.roleModels.copy(assistant=profile)) }
        var facts: JSONObject? = JSONObject().put("roles",JSONObject().put("assistant",
            JSONObject().put("profile","deepseek").put("model","shared")))
        var gatewayCalls=0
        val replies=LinkedBlockingQueue<String>()
        val engine=object:ChatEngine {
            override fun run(request:ChatRequest,tools:ToolRegistry,callbacks:ChatCallbacks) {
                callbacks.onCompleted("已发送");replies.add("sent")
            }
        }
        val chat=open(temp.newFolder(),configured=base,pairedAvailability={ facts },
            pairedApi={ _,_ -> gatewayCalls++;engine })
        fun preview()=JSONObject(com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver.preview(
            "assistant",profile.toJson().toString(),facts)).getString("route")
        assertEquals("desktop",preview())
        assertTrue(chat.submit("匹配的角色"))
        assertEquals("sent",replies.poll(5,TimeUnit.SECONDS))
        val before=gatewayCalls
        facts=JSONObject().put("roles",JSONObject().put("assistant",JSONObject().put("profile","deepseek").put("model","other")))
        assertEquals("none",preview())
        assertFalse(chat.submit("电脑已更换模型"))
        facts=null
        assertEquals("none",preview())
        assertFalse(chat.submit("配对已撤销"))
        assertEquals(before,gatewayCalls)
        facts=JSONObject()
        assertEquals("check",preview())
        assertTrue(chat.submit("发送时核验目录"))
        assertEquals("sent",replies.poll(5,TimeUnit.SECONDS))
    }

    private fun voiceFiles(markdown: String = "# 原始附件\n第一版", image: String = "iVBORw0KGgo="): String =
        JSONArray().put(JSONObject().put("name","截图.png").put("mediaType","image/png").put("base64",image))
            .put(JSONObject().put("name","资料.md").put("mediaType","text/markdown").put("text",markdown)).toString()

    @Test fun confirmedSkillTurnKeepsThePictureAndCorrelatedReplyAndScopesTheInstructions() {
        val dir = temp.newFolder()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val replies = LinkedBlockingQueue<String>()
        fun client() = open(dir) { request, callbacks ->
            requests.add(request)
            callbacks.onCompleted("圈中是 7。")
        }
        val chat = client()
        val trace = "annotation-" + java.util.UUID.randomUUID()
        val instructions = "Only for this synthetic pen annotation."
        val skill = Conversation.TurnSkill(instructions, { true }) { replies.add(requireNotNull(it)) }
        val image = JSONArray().put(JSONObject().put("name","圈画.png").put("mediaType","image/png").put("base64","iVBORw0KGgo=")).toString()
        assertTrue(chat.submitVoice(trace,"圈中是什么？",image,skill))
        val request = requireNotNull(requests.poll(5,TimeUnit.SECONDS))
        assertTrue(request.messages.first().content!!.contains(instructions))
        assertEquals("圈中是什么？",request.messages.last().content?.lineSequence()?.first())
        assertEquals("iVBORw0KGgo=",request.messages.last().images.single().base64)
        assertEquals("圈中是 7。",replies.poll(5,TimeUnit.SECONDS))
        val restarted = client()
        val receipt = requireNotNull(restarted.savedSkillTurn(trace))
        assertEquals("圈中是 7。",receipt.answer)
        assertEquals(BlobHash.of(java.util.Base64.getDecoder().decode("iVBORw0KGgo=")).value,receipt.imageHash)
        assertTrue(restarted.submitVoice(trace,"圈中是什么？",image,skill))
        assertFalse(restarted.historyJson().contains(instructions))
        assertTrue(restarted.submit("普通问题"))
        val next = requireNotNull(requests.poll(5,TimeUnit.SECONDS))
        assertTrue(next.messages.none { it.content.orEmpty().contains(instructions) })
        assertTrue(next.messages.last().content!!.contains("普通问题"))
        assertTrue(requests.isEmpty())
    }

    @Test fun voiceSubmissionReceiptsCompareDecodedImagesAndMarkdownAcrossRestart() {
        val dir = temp.newFolder()
        val requests = LinkedBlockingQueue<ChatRequest>()
        fun client() = open(dir) { request, callbacks -> requests.add(request); callbacks.onCompleted("已收到。") }
        val first = client()
        val id = java.util.UUID.randomUUID().toString()
        assertTrue(first.submitVoice(id,"  核对附件。\n",voiceFiles()))
        assertTrue(requests.poll(5,TimeUnit.SECONDS) != null)
        // Base64 padding and surrounding typed whitespace do not change the submitted content.
        assertTrue(first.submitVoice(id,"核对附件。",voiceFiles(image="iVBORw0KGgo")))
        val restarted = client()
        assertTrue(restarted.submitVoice(id,"核对附件。",voiceFiles()))
        assertFalse(restarted.submitVoice(id,"核对附件。",voiceFiles(markdown="# 原始附件\n同名第二版")))
        assertFalse(restarted.submitVoice(id,"核对附件。",voiceFiles(image="iVBORw0KGgs=")))
        assertFalse(restarted.submitVoice(id,"另一段正文",voiceFiles()))
        val reverse = JSONArray(voiceFiles()).let { JSONArray().put(it.get(1)).put(it.get(0)).toString() }
        assertFalse(restarted.submitVoice(id,"核对附件。",reverse))
        assertTrue(requests.poll(200,TimeUnit.MILLISECONDS) == null)
        val message = testLibrary(dir).messages().single { it.role == "user" }
        assertTrue(message.id.value.startsWith("voice-"))
        assertEquals(listOf("截图.png","资料.md"),message.attachments.map { it.filename })
        val markdown = message.attachments.single { it.mediaType == "text/markdown" }
        assertEquals("# 原始附件\n第一版",testLibrary(dir).openOriginal(markdown.id).bufferedReader().use { it.readText() })
        assertFalse(PersonalWire.encode(testLibrary(dir).snapshot()).toString().contains("history.voice.receipt"))
    }

    @Test fun concurrentVoiceSubmissionsHaveOnePersistedMessageAndOneDispatch() {
        val dir = temp.newFolder()
        val dispatches = java.util.concurrent.atomic.AtomicInteger()
        val requests = LinkedBlockingQueue<ChatRequest>()
        fun client() = open(dir) { request, callbacks -> dispatches.incrementAndGet(); requests.add(request); callbacks.onCompleted("已收到。") }
        val clients = listOf(client(),client())
        val gate = java.util.concurrent.CyclicBarrier(2)
        val workers = java.util.concurrent.Executors.newFixedThreadPool(2)
        val id = java.util.UUID.randomUUID().toString()
        try {
            val accepted = clients.map { chat -> workers.submit<Boolean> {
                gate.await(5,TimeUnit.SECONDS)
                chat.submitVoice(id,"同一段录音",voiceFiles())
            } }.map { it.get(10,TimeUnit.SECONDS) }
            assertEquals(listOf(true,true),accepted)
            assertTrue(requests.poll(5,TimeUnit.SECONDS) != null)
            assertEquals(1,dispatches.get())
            assertEquals(1,testLibrary(dir).messages().count { it.role == "user" })
            assertTrue(client().submitVoice(id,"同一段录音",voiceFiles()))
            assertTrue(requests.poll(200,TimeUnit.MILLISECONDS) == null)
            assertEquals(1,dispatches.get())
        } finally { workers.shutdownNow() }
    }

    @Test fun voiceMessageAndReceiptRollBackTogetherBeforeCommit() {
        val dir = temp.newFolder()
        val underlying = com.mindtravel.reduction.data.storage.JdbcLedger(File(dir,"personal.sqlite3"))
        val failCommit = java.util.concurrent.atomic.AtomicBoolean(false)
        val connection = object : com.mindtravel.reduction.runtime.api.storage.LedgerConnection {
            override fun <T> transaction(work: (com.mindtravel.reduction.runtime.api.storage.LedgerSql) -> T): T = underlying.transaction { sql ->
                var receiptWritten = false
                val value = work(object : com.mindtravel.reduction.runtime.api.storage.LedgerSql {
                    override fun execute(statement: String, vararg values: String) {
                        sql.execute(statement,*values)
                        if (statement.startsWith("INSERT INTO content_parts") && values.getOrNull(0) == "device" &&
                            values.getOrNull(1)?.startsWith("history.voice.receipt.") == true) receiptWritten = true
                    }
                    override fun scan(statement: String, vararg values: String, visit: (List<String>) -> Unit) = sql.scan(statement,*values,visit=visit)
                })
                if (receiptWritten && failCommit.compareAndSet(true,false)) error("simulated loss before voice transaction commit")
                value
            }
        }
        val store = PersonalStore(connection)
        val history = HistoryRepository(store,File(dir,"conversation.context"))
        val dispatches = java.util.concurrent.atomic.AtomicInteger()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val chat = open(dir,history=history) { request, callbacks -> dispatches.incrementAndGet(); requests.add(request); callbacks.onCompleted("已收到。") }
        val id = java.util.UUID.randomUUID().toString()
        failCommit.set(true)
        assertFalse(chat.submitVoice(id,"提交失败后重试",voiceFiles()))
        assertEquals(0,dispatches.get())
        assertTrue(store.messages().isEmpty())
        assertTrue(chat.submitVoice(id,"提交失败后重试",voiceFiles()))
        assertTrue(requests.poll(5,TimeUnit.SECONDS) != null)
        assertEquals(1,dispatches.get())
        assertEquals(1,store.messages().count { it.role == "user" })
        val reopened = open(dir) { request, callbacks -> requests.add(request); callbacks.onCompleted("重复请求") }
        assertTrue(reopened.submitVoice(id,"提交失败后重试",voiceFiles()))
        assertTrue(requests.poll(200,TimeUnit.MILLISECONDS) == null)
    }

    @Test fun clearingHistoryRetainsVoiceTombstonesAndRejectsStaleWriters() {
        val dir = temp.newFolder()
        val dispatches = java.util.concurrent.atomic.AtomicInteger()
        val requests = LinkedBlockingQueue<ChatRequest>()
        fun client() = open(dir) { request, callbacks -> dispatches.incrementAndGet(); requests.add(request); callbacks.onCompleted("已收到。") }
        val chat = client()
        val accepted = java.util.UUID.randomUUID().toString()
        assertTrue(chat.submitVoice(accepted,"清空前录音",voiceFiles()))
        assertTrue(requests.poll(5,TimeUnit.SECONDS) != null)
        val stale = client()
        assertTrue(chat.clear())
        assertFalse(chat.submitVoice(accepted,"清空前录音",voiceFiles()))
        assertFalse(client().submitVoice(accepted,"清空前录音",voiceFiles()))
        val delayed = java.util.UUID.randomUUID().toString()
        assertFalse(stale.submitVoice(delayed,"旧窗口的迟到录音",voiceFiles()))
        assertFalse(client().submitVoice(delayed,"旧窗口的迟到录音",voiceFiles()))
        assertTrue(testLibrary(dir).messages().isEmpty())
        assertTrue(requests.poll(200,TimeUnit.MILLISECONDS) == null)
        assertEquals(1,dispatches.get())
        assertTrue(client().submitVoice(java.util.UUID.randomUUID().toString(),"清空后新录音",voiceFiles()))
        assertTrue(requests.poll(5,TimeUnit.SECONDS) != null)
        assertEquals(2,dispatches.get())
        assertEquals(1,testLibrary(dir).messages().count { it.role == "user" })
    }

    @Test fun installationBusyStateCoversAcceptedAndQueuedConversationRequests() {
        val requests = LinkedBlockingQueue<String>()
        val first = java.util.concurrent.CountDownLatch(1)
        val second = java.util.concurrent.CountDownLatch(1)
        val finished = java.util.concurrent.CountDownLatch(2)
        val conversation = open(temp.newFolder()) { request, callbacks ->
            val text = request.messages.last().content!!
            requests.add(text)
            check((if (text == "first") first else second).await(5, TimeUnit.SECONDS))
            callbacks.onCompleted("stored " + text)
        }
        conversation.onWorkspaceDeliveryReady = { finished.countDown() }
        try {
            assertFalse(conversation.isBusy())
            assertTrue(conversation.submit("first"))
            assertEquals("first", requests.poll(5, TimeUnit.SECONDS))
            assertTrue(conversation.submit("second"))
            assertTrue(conversation.isBusy())
            first.countDown()
            assertEquals("second", requests.poll(5, TimeUnit.SECONDS))
            assertTrue("A queued turn must continue blocking installation", conversation.isBusy())
            second.countDown()
            assertTrue(finished.await(5, TimeUnit.SECONDS))
            assertFalse(conversation.isBusy())
            assertTrue(conversation.historyJson().contains("stored second"))
        } finally { first.countDown(); second.countDown(); conversation.interrupt() }
    }

    @Test fun generatedReplyThatCannotBeSavedDoesNotAnnounceBusinessOrUiSuccess() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            val repository = HistoryRepository(testLibrary(dir), File(dir, "context")) { log }
            val completed = java.util.concurrent.CountDownLatch(1)
            val wires = java.util.Collections.synchronizedList(mutableListOf<String>())
            val conversation = open(dir, history = repository, events = { wires.add(it.wire) }) { _, callbacks ->
                blockPersonalWrites(dir, "content_parts").use { callbacks.onCompleted("必须保留这段生成结果的失败证据") }
                completed.countDown()
            }
            assertTrue(conversation.submit("在结果保存时注入失败"))
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            val history = JSONArray(conversation.historyJson())
            assertEquals(1, history.length())
            assertFalse(wires.contains("onChatDone"))
            assertTrue(wires.contains("onChatError"))
            val trace = log.readTrace(history.getJSONObject(0).getString("id"))
            val names = (0 until trace.length()).map { trace.getJSONObject(it).getString("eventType") }
            assertTrue(names.contains("conversation.reply.failed"))
            assertTrue(names.contains("chat.failed"))
            assertFalse(names.contains("chat.completed"))
            assertFalse(names.contains("conversation.reply.persisted"))
        }
    }

    @Test fun headlessRestartResumesWithANewLocalParentAndRetainsTheOldCausalLink() {
        val dir = temp.newFolder()
        val folder = File(dir, "diagnostics")
        var originalSpan = ""
        var originalProcess = ""
        val failed = java.util.concurrent.CountDownLatch(1)
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(folder).use { log ->
            val history = HistoryRepository(testLibrary(dir), File(dir, "context")) { log }
            val conversation = open(dir, history = history, events = { if (it.wire == "onChatError") failed.countDown() }) { _, _ ->
                throw NetworkException("model unavailable before dispatch")
            }
            assertTrue(conversation.submit(handoff, answer, emptyList(), trace = "resume-turn", deliveryId = "answer-resume", privateRouting = true))
            assertTrue(failed.await(5, TimeUnit.SECONDS))
            val failureRows = log.readTrace("answer-resume")
            val failureRow = (0 until failureRows.length()).map(failureRows::getJSONObject).single { it.getString("eventType") == "chat.exception" }
            val failureData = JSONObject(log.readEvidence(failureRow.getJSONObject("dataRef")).toString(Charsets.UTF_8))
            assertEquals("model unavailable before dispatch", failureData.getJSONArray("exception").getJSONObject(0).getString("message"))
            val first = log.readTrace("answer-resume").getJSONObject(0)
            originalSpan = first.getString("spanId")
            originalProcess = first.getString("processInstanceId")
        }
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(folder).use { log ->
            val history = HistoryRepository(testLibrary(dir), File(dir, "context")) { log }
            val completed = java.util.concurrent.CountDownLatch(1)
            val conversation = open(dir, history = history) { _, callbacks -> callbacks.onCompleted("恢复完成"); completed.countDown() }
            conversation.resumePendingTaskAnswers()
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            val rows = log.readTrace("answer-resume")
            val events = (0 until rows.length()).map(rows::getJSONObject)
            val resumed = events.single { it.getString("eventType") == "conversation.resumed" }
            assertTrue(resumed.isNull("parentSpanId"))
            assertFalse(originalSpan == resumed.getString("spanId"))
            assertFalse(originalProcess == resumed.getString("processInstanceId"))
            assertTrue((0 until resumed.getJSONArray("links").length()).any {
                val link = resumed.getJSONArray("links").getJSONObject(it)
                link.optString("relation") == "resumed_from" && link.optString("spanId") == originalSpan
            })
            val report = log.verifyTrace("answer-resume", history::diagnosticEvidence)
            val gaps = report.getJSONArray("gaps")
            assertFalse((0 until gaps.length()).any { gaps.getJSONObject(it).optString("code") in setOf("cross_process_parent", "parent_missing") })
            assertTrue(conversation.historyJson().contains("恢复完成"))
        }
    }

    @Test fun anExplicitHistoryClearClosesLateNotificationUsingAnIndependentCutoffReceipt() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            val history = HistoryRepository(testLibrary(dir), File(dir, "context")) { log }
            val completed = java.util.concurrent.CountDownLatch(1)
            val conversation = open(dir, history = history) { _, callbacks -> callbacks.onCompleted("先前答复"); completed.countDown() }
            assertTrue(conversation.submit("稍后通知我"))
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            val origin = JSONArray(conversation.historyJson()).getJSONObject(0)
            assertTrue(conversation.clear())
            assertTrue(conversation.acceptWorkspaceDelivery("late-delivery",origin.getString("id"),origin.getLong("at"),"迟到结果",
                targetSource = "desktop", recipientSource = "desktop"))
            assertEquals(0, JSONArray(conversation.historyJson()).length())
            val rows = log.readTrace(origin.getString("id"))
            val closures = (0 until rows.length()).map(rows::getJSONObject).filter { it.getString("eventType") == "notification.closed" }
            val closure = closures.single()
            val request = JSONObject().put("eventType",closure.getString("eventType")).put("eventId",closure.getString("eventId"))
                .put("businessRefs",closure.getJSONObject("businessRefs")).put("dataRef",closure.getJSONObject("dataRef"))
                .put("record",closure).put("data",JSONObject(log.readEvidence(closure.getJSONObject("dataRef")).toString(Charsets.UTF_8)))
            assertTrue(history.diagnosticEvidence(request).getBoolean("verified"))
            assertTrue(conversation.acceptWorkspaceDelivery("late-delivery",origin.getString("id"),origin.getLong("at"),"迟到结果",
                targetSource = "desktop", recipientSource = "desktop"))
            assertEquals(closures.size, (0 until log.readTrace(origin.getString("id")).length()).count {
                log.readTrace(origin.getString("id")).getJSONObject(it).getString("eventType") == "notification.closed"
            })
            val forged = JSONObject(request.toString())
            forged.getJSONObject("record").getJSONObject("businessRefs").put("recipientSource", "phone/another")
            assertFalse(history.diagnosticEvidence(forged).getBoolean("verified"))
        }
    }

    @Test fun renderedReceiptMustMatchThePersistedAssistantMessageAndVisiblePage() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            val repository = HistoryRepository(testLibrary(dir), File(dir, "context")) { log }
            val completed = java.util.concurrent.CountDownLatch(1)
            val conversation = open(dir, history = repository) { _, callbacks ->
                callbacks.onCompleted("已持久保存的答复"); completed.countDown()
            }
            assertTrue(conversation.chatPageState(JSONObject().put("pageInstanceId", "page-a").put("visible", true).put("subscribed", true).toString()))
            assertTrue(conversation.submit("检查实际页面回执"))
            assertTrue(completed.await(5, TimeUnit.SECONDS))
            val rows = JSONArray(conversation.historyJson())
            val reply = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("role") == "assistant" }
            val identity = JSONObject(reply.getJSONObject("diagnostic").toString())
                .put("messageId", reply.getString("id")).put("pageInstanceId", "page-a")
            assertFalse(conversation.acknowledgeChatRender(JSONObject(identity.toString()).put("contentDigest", "0".repeat(64)).toString()))
            assertFalse(conversation.acknowledgeChatRender(JSONObject(identity.toString()).put("pageInstanceId", "unknown-page").toString()))
            assertTrue(conversation.acknowledgeChatRender(identity.toString()))
            val trace = log.readTrace(identity.getString("originMessageId"))
            assertEquals(1, (0 until trace.length()).count { trace.getJSONObject(it).getString("eventType") == "conversation.rendered" })
            assertTrue(conversation.chatPageState(JSONObject().put("pageInstanceId", "page-a").put("visible", false).put("subscribed", true).toString()))
            assertFalse(conversation.acknowledgeChatRender(identity.toString()))
        }
    }

    @Test fun orchestratorDeliveryRenderReceiptMatchesThePersistedResult() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            val (conversation, delivery) = prepareOrchestratorRenderDelivery(dir, log)
            val receipt = orchestratorRenderReceipt(delivery, "orchestrator-visible-page")
            setRenderPage(conversation, "orchestrator-visible-page", visible = true)
            assertTrue("docs/logging/diagnostics/README.md DL02: an exact visible Orchestrator result must be acknowledged",
                conversation.acknowledgeChatRender(receipt.toString()))
            val recorded = renderedObservations(log, receipt.getString("originMessageId")).single()
            assertEquals(delivery.getString("id"), recorded.getString("messageId"))
            assertEquals(receipt.getString("contentDigest"), recorded.getString("contentDigest"))
            assertEquals("orchestrator-visible-page", recorded.getString("pageInstanceId"))
            assertEquals("foreground_dom_committed", recorded.getString("observation"))
            assertEquals(delivery.getString("content"), conversation.displayedWorkspaceResult("render-notice"))
        }
    }

    @Test fun orchestratorDeliveryRenderReceiptRejectsChangedFactsAndUnobservingPages() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            val (conversation, delivery) = prepareOrchestratorRenderDelivery(dir, log)
            val receipt = orchestratorRenderReceipt(delivery, "orchestrator-visible-page")
            setRenderPage(conversation, "orchestrator-visible-page", visible = true)
            for ((field, wrong) in listOf("contentDigest" to "0".repeat(64),
                    "originMessageId" to "another-origin", "conversationId" to "another-conversation",
                    "messageId" to "workspace-result-missing", "pageInstanceId" to "unknown-page")) {
                assertFalse("docs/logging/diagnostics/README.md DL02: Orchestrator render must reject changed $field",
                    conversation.acknowledgeChatRender(JSONObject(receipt.toString()).put(field, wrong).toString()))
            }
            setRenderPage(conversation, "orchestrator-visible-page", visible = false)
            assertFalse("A hidden page cannot acknowledge a Orchestrator result", conversation.acknowledgeChatRender(receipt.toString()))
            setRenderPage(conversation, "orchestrator-visible-page", visible = true, subscribed = false)
            assertFalse("An unsubscribed page cannot acknowledge a Orchestrator result", conversation.acknowledgeChatRender(receipt.toString()))
            assertTrue("Rejected Orchestrator observations must not append conversation.rendered",
                renderedObservations(log, receipt.getString("originMessageId")).isEmpty())
            assertEquals(delivery.getString("content"), conversation.displayedWorkspaceResult("render-notice"))
        }
    }

    @Test fun orchestratorDeliveryRenderReceiptSurvivesReopenAndRequiresTheNewPage() {
        val dir = temp.newFolder()
        val diagnostics = File(dir, "diagnostics")
        val delivered = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(diagnostics).use { log ->
            val (conversation, delivery) = prepareOrchestratorRenderDelivery(dir, log)
            setRenderPage(conversation, "closed-page", visible = true)
            delivery
        }
        // Reopen both the business reader and the recorder without replaying the delivery.
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(diagnostics).use { log ->
            val repository = HistoryRepository(testLibrary(dir), File(dir, "context")) { log }
            val reopened = open(dir, history = repository)
            val rows = JSONArray(reopened.historyJson())
            val actual = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == delivered.getString("id") }
            assertEquals(delivered.getString("content"), actual.getString("content"))
            for (field in listOf("conversationId", "originMessageId", "contentDigest"))
                assertEquals(delivered.getJSONObject("diagnostic").getString(field), actual.getJSONObject("diagnostic").getString(field))
            assertFalse("A restarted host must not reuse a closed page subscription",
                reopened.acknowledgeChatRender(orchestratorRenderReceipt(delivered, "closed-page").toString()))
            setRenderPage(reopened, "reopened-page", visible = true)
            val receipt = orchestratorRenderReceipt(actual, "reopened-page")
            assertTrue("docs/logging/diagnostics/README.md DL02: the restored Orchestrator result must accept the new visible page",
                reopened.acknowledgeChatRender(receipt.toString()))
            val recorded = renderedObservations(log, receipt.getString("originMessageId")).single()
            assertEquals(actual.getString("id"), recorded.getString("messageId"))
            assertEquals("reopened-page", recorded.getString("pageInstanceId"))
            assertTrue(reopened.clear())
            assertFalse("A result removed by clear must no longer accept a render receipt",
                reopened.acknowledgeChatRender(receipt.toString()))
            assertEquals(1, renderedObservations(log, receipt.getString("originMessageId")).size)
        }
    }

    private fun prepareOrchestratorRenderDelivery(dir: File, log: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog): Pair<Conversation, JSONObject> {
        seed(dir, JSONArray().put(line("render-origin", "请核对资料并交付结果")))
        val repository = HistoryRepository(testLibrary(dir), File(dir, "context")) { log }
        val conversation = open(dir, history = repository)
        assertTrue(conversation.acceptWorkspaceDelivery("render-notice", "render-origin", 1, "主管已核对原件。", "采用这份结果吗？",
            targetSource = "desktop", recipientSource = "desktop"))
        val rows = JSONArray(conversation.historyJson())
        val delivery = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == "workspace-result-render-notice" }
        assertEquals("主管已核对原件。\n\n采用这份结果吗？", delivery.getString("content"))
        assertTrue("The displayed Orchestrator result must carry its persisted diagnostic identity", delivery.has("diagnostic"))
        assertTrue("This fixture must exercise Orchestrator storage, not an ordinary message row",
            testLibrary(dir).messages().none { it.id.value == delivery.getString("id") })
        return conversation to delivery
    }

    private fun orchestratorRenderReceipt(delivery: JSONObject, page: String): JSONObject =
        JSONObject(delivery.getJSONObject("diagnostic").toString()).put("messageId", delivery.getString("id")).put("pageInstanceId", page)

    private fun setRenderPage(conversation: Conversation, page: String, visible: Boolean, subscribed: Boolean = true) {
        assertTrue(conversation.chatPageState(JSONObject().put("pageInstanceId", page).put("visible", visible)
            .put("subscribed", subscribed).toString()))
    }

    private fun renderedObservations(log: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog, origin: String): List<JSONObject> {
        val trace = log.readTrace(origin)
        return (0 until trace.length()).map(trace::getJSONObject).filter { it.getString("eventType") == "conversation.rendered" }
            .map { JSONObject(log.readEvidence(it.getJSONObject("dataRef")).toString(Charsets.UTF_8)) }
    }

    @Test fun draftOutboxAcknowledgementSurvivesPageReloadAndRejectsChangedFacts() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            fun page(id: String): Conversation = open(dir, history = HistoryRepository(testLibrary(dir), File(dir, "context")) { log })
                .also { assertTrue(it.chatPageState(JSONObject().put("pageInstanceId", id).put("visible", true).put("subscribed", true).toString())) }
            val first = page("first-page")
            val fact = JSONObject().put("eventId", "draft-fixture-1").put("atUtc", "2026-11-28T00:00:00Z")
                .put("pageInstanceId", "first-page").put("observerPageInstanceId", "first-page")
                .put("draftId", "draft-fixture").put("revision", "revision-1").put("event", "saved")
                .put("source", "local_save").put("sha256", "a".repeat(64)).put("length", 12)
                .put("persisted", true).put("digestScope", "business_payload")
            assertTrue(first.recordChatDraft(fact.toString()))
            assertFalse(first.recordChatDraft(JSONObject(fact.toString()).put("content", "Draft body must not enter the diagnostic metadata channel").toString()))
            val rows = log.readTrace("draft-draft-fixture-1")
            assertEquals(listOf("trace.started", "draft.saved", "trace.finished"),
                (0 until rows.length()).map { rows.getJSONObject(it).getString("eventType") })
            val reopened = page("next-page")
            fact.put("observerPageInstanceId", "next-page")
            assertTrue(reopened.recordChatDraft(fact.toString()))
            assertEquals(3, log.readTrace("draft-draft-fixture-1").length())
            fact.put("sha256", "b".repeat(64))
            assertFalse(reopened.recordChatDraft(fact.toString()))
            assertEquals(3, log.readTrace("draft-draft-fixture-1").length())
        }
    }

    @Test fun contractReplyPersistsSeparateSpeechWithAutoSpeakDisabledAndReopensIntoRecentContext() {
        val dir = temp.newFolder()
        val body = "## 合同正文\r\n\r\n第一条：完整依据留在正文。  \r\n第二条：金额为 42。\r\n"
        val spoken = "口播独有校验词：请确认合同金额。"
        val (_, saved) = completedSpeechContract(dir, body, spoken)
        assertEquals(body, saved.getString("content"))
        assertEquals(spoken, saved.getString("speech"))
        val stored = testLibrary(dir).messages().single { it.role == "assistant" }
        assertEquals(body, stored.content)
        assertEquals(spoken, testLibrary(dir).transaction { meta("history.speech." + stored.id.value) })

        val requests = LinkedBlockingQueue<ChatRequest>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val reopened = open(dir) { request, callbacks ->
            requests.add(request)
            callbacks.onCompleted("【口播】继续核对。 【正文】已收到后续问题。")
        }
        reopened.onWorkspaceDeliveryReady = { finished.countDown() }
        val restored = JSONArray(reopened.historyJson()).getJSONObject(1)
        assertEquals(body, restored.getString("content"))
        assertEquals(spoken, restored.getString("speech"))
        assertTrue(reopened.submit("继续核对第二条。"))
        val request = requireNotNull(requests.poll(5, TimeUnit.SECONDS))
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(body), request.messages.filter { it.role == Role.ASSISTANT }.map { it.content })
        assertTrue("Speech is local playback metadata, not a recent model message",
            request.messages.filter { it.role != Role.SYSTEM }.none { it.content.orEmpty().contains(spoken) })
    }

    @Test fun contractReplyPreservesLeadingMarkdownIndentationAndCrlfThroughStorage() {
        val dir = temp.newFolder()
        val body = "    leading = 1\r\n\r\n\t# tab indentation\r\n\r\n" +
            "| 条款 | 金额 |\r\n| --- | ---: |\r\n| 第一条 | 42 |\r\n\r\n末尾保留双空格。  \r\n"
        val (_, saved) = completedSpeechContract(dir, body, "只需确认金额。")
        assertEquals("The contract marker must not consume Markdown indentation", body, saved.getString("content"))
        assertEquals(body, testLibrary(dir).messages().single { it.role == "assistant" }.content)
        assertEquals(body, JSONArray(open(dir).historyJson()).getJSONObject(1).getString("content"))
    }

    @Test fun speechDoesNotChangeContextBudgetMessagesTokensOrReusablePrefix() {
        val body = "正文保留全部条款。\r\n    amount = 42\r\n"
        val history = listOf(ContextLine("question", Role.USER, "核对合同。", 1),
            ContextLine("answer", Role.ASSISTANT, body, 2), ContextLine("followup", Role.USER, "继续。", 3))
        val spoken = "只供朗读的独有内容。".repeat(1000)
        val withSpeech = history.map { if (it.id == "answer") it.copy(speech = spoken) else it }
        val budget = ContextBudget()
        fun choose(lines: List<ContextLine>, previous: ContextBudget.Snapshot? = null) =
            budget.choose(previous, "固定指令", lines, "deepseek-flash", "fixture", emptyList(), {})
        val plain = choose(history)
        val annotated = choose(withSpeech)
        assertEquals(plain.messages, annotated.messages)
        assertEquals(body, annotated.messages.single { it.role == Role.ASSISTANT }.content)
        assertArrayEquals(plain.snapshot.tokens, annotated.snapshot.tokens)
        assertEquals(plain.growing, annotated.growing)
        assertEquals(plain.recent, annotated.recent)
        val plainReuse = choose(history, plain.snapshot)
        val speechReuse = choose(withSpeech, plain.snapshot)
        assertEquals(plainReuse.growing, speechReuse.growing)
        assertEquals(plainReuse.recent, speechReuse.recent)
        assertArrayEquals(plainReuse.snapshot.tokens, speechReuse.snapshot.tokens)
    }

    @Test fun clearingHistoryRemovesItsSpeechMetadataBeforeReopening() {
        val dir = temp.newFolder()
        val (conversation, saved) = completedSpeechContract(dir, "正文。", "曾经的口播原件。")
        val key = "history.speech." + saved.getString("id")
        assertEquals("曾经的口播原件。", testLibrary(dir).transaction { meta(key) })
        assertTrue(conversation.clear())
        assertNull("An explicit history clear must remove the associated local speech", testLibrary(dir).transaction { meta(key) })
        assertEquals(0, JSONArray(open(dir).historyJson()).length())
        assertNull(testLibrary(dir).transaction { meta(key) })
    }

    @Test fun explicitEmptySpeechSurvivesRepositoryReopenAndDiffersFromLegacyMissingSpeech() {
        val dir = temp.newFolder()
        val repository = HistoryRepository(testLibrary(dir), File(dir, "context")) { null }
        val writer = repository.load {}
        val entries = listOf(HistoryRepository.Entry("legacy", "assistant", "旧消息正文。", 1),
            HistoryRepository.Entry("silent", "assistant", "明确没有口播的正文。", 2, speech = ""))
        assertEquals(HistoryRepository.SaveResult.SAVED,
            writer.save(HistoryRepository.Snapshot(entries, 0, emptySet()), false))
        val restored = JSONArray(open(dir).historyJson())
        assertFalse("A legacy message has no speech field", restored.getJSONObject(0).has("speech"))
        assertTrue("An explicit empty speech is a no-playback decision, not a legacy fallback",
            restored.getJSONObject(1).has("speech"))
        assertEquals("", restored.getJSONObject(1).getString("speech"))
        assertEquals("", testLibrary(dir).transaction { meta("history.speech.silent") })
    }

    @Test fun contractWithEmptySpeechPersistsAnExplicitNoPlaybackDecision() {
        val dir = temp.newFolder()
        val (_, saved) = completedSpeechContract(dir, "没有口播但完整保留的正文。", "")
        assertTrue("A valid empty speech field must not become an absent legacy field", saved.has("speech"))
        assertEquals("", saved.getString("speech"))
        val reopened = JSONArray(open(dir).historyJson()).getJSONObject(1)
        assertTrue(reopened.has("speech"))
        assertEquals("", reopened.getString("speech"))
    }

    @Test fun displayedReplyDigestAndRenderReceiptDependOnlyOnBodyNotSpeech() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            val body = "## 实际显示的正文\r\n\r\n金额：42。\r\n"
            val (conversation, saved) = completedSpeechContract(dir, body, "第一版口播。", log)
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(body.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }
            assertEquals(digest, saved.getJSONObject("diagnostic").getString("contentDigest"))
            testLibrary(dir).transaction { setMeta("history.speech." + saved.getString("id"), "另一版口播，正文没有变化。") }
            conversation.reloadPersonalMessages()
            val reloaded = JSONArray(conversation.historyJson()).getJSONObject(1)
            assertEquals("另一版口播，正文没有变化。", reloaded.getString("speech"))
            assertEquals(body, reloaded.getString("content"))
            assertEquals(digest, reloaded.getJSONObject("diagnostic").getString("contentDigest"))
            setRenderPage(conversation, "speech-digest-page", visible = true)
            assertTrue(conversation.acknowledgeChatRender(orchestratorRenderReceipt(reloaded, "speech-digest-page").toString()))
            val reopened = open(dir, history = HistoryRepository(testLibrary(dir), File(dir, "context")) { log })
            assertEquals(digest, JSONArray(reopened.historyJson()).getJSONObject(1).getJSONObject("diagnostic").getString("contentDigest"))
        }
    }

    private fun completedSpeechContract(dir: File, body: String, spoken: String,
        log: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = null): Pair<Conversation, JSONObject> {
        val observed = java.util.concurrent.ConcurrentLinkedQueue<NativeEvent>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val gateway = object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) {
                onEvent(ChatStreamEvent.Content("【口播】" + spoken + "【正文】" + body))
                onEvent(ChatStreamEvent.Finished("stop"))
                onEvent(ChatStreamEvent.Done)
            }
        }
        val conversation = open(dir, history = HistoryRepository(testLibrary(dir), File(dir, "context")) { log },
            hasOrchestrator = false, engineOverride = ChatSession(gateway), events = { observed.add(it); Unit })
        conversation.onWorkspaceDeliveryReady = { finished.countDown() }
        assertTrue(conversation.submit("请展示完整合同。"))
        assertTrue("The synthetic contract reply must finish", finished.await(5, TimeUnit.SECONDS))
        assertTrue(observed.none { it is NativeEvent.ChatError })
        assertTrue("autoSpeak=false must not synthesize or start playback", observed.none { it is NativeEvent.TtsStart || it is NativeEvent.TtsError })
        val rows = JSONArray(conversation.historyJson())
        val saved = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("role") == "assistant" }
        assertEquals(listOf(saved.getString("content")), observed.filterIsInstance<NativeEvent.ChatDone>().map { it.full })
        return conversation to saved
    }

    @Test fun originalImageFilesSurviveAggregateInlineLimitsInRecentAndOrchestratorRequests() {
        val dir = temp.newFolder()
        val originals = (0..2).map { index -> ByteArray(3 * 1024 * 1024) { index.toByte() } }
        val files = JSONArray(originals.mapIndexed { index, bytes -> JSONObject().put("name","image-$index.png")
            .put("mediaType","image/png").put("base64",java.util.Base64.getEncoder().encodeToString(bytes)) })
        val requests = LinkedBlockingQueue<ChatRequest>()
        val finished = LinkedBlockingQueue<Unit>()
        val settings = AppSettings(autoSpeak=false).let { cfg -> cfg.copy(roleModels=cfg.roleModels.copy(
            assistant=cfg.roleModels.assistant.copy(plugin="deepseek",apis=cfg.roleModels.assistant.apis+
                ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi("https://fixture.invalid/v1","fixture-model","fixture-key"))),
            orchestrator=cfg.roleModels.orchestrator.copy(plugin="deepseek",apis=cfg.roleModels.orchestrator.apis+
                ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi("https://fixture.invalid/v1","fixture-model","fixture-key"))))) }
        val conversation = open(dir,configured=settings,hasOrchestrator=false,
            consult={ _,_,_ -> JSONObject().put("scope","inline-image-workspace") }) { request, callbacks ->
            requests.add(request); callbacks.onCompleted("原件已保存。")
        }
        conversation.onWorkspaceDeliveryReady = { finished.offer(Unit) }
        fun sent(text: String, payload: JSONArray): ChatRequest {
            assertTrue(conversation.submitWithPictures(text,payload.toString()))
            val request = requireNotNull(requests.poll(10,TimeUnit.SECONDS))
            assertTrue(finished.poll(10,TimeUnit.SECONDS) != null)
            assertTrue(request.messages.flatMap { it.images }.sumOf { it.base64.length } <=
                com.mindtravel.reduction.plugin.standard.chat.context.InlineImageBudget.MAX_BASE64_CHARS)
            assertTrue(request.messages.last().content!!.contains("附件清单"))
            return request
        }
        val first = sent("核对三份图片原件",files)
        assertEquals(1,first.messages.flatMap { it.images }.size)
        val next = sent("再看这份图片",JSONArray().put(files.getJSONObject(0)))
        assertEquals(1,next.messages.flatMap { it.images }.size)
        assertTrue(next.messages.filter { it.role == Role.USER }.first().images.isEmpty())
        val consult = sent("@demo 核对全部原件",files)
        assertEquals(1,consult.messages.flatMap { it.images }.size)
        val saved = testLibrary(dir).messages().filter { it.role == "user" }.sortedBy { it.at }
        assertEquals(listOf(3,1,3),saved.map { it.attachments.size })
        for (message in saved) for (attachment in message.attachments) {
            val index = attachment.filename.removePrefix("image-").removeSuffix(".png").toInt()
            assertArrayEquals(originals[index],testLibrary(dir).openOriginal(attachment.id).use { it.readBytes() })
        }
    }

    @Test fun smallHistoricalPicturesKeepTheExistingRecentGroupLimitAndAllOriginals() {
        val dir = temp.newFolder()
        val requests = LinkedBlockingQueue<ChatRequest>()
        val finished = LinkedBlockingQueue<Unit>()
        val conversation = open(dir) { request, callbacks ->
            requests.add(request); callbacks.onCompleted("已收到图片。")
        }
        conversation.onWorkspaceDeliveryReady = { finished.offer(Unit) }
        for (turn in 1..2) {
            val payload = JSONArray((0..2).map { index -> JSONObject().put("name","$turn-$index.png")
                .put("mediaType","image/png").put("base64","AQID") })
            assertTrue(conversation.submitWithPictures("第 $turn 轮图片",payload.toString()))
            val request = requireNotNull(requests.poll(5,TimeUnit.SECONDS))
            assertTrue(finished.poll(5,TimeUnit.SECONDS) != null)
            assertEquals((0..2).map { "$turn-$it.png" },request.messages.flatMap { it.images }.map { it.name })
            assertTrue(request.messages.sumOf { it.images.size } <= 4)
        }
        val originals = testLibrary(dir).messages().filter { it.role == "user" }.flatMap { it.attachments }
        assertEquals(6,originals.size)
        assertEquals(6,originals.map { it.id }.toSet().size)
        for (original in originals) assertArrayEquals(byteArrayOf(1,2,3),testLibrary(dir).openOriginal(original.id).use { it.readBytes() })
    }

    @Test fun superAgentDeliveryProvesActualSavedTextAndClearWithoutRepeatingAnnouncement() {
        val dir = temp.newFolder()
        val store = testLibrary(dir)
        store.transaction { put(PersonalMessage(MessageId("source-original"), "user", "核对资料。", 10)) }
        val history = HistoryRepository(store, File(dir, "context")) { null }
        val conversation = open(dir, history = history)
        val announcements = mutableListOf<Pair<String,String>>()
        conversation.onWorkspaceDelivery = { id, text -> announcements.add(id to text) }
        val event = JSONObject().put("protocol", "superagent-conversation-v1")
            .put("libraryId", store.libraryId.value).put("conversationId", "assistant-main")
            .put("id", "a".repeat(64)).put("originMessageId", "source-original").put("originAt", 10L)
            .put("targetSource", "desktop").put("recipientSource", "desktop").put("kind", "reply")
            .put("summary", "已核对资料，金额为 42。")
        fun receipt(reader: HistoryRepository) = reader.workspaceDeliveryReceipt(event.getString("id"), "source-original", 10L,
            "desktop", "desktop", store.libraryId.value)
        assertNull(receipt(history))
        assertTrue(conversation.acceptWorkspaceNotification(event))
        assertEquals("已核对资料，金额为 42。", receipt(history)!!.getString("displayed"))
        assertEquals(1, announcements.size)
        assertFalse(store.messages().any { it.id.value.startsWith("workspace-result-") })
        val freshHistory = HistoryRepository(testLibrary(dir), File(dir, "context")) { null }
        assertTrue(receipt(freshHistory)!!.similar(receipt(history)))
        val reopened = open(dir, history = freshHistory)
        reopened.onWorkspaceDelivery = { id, text -> announcements.add(id to text) }
        assertTrue(reopened.acceptWorkspaceNotification(event))
        assertEquals(1, announcements.size)
        assertFalse(reopened.acceptWorkspaceNotification(JSONObject(event.toString()).put("id", "b".repeat(64)).put("libraryId", "other-library")))
        assertEquals(2, JSONArray(reopened.historyJson()).length())
        assertTrue(reopened.clear())
        assertEquals("cleared", receipt(freshHistory)!!.getString("outcome"))
        assertFalse(reopened.acceptWorkspaceNotification(JSONObject(event.toString()).put("originMessageId", "another")))
        assertTrue(reopened.acceptWorkspaceNotification(event))
        assertEquals("cleared", receipt(freshHistory)!!.getString("outcome"))
        assertTrue(receipt(freshHistory)!!.getLong("clearedAt") >= 10)
        assertEquals(1, announcements.size)
        assertEquals(0, JSONArray(reopened.historyJson()).length())
    }

    private fun open(
        dir: File,
        events: (NativeEvent) -> Unit = {},
        history: HistoryRepository = HistoryRepository(testLibrary(dir), File(dir, "conversation.context")),
        summarize: ((String, String) -> String)? = null,
        inspectTools: ((ToolRegistry) -> Unit)? = null,
        hasOrchestrator: Boolean = inspectTools != null,
        engineOverride: ChatEngine? = null,
        answerAuthorization: (String) -> (() -> Boolean) = { { true } },
        configured: AppSettings? = null,
        pairedApi: (AppSettings, com.mindtravel.reduction.runtime.model.PairedApiModel) -> ChatEngine? = { _,_ -> null },
        pairedAvailability: (AppSettings) -> JSONObject? = { null },
        observeOrigin: (com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin) -> Unit = {},
        consult: (AppSettings,String,String) -> JSONObject = { _,_,_ -> error("Unexpected consultation") },
        runEngine: (ChatRequest, ChatCallbacks) -> Unit = { _, _ -> error("Unexpected model request") }
    ): Conversation {
        val settings = object : SettingsGateway {
            override fun load() = configured ?: AppSettings(autoSpeak = false).let {
                it.copy(roleModels = it.roleModels.copy(assistant = it.roleModels.assistant.copy(plugin = "deepseek",
                    apis = it.roleModels.assistant.apis + ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi(
                        "https://fixture.invalid/v1", "fixture-model", "fixture-key")))))
            }
        }
        val emitter = object : EventSink {
            override fun emit(event: NativeEvent) = events(event)
        }
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val cache = TtsCache(File(dir, "tts"))
        val audio = object : AudioGateway {
            override fun transcribe(apiKey: String, wav: ByteArray): String = error("Unexpected transcription")
            override fun synthesize(apiKey: String, text: String, voice: String): ByteArray = error("Unexpected synthesis")
        }
        val output = object : SpeechOutput {
            override fun start(onStart: () -> Unit, onDone: () -> Unit): Long = error("Unexpected playback")
            override suspend fun send(pcm: ByteArray, token: Long): Boolean = error("Unexpected playback")
            override fun finish(token: Long) = Unit
            override fun stop() = Unit
        }
        val speech = SpeechController(settings, ReplyStreamer(TtsSynthesizer(audio, cache), output, scope), cache, emitter)
        val engine = engineOverride ?: object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                inspectTools?.invoke(tools)
                runEngine(request, callbacks)
            }
        }
        val delegate = if (hasOrchestrator) object : ChatTool {
            override val spec = ToolSpec("delegate_task", "", listOf(ToolParam("project", "", choices = listOf("demo"))))
            override fun execute(argumentsJson: String): String = error("Unexpected dispatch")
        } else null
        val chat = ChatController(settings, engine, { _, _, _, origin, _ -> observeOrigin(origin); AssistantTurnCapabilities(delegate) }, consult, pairedApi=pairedApi, pairedModelAvailability=pairedAvailability,
            onWorkspaceQuestion = { _, _, _, _, _, _ -> error("Unexpected question") },
            speech = speech, say = {}, emitter = emitter, scope = scope)
        return Conversation(settings, history, CardRepository(testLibrary(dir), File(dir, ".cards-render")),
            com.mindtravel.reduction.plugin.skill.PromptPack, chat, emitter, { "2026-11-24" }, summarizeDelivery = summarize?.let { handler -> { request, reply, _ -> handler(request,reply) } }, taskAnswerAuthorization = answerAuthorization)
    }
}
