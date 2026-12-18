package com.mindtravel.reduction.checks.application.feature.chat.ui

import com.mindtravel.reduction.runtime.api.materials.BlobHash

import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.conversation.acceptWorkspaceNotification

import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.events.TestEventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.TestSettingsGateway
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.runtime.api.card.CardLinks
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
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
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
import com.mindtravel.reduction.data.storage.library.lifecycleRevision
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.sync.PersonalWire
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class ConversationHistoryTest {
    @get:Rule val temp = TemporaryFolder()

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

    @Test fun replyRecordsExposeTheSameCardLinksToChatAndThePet() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "整理卡片")))
        val conversation = open(dir, runEngine = { _, _ -> })
        var previewed: List<Pair<String, String>> = emptyList()
        conversation.onReplyPreview = { _, _, _, cards, _ -> previewed = cards.map { it.title to it.href } }
        val cards = listOf(CardLinks.Link("甲", "#card=one"), CardLinks.Link("乙", "#card=two"))
        assertTrue(conversation.acceptStandingReply("cards-preview", "摘要 [甲](#card=one)", "口播", 2,
            "正文 [乙](#card=two) 和 [丙](#card=three)", cards = cards))
        assertEquals(listOf("甲" to "#card=one", "乙" to "#card=two"), previewed)
        val row = JSONArray(conversation.historyJson()).getJSONObject(1)
        assertEquals("摘要 [甲](#card=one)", row.getString("speech"))
        assertEquals("正文 [乙](#card=two) 和 丙", row.getString("content"))
        assertEquals(2, row.getJSONArray("cards").length())
        assertEquals("甲", row.getJSONArray("cards").getJSONObject(0).getString("title"))
        assertEquals("#card=one", row.getJSONArray("cards").getJSONObject(0).getString("href"))
        assertEquals("乙", row.getJSONArray("cards").getJSONObject(1).getString("title"))
        val reopened = JSONArray(open(dir).historyJson()).getJSONObject(1)
        assertEquals(row.getJSONArray("cards").toString(), reopened.getJSONArray("cards").toString())
        assertTrue(conversation.acceptStandingReply("cards-from-name-only", "摘要提到甲", "口播", 3,
            "正文只写卡片名甲，和[甲](#card=one)"))
        fun assistantRow(rows: JSONArray, id: String) = (0 until rows.length()).map(rows::getJSONObject)
            .single { it.getString("id") == id }
        val plain = assistantRow(JSONArray(conversation.historyJson()), "workspace-result-cards-from-name-only")
        assertFalse("正文里的卡片名或链接不能产生下方卡片", plain.has("cards"))
        assertEquals("正文只写卡片名甲，和甲", plain.getString("content"))
        val reopenedPlain = assistantRow(JSONArray(open(dir).historyJson()), "workspace-result-cards-from-name-only")
        assertFalse(reopenedPlain.has("cards"))
    }

    @Test fun oldReplyCardLinkStillOpensTheRenamedCardById() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "整理卡片")))
        val cards = CardRepository(testLibrary(dir), File(dir, ".cards-render"))
        val id = cards.create("原目录/旧名", "<p>正文</p>").value
        val conversation = open(dir, runEngine = { _, _ -> })
        assertTrue(conversation.acceptStandingReply("rename-link", "摘要", "口播", 2, "正文",
            cards = listOf(CardLinks.link(id, "旧名"))))
        assertEquals("renamed", cards.rename(id, "归档/新名", cards.lifecycleRevision(id)).status)
        val row = JSONArray(open(dir).historyJson()).getJSONObject(1)
        val link = row.getJSONArray("cards").getJSONObject(0)
        assertEquals("旧名", link.getString("title"))
        assertEquals("#card=$id", link.getString("href"))
        assertEquals(id, cards.resolveLink(link.getString("href").removePrefix("#card=")))
        assertEquals("归档/新名", cards.pathOf(id))
    }

    @Test fun replyUndoEntriesPersistOnceAndReadBack() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "改短这一段")))
        val cards = CardRepository(testLibrary(dir), File(dir, ".cards-undo"))
        val original = "<!doctype html><html><head></head><body><p>旧正文</p></body></html>"
        val id = cards.create("报告", original).value
        val before = cards.resolve(id)!!
        assertTrue(cards.save(id, "<!doctype html><html><head></head><body><p>新正文</p></body></html>"))
        val after = cards.resolve(id)!!
        cards.recordAssistantUndo(before, after, "reply-1")
        val revision = before.lifecycleRevision()
        val conversation = open(dir, runEngine = { _, _ -> })
        val undo = CardLinks.Undo("报告", CardLinks.href(id), revision)
        assertTrue(conversation.acceptStandingReply("undo-preview", "摘要", "口播", 2, "正文",
            undos = listOf(undo, CardLinks.Undo("重复名", CardLinks.href(id), revision))))
        val row = JSONArray(conversation.historyJson()).getJSONObject(1)
        val undos = row.getJSONArray("undos")
        assertEquals(1, undos.length())
        assertEquals("报告", undos.getJSONObject(0).getString("title"))
        assertEquals(CardLinks.href(id), undos.getJSONObject(0).getString("href"))
        assertEquals(revision, undos.getJSONObject(0).getString("beforeRevision"))
        val reopened = JSONArray(open(dir).historyJson()).getJSONObject(1).getJSONArray("undos")
        assertEquals(1, reopened.length())
        assertEquals(revision, reopened.getJSONObject(0).getString("beforeRevision"))
        val receipt = JSONObject(cards.undoCard(JSONObject().put("cardId", id)
            .put("beforeRevision", revision).put("operationId", java.util.UUID.randomUUID().toString()).toString()))
        assertEquals("saved", receipt.getString("status"))
        assertEquals(original, cards.document(id))
    }

    @Test fun twoRepliesChangingTheSameCardOnlyShowTheNewestUndo() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "改两次")))
        val cards = CardRepository(testLibrary(dir), File(dir, ".cards-two-replies"))
        val id = cards.create("报告", "<!doctype html><html><head></head><body><p>原文</p></body></html>").value
        val beforeFirst = cards.resolve(id)!!
        val middle = "<!doctype html><html><head></head><body><p>第一次改</p></body></html>"
        assertTrue(cards.save(id, middle))
        val beforeSecond = cards.resolve(id)!!
        cards.recordAssistantUndo(beforeFirst, beforeSecond, "reply-1")
        val final = "<!doctype html><html><head></head><body><p>第二次改</p></body></html>"
        assertTrue(cards.save(id, final))
        val afterSecond = cards.resolve(id)!!
        cards.recordAssistantUndo(beforeSecond, afterSecond, "reply-2")
        val first = CardLinks.Undo("报告", CardLinks.href(id), beforeFirst.lifecycleRevision())
        val second = CardLinks.Undo("报告", CardLinks.href(id), beforeSecond.lifecycleRevision())
        val conversation = open(dir, runEngine = { _, _ -> })
        assertTrue(conversation.acceptStandingReply("first", "第一次", "第一次", 2, "第一次", undos = listOf(first)))
        assertTrue(conversation.acceptStandingReply("second", "第二次", "第二次", 3, "第二次", undos = listOf(second)))
        val rows = (0 until JSONArray(conversation.historyJson()).length())
            .map { JSONArray(conversation.historyJson()).getJSONObject(it) }
            .associateBy { it.getString("id") }
        assertFalse(rows.getValue("workspace-result-first").has("undos"))
        val shown = rows.getValue("workspace-result-second").getJSONArray("undos")
        assertEquals(1, shown.length())
        assertEquals(beforeSecond.lifecycleRevision(), shown.getJSONObject(0).getString("beforeRevision"))
        val stored = JSONObject(requireNotNull(testLibrary(dir).transaction { meta("history.results") }))
        assertEquals(1, stored.getJSONObject("workspace-result-first").getJSONArray("undos").length())
        assertEquals(second.beforeRevision, stored.getJSONObject("workspace-result-second")
            .getJSONArray("undos").getJSONObject(0).getString("beforeRevision"))
        val receipt = JSONObject(cards.undoCard(JSONObject().put("cardId", id)
            .put("beforeRevision", second.beforeRevision)
            .put("operationId", java.util.UUID.randomUUID().toString()).toString()))
        assertEquals("saved", receipt.getString("status"))
        assertEquals(middle, cards.document(id))
    }

    @Test fun oldPerChangeReplyUndoRecordsOpenWithoutEntries() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "旧对话"))
            .put(JSONObject().put("id", "old-reply").put("at", 2).put("role", "assistant").put("content", "旧回复")))
        testLibrary(dir).transaction {
            setMeta("history.undos.old-reply", JSONArray()
                .put(JSONObject().put("title", "报告").put("href", "#card=card-one").put("revision", "a".repeat(64)))
                .put(JSONObject().put("title", "报告").put("href", "#card=card-one").put("revision", "b".repeat(64)))
                .toString())
        }
        val conversation = open(dir, runEngine = { _, _ -> })
        val history = conversation.historyJson()
        val old = (0 until JSONArray(history).length()).map { JSONArray(history).getJSONObject(it) }
            .single { it.getString("id") == "old-reply" }
        assertFalse(old.has("undos"))
        assertFalse(history.contains("卡片已改过"))
        assertFalse(history.contains("无法撤销"))
    }

    @Test fun replyCardsComeFromCardChangeReceiptsNotFromReads() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "查卡")))
        val finished = java.util.concurrent.CountDownLatch(1)
        val conversation = open(dir) { _, callbacks ->
            callbacks.onToolStarted("read_card", "读取卡片", "{}")
            callbacks.onToolFinished("read_card", 1, true, JSONObject().put("status", "found")
                .put("card", JSONObject().put("id", "card-one").put("name", "甲")).toString())
            callbacks.onToolFinished("search_cards", 1, true, JSONObject().put("status", "matches")
                .put("cards", JSONArray()
                    .put(JSONObject().put("id", "card-one").put("name", "甲"))
                    .put(JSONObject().put("id", "card-two").put("name", "乙"))).toString())
            // A move receipt is the only one of the three that changed a card.
            callbacks.onToolFinished("card", 1, true, JSONObject().put("action", "card.move")
                .put("operationId", "op-1").put("cardId", "card-three").put("fromPath", "丙")
                .put("toPath", "归档/丙").toString())
            callbacks.onCompleted("只写卡片名甲和乙")
        }
        conversation.onWorkspaceDeliveryReady = { finished.countDown() }
        assertTrue(conversation.submit("查卡"))
        assertTrue("reply did not finish", finished.await(5, TimeUnit.SECONDS))
        val history = JSONArray(conversation.historyJson())
        val row = (0 until history.length()).map(history::getJSONObject)
            .last { it.getString("role") == "assistant" }
        assertEquals("只写卡片名甲和乙", row.getString("content"))
        val cards = row.getJSONArray("cards")
        assertEquals(1, cards.length())
        assertEquals("归档/丙", cards.getJSONObject(0).getString("title"))
        assertEquals("#card=card-three", cards.getJSONObject(0).getString("href"))
        val reopenedRows = JSONArray(open(dir).historyJson())
        val reopened = (0 until reopenedRows.length()).map(reopenedRows::getJSONObject)
            .last { it.getString("role") == "assistant" }
        assertEquals(cards.toString(), reopened.getJSONArray("cards").toString())
    }

    @Test fun deliverySummarizesOnceAndPreservesOriginalLinksAndQuestion() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source", "比较论文")))
        var calls = 0
        val conversation = open(dir, summarize = { request, reply ->
            calls++
            assertEquals("比较论文", request)
            assertEquals("完成核对\n\n[论文](#card=paper)", reply)
            "两页的图表一致。"
        })
        val event = JSONObject().put("id", "finished").put("originMessageId", "source").put("originAt", 1)
            .put("kind", "delivery").put("summary", "完成核对\n\n[论文](#card=paper)").put("question", "要导出吗？")
        assertTrue(conversation.acceptWorkspaceNotification(event))
        assertTrue(conversation.acceptWorkspaceNotification(event))
        assertEquals(1, calls)
        val row = JSONArray(conversation.historyJson()).getJSONObject(1)
        assertEquals("两页的图表一致。\n\n要导出吗？", row.getString("content"))
        assertFalse(row.has("cards"))
    }

    @Test fun modelWrittenBodyLinksAreProcessedButDoNotBecomeTheCardRow() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source","整理财务三卡")))
        val summary = "已核实[汇总](#card=summary)。示例：`[明细](#card=base)`"
        val chat = open(dir,summarize = { _,_ -> summary })
        val event = JSONObject().put("id","links").put("originMessageId","source").put("originAt",1)
            .put("kind","delivery").put("summary","请读[汇总](#card=summary)，并查[九章](#card=base)与[算力](#card=gpu)。\n\n[原汇总](#card=summary)")
        assertTrue(chat.acceptWorkspaceNotification(event))
        val row = JSONArray(chat.historyJson()).getJSONObject(1)
        val content = row.getString("content")
        assertTrue(content.contains("已核实汇总"))
        assertFalse(content.contains("(#card=summary)"))
        assertTrue(content.contains("`[明细](#card=base)`"))
        assertFalse(content.contains("[九章]"))
        assertFalse(row.has("cards"))
    }

    @Test fun notificationUsesOnlyItsFrozenCardTargetsAfterSummarization() {
        val dir = temp.newFolder()
        seed(dir, JSONArray().put(line("source","读取测试结果")))
        val chat = open(dir,summarize = { _,_ -> "结果来自[虚构标签](#card=invented)。" })
        val event = JSONObject().put("id","typed-links").put("originMessageId","source").put("originAt",1)
            .put("kind","delivery").put("summary","结果已就绪。示例：`[额外](#card=example)`\n\n[原件](#card=known)")
            .put("cardLinks",JSONArray().put(JSONObject().put("title","原件").put("href","#card=known")))
        assertTrue(chat.acceptWorkspaceNotification(event))
        val row = JSONArray(chat.historyJson()).getJSONObject(1)
        val content = row.getString("content")
        assertEquals("结果来自虚构标签。", content)
        assertEquals(1, row.getJSONArray("cards").length())
        assertEquals("原件", row.getJSONArray("cards").getJSONObject(0).getString("title"))
        assertEquals("#card=known", row.getJSONArray("cards").getJSONObject(0).getString("href"))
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
        fun host(folder: File) = open(folder, inspectTools = { tools ->
            assertEquals(setOf("search_cards", "read_card", "submit_reply"), tools.specs().map { it.name }.toSet())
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
                val expectedTools = setOf("search_cards", "read_card") +
                    if (request.tools.any { it.name == "submit_reply" }) setOf("submit_reply") else emptySet()
                assertEquals(expectedTools, request.tools.map { it.name }.toSet())
                val result = JSONObject(tools.execute("search_cards", """{"query":"近期"}"""))
                val id = result.getJSONArray("cards").getJSONObject(0).getString("id")
                assertEquals(selected, id)
                val body = JSONObject(tools.execute("read_card", JSONObject().put("card_ref", id).toString()))
                reads.add(body.getString("text"))
                callbacks.onCompleted("已读取需求。")
            }
        }
        val conversation = open(dir, configured = configured, engineOverride = engine,
            consult = { _, _, _ -> JSONObject().put("scope", "test-workspace") })
        assertTrue(conversation.submit("查一下近期需求"))
        assertEquals("READ_BY_STABLE_ID", reads.poll(5, TimeUnit.SECONDS))
        assertTrue(conversation.submit("@demo 查一下近期需求"))
        assertEquals("READ_BY_STABLE_ID", reads.poll(5, TimeUnit.SECONDS))
        assertEquals(before, testLibrary(dir).cards())
    }

    @Test fun ordinaryPhoneTurnUsesTheSelectedRoleAndPrefersCompleteLocalSettings() {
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
                val upstream = object : com.mindtravel.reduction.runtime.model.TestChatGateway() {
                    override fun stream(request: ChatRequest, onEvent: (com.mindtravel.reduction.runtime.api.model.ChatStreamEvent) -> Unit) {
                        check(request.apiKey == "desktop-only" && request.model == "shared")
                        // An assistant turn answers through its reply tool; a consultation answers in text.
                        if (request.tools.any { it.name == "submit_reply" }) {
                            onEvent(com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.ToolCallDelta(0, "reply", "submit_reply",
                                JSONObject().put("summary", "收到。").put("spoken", "收到。").toString()))
                            onEvent(com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.Finished("tool_calls"))
                        } else {
                            onEvent(com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.Content("收到。"))
                            onEvent(com.mindtravel.reduction.runtime.api.model.ChatStreamEvent.Finished("stop"))
                        }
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
            assertTrue("docs/logging/diagnostics/README.md RA03: the exact page and message version is accepted",
                conversation.acknowledgeChatRender(identity.toString()))
            assertTrue("docs/logging/diagnostics/README.md RA03: retrying the same page and message version returns the stored receipt",
                conversation.acknowledgeChatRender(identity.toString()))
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
        val originSegments = File(diagnostics, "v2/traces/render-origin").list().orEmpty().toSet()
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
            assertEquals("Re-display after restart must not append to the finished trace",
                originSegments, File(diagnostics, "v2/traces/render-origin").list().orEmpty().toSet())
            assertEquals(listOf(log.startupTraceId), log.observingTraces("render-origin"))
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

    /** Render facts of the live turn sit in its trace; later re-display is linked from a startup trace. */
    private fun renderedObservations(log: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog, origin: String): List<JSONObject> {
        val report = log.readTraceReport(origin)
        val rows = listOf(report.getJSONArray("events"), report.getJSONArray("observations"))
            .flatMap { rows -> (0 until rows.length()).map(rows::getJSONObject) }
        return rows.filter { it.getString("eventType") == "conversation.rendered" }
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

    @Test fun contractReplyPersistsSummaryAndSpokenSeparatelyAndReopensIntoRecentContext() {
        val dir = temp.newFolder()
        val body = "## 合同正文\r\n\r\n第一条：完整依据留在正文。  \r\n第二条：金额为 42。\r\n"
        val summary = "合同正文已核对，金额为 42。"
        val spoken = "口播独有校验词：请确认合同金额。"
        val (_, saved) = completedSpeechContract(dir, body, summary, spoken)
        assertEquals(body, saved.getString("content"))
        assertEquals(summary, saved.getString("speech"))
        assertEquals(spoken, saved.getString("spoken"))
        val stored = testLibrary(dir).messages().single { it.role == "assistant" }
        assertEquals(body, stored.content)
        assertEquals(summary, testLibrary(dir).transaction { meta("history.speech." + stored.id.value) })
        assertEquals(spoken, testLibrary(dir).transaction { meta("history.spoken." + stored.id.value) })

        val requests = LinkedBlockingQueue<ChatRequest>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val reopened = open(dir) { request, callbacks ->
            requests.add(request)
            callbacks.onCompleted(structuredReply("已收到后续问题。", "继续核对。"))
        }
        reopened.onWorkspaceDeliveryReady = { finished.countDown() }
        val restored = JSONArray(reopened.historyJson()).getJSONObject(1)
        assertEquals(body, restored.getString("content"))
        assertEquals(summary, restored.getString("speech"))
        assertEquals(spoken, restored.getString("spoken"))
        assertTrue(reopened.submit("继续核对第二条。"))
        val request = requireNotNull(requests.poll(5, TimeUnit.SECONDS))
        assertTrue(finished.await(5, TimeUnit.SECONDS))
        assertEquals(listOf(body), request.messages.filter { it.role == Role.ASSISTANT }.map { it.content })
        assertTrue("Summary and spoken text are local display metadata, not recent model messages",
            request.messages.filter { it.role != Role.SYSTEM }.none {
                it.content.orEmpty().contains(spoken) || it.content.orEmpty().contains(summary)
            })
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
        val (conversation, saved) = completedSpeechContract(dir, "正文。", "曾经的摘要原件。", "曾经的口播原件。")
        val key = "history.speech." + saved.getString("id")
        val spokenKey = "history.spoken." + saved.getString("id")
        assertEquals("曾经的摘要原件。", testLibrary(dir).transaction { meta(key) })
        assertEquals("曾经的口播原件。", testLibrary(dir).transaction { meta(spokenKey) })
        assertTrue(conversation.clear())
        assertNull("An explicit history clear must remove the associated local speech", testLibrary(dir).transaction { meta(key) })
        assertNull("An explicit history clear must remove the associated local speech", testLibrary(dir).transaction { meta(spokenKey) })
        assertEquals(0, JSONArray(open(dir).historyJson()).length())
        assertNull(testLibrary(dir).transaction { meta(key) })
        assertNull(testLibrary(dir).transaction { meta(spokenKey) })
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

    @Test fun anOldRowWithOnlySpeechReadsBackAsSummaryAndSpoken() {
        val dir = temp.newFolder()
        testLibrary(dir).transaction {
            put(PersonalMessage(MessageId("old-row"), "assistant", "旧消息的完整正文。", 1))
            setMeta("history.speech.old-row", "旧的摘要。")
        }
        val row = JSONArray(open(dir).historyJson()).getJSONObject(0)
        assertEquals("旧消息的完整正文。", row.getString("content"))
        assertEquals("旧的摘要。", row.getString("speech"))
        assertEquals("旧的摘要。", row.getString("spoken"))
    }

    @Test fun displayedReplyDigestAndRenderReceiptDependOnlyOnBodyNotSpeech() {
        val dir = temp.newFolder()
        com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(dir, "diagnostics")).use { log ->
            val body = "## 实际显示的正文\r\n\r\n金额：42。\r\n"
            val (conversation, saved) = completedSpeechContract(dir, body, "第一版口播。", log = log)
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

    private fun completedSpeechContract(dir: File, body: String, summary: String,
        spoken: String = summary,
        log: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog? = null): Pair<Conversation, JSONObject> {
        val observed = java.util.concurrent.ConcurrentLinkedQueue<NativeEvent>()
        val finished = java.util.concurrent.CountDownLatch(1)
        val engine = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                callbacks.onInitialInputAccepted()
                callbacks.onCompleted(structuredReply(body, summary, spoken))
            }
        }
        val conversation = open(dir, history = HistoryRepository(testLibrary(dir), File(dir, "context")) { log },
            engineOverride = engine, events = { observed.add(it); Unit })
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
        val conversation = open(dir,configured=settings,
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
        val event = JSONObject().put("protocol", ConversationDeliveryProtocol.PROTOCOL)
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

    @Test fun mergedSecondMessageIsPersistedAndReloadsWithItsMarker() {
        val dir = temp.newFolder()
        val firstStarted = CountDownLatch(1)
        val release = CountDownLatch(1)
        val mergedEvent = CompletableFuture<Unit>()
        val engine = object : ChatEngine {
            override fun queued(previous: com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin,
                                origin: com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin, text: String,
                                images: List<com.mindtravel.reduction.runtime.api.model.ChatImage>,
                                onNotJoined: (String?) -> Unit, onJoined: () -> Unit): Boolean {
                if (text != "第二句") return false
                onJoined()
                return true
            }
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                callbacks.onInitialInputAccepted()
                firstStarted.countDown()
                check(release.await(5, TimeUnit.SECONDS))
                callbacks.onCompleted(structuredReply("一起处理好了。"))
            }
        }
        val conversation = open(dir, engineOverride = engine, events = {
            if (it is NativeEvent.MessageMerged) mergedEvent.complete(Unit)
        })
        assertTrue(conversation.submit("第一句"))
        assertTrue(firstStarted.await(5, TimeUnit.SECONDS))
        assertTrue(conversation.submit("第二句"))
        mergedEvent.get(5, TimeUnit.SECONDS)
        val during = (0 until JSONArray(conversation.historyJson()).length())
            .map { JSONArray(conversation.historyJson()).getJSONObject(it) }
        val second = during.single { it.getString("role") == "user" && it.getString("content") == "第二句" }
        assertEquals(true, second.getBoolean("merged"))
        assertEquals(false, during.single { it.getString("role") == "user" && it.getString("content") == "第一句" }.optBoolean("merged", false))
        val done = CountDownLatch(1)
        conversation.onWorkspaceDeliveryReady = { done.countDown() }
        release.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        val reopened = open(dir, history = HistoryRepository(testLibrary(dir), File(dir, "conversation.context")))
        val rows = (0 until JSONArray(reopened.historyJson()).length()).map { JSONArray(reopened.historyJson()).getJSONObject(it) }
        assertEquals(1, rows.count { it.getString("role") == "assistant" })
        assertEquals(true, rows.single { it.getString("role") == "user" && it.getString("content") == "第二句" }.getBoolean("merged"))
        assertEquals(2, rows.count { it.getString("role") == "user" })
    }

    @Test fun messagesQueuedInMemoryBeforeARestartAreRunAgainOrReportedOnce() {
        val dir = temp.newFolder()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        // The first process: one turn hangs and the next message waits behind it in memory only.
        val stuck = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                started.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }
        val before = open(dir, engineOverride = stuck)
        assertTrue(before.submit("第一句"))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertTrue(before.submit("第二句"))
        assertTrue(before.submit("第三句"))

        // The restarted process: the host already holds the second message, so only the others run.
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val held = java.util.concurrent.CopyOnWriteArrayList<String>()
        val answering = object : ChatEngine {
            override fun holds(origin: com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin): Boolean? {
                val text = rows(before).single { it.getString("id") == origin.messageId }.getString("content")
                held += text
                return text == "第二句"
            }
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                val text = request.messages.last { it.role == Role.USER }.content.orEmpty()
                asked += text
                callbacks.onInitialInputAccepted()
                callbacks.onCompleted(structuredReply("答复：$text"))
            }
        }
        val after = open(dir, engineOverride = answering, history = HistoryRepository(testLibrary(dir), File(dir, "conversation.context")))
        assertEquals(2, after.recoverUnanswered())
        val deadline = System.currentTimeMillis() + 5_000
        while (rows(after).count { it.getString("role") == "assistant" } < 2 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf("第一句", "第三句"), asked.toList())
        assertEquals(listOf("第一句", "第二句", "第三句"), held.toList())
        assertEquals("runs once per process", 0, after.recoverUnanswered())
        assertTrue(rows(after).none { it.optString("content").contains("重启时没有处理") })
        release.countDown()
    }

    @Test fun anOldUnansweredMessageIsMarkedFailedAndReportedInsteadOfRunAgain() {
        val dir = temp.newFolder()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stuck = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                started.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }
        val before = open(dir, engineOverride = stuck)
        assertTrue(before.submit("很久以前的一句"))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val never = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) = error("must not run again")
        }
        val after = open(dir, engineOverride = never, history = HistoryRepository(testLibrary(dir), File(dir, "conversation.context")))
        assertEquals(0, after.recoverUnanswered(now = System.currentTimeMillis() + 7 * 60 * 60 * 1000L))
        assertTrue(rows(after).last().getString("content").contains("重启时没有处理"))
        val reopened = open(dir, engineOverride = never, history = HistoryRepository(testLibrary(dir), File(dir, "conversation.context")))
        assertEquals("the failure is persisted, so it is reported once", 0,
            reopened.recoverUnanswered(now = System.currentTimeMillis() + 8 * 60 * 60 * 1000L))
        assertEquals(1, rows(reopened).count { it.optString("content").contains("重启时没有处理") })
        release.countDown()
    }

    @Test fun aSavedFailedMessageShowsRetryAndRetryAnswersItThroughTheNormalReplyPath() {
        val dir = temp.newFolder()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val stuck = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                started.countDown()
                release.await(30, TimeUnit.SECONDS)
            }
        }
        val before = open(dir, engineOverride = stuck)
        assertTrue(before.submit("失败的一句"))
        assertTrue(started.await(5, TimeUnit.SECONDS))
        val asked = java.util.concurrent.CopyOnWriteArrayList<String>()
        val answering = object : ChatEngine {
            override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                asked += request.messages.last { it.role == Role.USER }.content.orEmpty()
                callbacks.onInitialInputAccepted()
                callbacks.onCompleted(structuredReply("答复：重试"))
            }
        }
        val after = open(dir, engineOverride = answering, history = HistoryRepository(testLibrary(dir), File(dir, "conversation.context")))
        after.recoverUnanswered(now = System.currentTimeMillis() + 7 * 60 * 60 * 1000L)
        val failed = rows(after).single { it.getString("role") == "user" }
        assertTrue("the page draws 重试 from the saved flag", failed.optBoolean("failed"))
        assertFalse("an answered or unknown id is refused", after.retry("not-a-message"))

        assertTrue(after.retry(failed.getString("id")))
        val deadline = System.currentTimeMillis() + 5_000
        while (rows(after).none { it.optString("content").contains("答复：重试") } && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(listOf("失败的一句"), asked.toList())
        assertTrue(rows(after).any { it.optString("content").contains("答复：重试") })
        assertFalse(rows(after).single { it.getString("id") == failed.getString("id") }.optBoolean("failed"))
        assertFalse("a message no longer failed is not retried twice", after.retry(failed.getString("id")))
        release.countDown()
    }

    private fun rows(conversation: Conversation): List<JSONObject> =
        JSONArray(conversation.historyJson()).let { array -> (0 until array.length()).map { array.getJSONObject(it) } }

    private fun structuredReply(text: String, summary: String = "摘要", spoken: String = summary) =
        JSONObject().put("summary", summary).put("spoken", spoken).put("full_reply", text).toString()

    private fun open(
        dir: File,
        events: (NativeEvent) -> Unit = {},
        history: HistoryRepository = HistoryRepository(testLibrary(dir), File(dir, "conversation.context")),
        summarize: ((String, String) -> String)? = null,
        inspectTools: ((ToolRegistry) -> Unit)? = null,
        engineOverride: ChatEngine? = null,
        configured: AppSettings? = null,
        pairedApi: (AppSettings, com.mindtravel.reduction.runtime.model.PairedApiModel) -> ChatEngine? = { _,_ -> null },
        pairedAvailability: (AppSettings) -> JSONObject? = { null },
        observeOrigin: (com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin) -> Unit = {},
        consult: (AppSettings,String,String) -> JSONObject = { _,_,_ -> error("Unexpected consultation") },
        runEngine: (ChatRequest, ChatCallbacks) -> Unit = { _, _ -> error("Unexpected model request") }
    ): Conversation {
        val settings = TestSettingsGateway(configured ?: AppSettings(autoSpeak = false).let {
            it.copy(roleModels = it.roleModels.copy(assistant = it.roleModels.assistant.copy(plugin = "deepseek",
                apis = it.roleModels.assistant.apis + ("deepseek" to com.mindtravel.reduction.runtime.api.settings.ModelApi(
                    "https://fixture.invalid/v1", "fixture-model", "fixture-key")))))
        })
        val emitter = TestEventSink(onEvent = events)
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
                val structured = tools.specs().any { it.name == "submit_reply" }
                val target = if (structured) object : ChatCallbacks by callbacks {
                    override fun onCompleted(text: String) = callbacks.onCompleted(structuredReply(text))
                } else callbacks
                runEngine(request, target)
            }
        }
        val chat = ChatController(settings, engine, { _, _, _, origin, _ -> observeOrigin(origin); AssistantTurnCapabilities() }, consult, pairedApi=pairedApi, pairedModelAvailability=pairedAvailability,
            onWorkspaceQuestion = { _, _, _, _, _, _ -> error("Unexpected question") },
            speech = speech, say = {}, emitter = emitter, scope = scope)
        return Conversation(settings, history, CardRepository(testLibrary(dir), File(dir, ".cards-render")),
            com.mindtravel.reduction.plugin.skill.PromptPack, chat, emitter, { "2026-11-24" }, summarizeDelivery = summarize?.let { handler -> { request, reply, _ -> handler(request,reply) } })
    }
}
