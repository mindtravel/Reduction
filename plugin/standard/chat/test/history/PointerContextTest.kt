package com.mindtravel.reduction.plugin.standard.chat.history

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import com.mindtravel.reduction.plugin.standard.chat.context.PointerContext
import com.mindtravel.reduction.plugin.standard.chat.conversation.AssistantTurnCapabilities
import com.mindtravel.reduction.plugin.standard.chat.conversation.ChatController
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ConversationCardAccess
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class PointerContextTest {
    @get:Rule val temp = TemporaryFolder()

    private class Fixture(dir: File) {
        val store = PersonalStore(JdbcLedger(File(dir, "personal.sqlite3")))
        val requests = LinkedBlockingQueue<com.mindtravel.reduction.runtime.model.ChatRequest>()
        val discardedPendingSpeech = java.util.concurrent.atomic.AtomicInteger()
        val settings = TestSettings(AppSettings(autoSpeak = false).let {
            it.copy(roleModels = it.roleModels.copy(assistant = it.roleModels.assistant.copy(plugin = "deepseek",
                apis = it.roleModels.assistant.apis + ("deepseek" to ModelApi(
                    "https://fixture.invalid/v1", "fixture-model", "fixture-key")))))
        })
        val conversation: Conversation
        init {
            val history = HistoryRepository(store, File(dir, "context")) { null }
            val engine = object : ChatEngine {
                override fun run(request: com.mindtravel.reduction.runtime.model.ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                    requests.add(request)
                    val structured = tools.specs().any { it.name == "submit_reply" }
                    val reply = if (structured)
                        JSONObject().put("summary", "收到。").put("spoken", "收到。").toString()
                    else "收到。"
                    callbacks.onCompleted(reply)
                }
            }
            val speech = object : SpeechController {
                override fun open(id: String, diagnostic: DiagnosticSpan?, onEnd: () -> Unit) {}
                override fun push(id: String, text: String) {}
                override fun restart(id: String) {}
                override fun close(id: String) {}
                override fun stop(notify: Boolean) {}
                override fun discardPending() { discardedPendingSpeech.incrementAndGet() }
            }
            val emitter = object : EventSink {
                val errors = mutableListOf<String>()
                override fun emit(event: NativeEvent) {
                    if (event is NativeEvent.Error) errors += event.message
                }
            }
            val controller = ChatController(
                settingsRepository = settings,
                chatEngine = engine,
                capabilities = { _, _, _, _, _ -> AssistantTurnCapabilities() },
                speech = speech,
                say = { _: Cue -> },
                emitter = emitter,
                scope = CoroutineScope(Dispatchers.Unconfined),
            )
            val prompts = object : PromptCatalog {
                override fun resource(id: String) = PromptResource.text(id, "咨询规则")
                override fun assistant(supplement: PromptResource?, canDelegate: Boolean) =
                    listOf(PromptResource.text("workflow/assistant", "助手 {{name}}（{{place}}，{{date}}）"))
                override fun render(parts: List<PromptResource>, separator: String,
                                    body: (PromptResource) -> String) = parts.joinToString(separator) { body(it) }
            }
            val cards = object : ConversationCardAccess {
                override fun cardWriteScope() = "b".repeat(64)
                override fun mayRead(reference: String) = true
                override fun read(name: String) = "<p>卡片正文</p>"
                override fun pointerRef(cardId: String, block: Int) = "card-rev.$block"
                override fun saveMedia(bytes: ByteArray, extension: String): String? = null
                override fun readTools(checkAccess: () -> Unit): List<ChatTool> = emptyList()
            }
            conversation = Conversation(settings, history, cards, prompts, controller,
                emitter, { "2026-12-15" }, place = "电脑")
        }

    }

    private class TestSettings(private val value: AppSettings) : SettingsGateway {
        override fun load() = value
        override fun audioHandle(service: String) = ""
    }

    private fun dir() = temp.newFolder()
    private fun waitRequest(f: Fixture) = requireNotNull(f.requests.poll(5, TimeUnit.SECONDS)) { "no model request" }
    private fun lastUser(request: com.mindtravel.reduction.runtime.model.ChatRequest) =
        request.messages.last { it.role == Role.USER }.content.orEmpty()

    private fun paragraph(block: Int = 2) = JSONObject().put("cardId", "card-1").put("cardName", "报告")
        .put("kind", "paragraph").put("block", block).put("text", "这是要改短的段落。").toString()
    private fun cell() = JSONObject().put("cardId", "card-1").put("cardName", "报告")
        .put("kind", "table-cell").put("row", 2).put("column", 2)
        .put("rowLabel", "甲").put("columnLabel", "分数").put("text", "90").toString()

    @Test fun clearingConversationDropsTaskResultsWaitingToBeSpoken() {
        val f = Fixture(dir())
        assertTrue(f.conversation.clear())
        assertEquals(1, f.discardedPendingSpeech.get())
    }

    @Test fun paragraphContextTravelsBesideTheUserWordsWithoutChangingPromptOrTools() {
        val f = Fixture(dir())
        f.conversation.setPointerContext(paragraph())
        assertTrue(f.conversation.submit("这段再短一点"))
        val first = waitRequest(f)
        val content = lastUser(first)
        assertTrue(content.startsWith("这段再短一点"))
        assertTrue(content.contains("\n\n用户此刻鼠标所指：\n"))
        val pointer = JSONObject(content.substringAfter("用户此刻鼠标所指：\n"))
        assertEquals("card-1", pointer.getString("cardId"))
        assertEquals("报告", pointer.getString("cardName"))
        assertEquals("paragraph", pointer.getString("kind"))
        assertEquals(2, pointer.getInt("block"))
        assertEquals("card-rev.2", pointer.getString("ref"))
        assertEquals("这是要改短的段落。", pointer.getString("text"))

        f.conversation.setPointerContext("")
        assertTrue(f.conversation.submit("今天有什么事"))
        val second = waitRequest(f)
        assertFalse(lastUser(second).contains("用户此刻鼠标所指"))
        assertEquals(first.messages.first { it.role == Role.SYSTEM }.content,
            second.messages.first { it.role == Role.SYSTEM }.content)
        assertEquals(first.tools.map { it.name }, second.tools.map { it.name })
    }

    @Test fun tableCellContextCarriesRowColumnAndValue() {
        val f = Fixture(dir())
        f.conversation.setPointerContext(cell())
        assertTrue(f.conversation.submit("这个数对吗"))
        val pointer = JSONObject(lastUser(waitRequest(f)).substringAfter("用户此刻鼠标所指：\n"))
        assertEquals("table-cell", pointer.getString("kind"))
        assertEquals(2, pointer.getInt("row"))
        assertEquals(2, pointer.getInt("column"))
        assertEquals("甲", pointer.getString("rowLabel"))
        assertEquals("分数", pointer.getString("columnLabel"))
        assertEquals("90", pointer.getString("text"))
    }

    @Test fun contextIsClearedAndPersistsWithTheMessageAcrossReopen() {
        val folder = dir()
        val f = Fixture(folder)
        f.conversation.setPointerContext(paragraph())
        assertTrue(f.conversation.submit("这段再短一点"))
        waitRequest(f)
        val stored = f.store.messages().single { it.role == "user" }
        assertNotNull(stored.pointerContext)
        val savedPointer = PointerContext.parse(stored.pointerContext)
        assertEquals("paragraph", savedPointer?.kind)
        assertEquals(2, savedPointer?.block)
        assertEquals("card-rev.2", savedPointer?.ref)
        val synced = PersonalWire.decode(PersonalWire.encode(f.store.snapshot()))
            .messages.values.filterIsInstance<com.mindtravel.reduction.data.storage.library.Record.Present<com.mindtravel.reduction.data.storage.library.PersonalMessage>>()
            .map { it.value }.single { it.role == "user" }
        assertEquals(stored.pointerContext, synced.pointerContext)

        f.conversation.setPointerContext("")
        assertTrue(f.conversation.submit("不在卡片上"))
        assertFalse(lastUser(waitRequest(f)).contains("用户此刻鼠标所指"))
        assertNull(f.store.messages().single { it.content == "不在卡片上" }.pointerContext)

        val reopened = Fixture(folder)
        val row = JSONArray(reopened.conversation.historyJson()).let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it) }.single { it.getString("content") == "这段再短一点" }
        }
        assertEquals("card-1", row.getJSONObject("pointer").getString("cardId"))
        assertEquals(2, row.getJSONObject("pointer").getInt("block"))
        assertEquals("card-rev.2", row.getJSONObject("pointer").getString("ref"))
        reopened.conversation.setPointerContext("")
        assertTrue(reopened.conversation.submit("刷新后继续"))
        val request = waitRequest(reopened)
        val restored = request.messages.first { it.role == Role.USER && it.content.orEmpty().startsWith("这段再短一点") }
        assertTrue(restored.content.orEmpty().contains("这是要改短的段落。"))
    }

    @Test fun twoBlocksGetDistinctRefsFromTheirBlockPosition() {
        val f = Fixture(dir())
        f.conversation.setPointerContext(paragraph(1))
        assertTrue(f.conversation.submit("第一处"))
        val first = JSONObject(lastUser(waitRequest(f)).substringAfter("用户此刻鼠标所指：\n"))
        f.conversation.setPointerContext(paragraph(2))
        assertTrue(f.conversation.submit("第二处"))
        val second = JSONObject(lastUser(waitRequest(f)).substringAfter("用户此刻鼠标所指：\n"))
        assertEquals(1, first.getInt("block"))
        assertEquals(2, second.getInt("block"))
        assertEquals("card-rev.1", first.getString("ref"))
        assertEquals("card-rev.2", second.getString("ref"))
    }

    @Test fun voiceSubmissionUsesTheSamePointerPath() {
        val f = Fixture(dir())
        f.conversation.setPointerContext(paragraph())
        assertTrue(f.conversation.submitVoice("voice-1", "把这段改短", "[]"))
        val request = waitRequest(f)
        assertTrue(lastUser(request).contains("用户此刻鼠标所指："))
        assertTrue(lastUser(request).contains("这是要改短的段落。"))
        assertEquals("paragraph", PointerContext.parse(f.store.messages().single { it.role == "user" }.pointerContext)?.kind)
    }
}
