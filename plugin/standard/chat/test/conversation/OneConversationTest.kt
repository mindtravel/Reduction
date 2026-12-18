package com.mindtravel.reduction.plugin.standard.chat.conversation

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.ReplyObserver
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptResource
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.SaidLine
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ConversationCardAccess
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList

/**
 * PE01–PE08 and OB01–OB05 across two real personal libraries joined by the real sealed sync:
 * the phone is a keyboard and speaker of the computer's conversation; offline it answers as a branch.
 */
class OneConversationTest {
    @get:Rule val temporary = TemporaryFolder()

    private class Settings : SettingsGateway {
        val value = AppSettings(autoSpeak = false).let {
            it.copy(roleModels = it.roleModels.copy(assistant = it.roleModels.assistant.copy(plugin = "deepseek",
                apis = it.roleModels.assistant.apis + ("deepseek" to ModelApi("https://fixture.invalid/v1", "fixture-model", "fixture-key")))))
        }
        override fun load() = value
        override fun audioHandle(service: String) = ""
    }

    private class Device(dir: File, name: String, mainLine: Conversation.MainLine?, answersArrivals: Boolean) {
        val store = PersonalStore(JdbcLedger(File(dir, "$name.sqlite3")))
        val requests = CopyOnWriteArrayList<ChatRequest>()
        val remembered = CopyOnWriteArrayList<SaidLine>()
        val arrived = CopyOnWriteArrayList<Conversation.ArrivedReply>()
        val released = CopyOnWriteArrayList<String>()
        val conversation: Conversation
        init {
            val engine = object : ChatEngine {
                override fun remember(lines: List<SaidLine>): Boolean { remembered += lines; return true }
                override val keepsContext: Boolean get() = answersArrivals
                override fun run(request: ChatRequest, tools: ToolRegistry, callbacks: ChatCallbacks) {
                    val text = request.messages.last { it.role == com.mindtravel.reduction.runtime.api.model.Role.USER }.content.orEmpty()
                    if ("派工" in text && LeaveForMainLine.NAME in tools) tools.executeWithOutcome(LeaveForMainLine.NAME, "{}")
                    requests += request
                    callbacks.onCompleted(JSONObject().put("summary", "$name 答：$text").put("spoken", "$name 答").toString())
                }
            }
            val speech = object : SpeechController {
                override fun open(id: String, diagnostic: DiagnosticSpan?, onEnd: () -> Unit) { onEnd() }
                override fun push(id: String, text: String) {}
                override fun restart(id: String) {}
                override fun close(id: String) {}
                override fun stop(notify: Boolean) {}
            }
            val emitter = object : EventSink { override fun emit(event: NativeEvent) {} }
            val controller = ChatController(Settings(), engine, speech = speech, say = { _: Cue -> }, emitter = emitter,
                scope = CoroutineScope(Dispatchers.Unconfined))
            controller.observer = object : ReplyObserver {
                override fun onReplyStarted(id: String) {}
                override fun onReplyEnded(id: String, ok: Boolean) { released += id }
            }
            val prompts = object : PromptCatalog {
                override fun resource(id: String) = PromptResource.text(id, "规则")
                override fun assistant(supplement: PromptResource?, canDelegate: Boolean) =
                    listOf(PromptResource.text("workflow/assistant", "助手 {{name}}（{{place}}，{{date}}）"))
                override fun render(parts: List<PromptResource>, separator: String, body: (PromptResource) -> String) =
                    parts.joinToString(separator) { body(it) }
            }
            val cards = object : ConversationCardAccess {
                override fun cardWriteScope() = "b".repeat(64)
                override fun mayRead(reference: String) = true
                override fun read(name: String) = ""
                override fun pointerRef(cardId: String, block: Int) = ""
                override fun saveMedia(bytes: ByteArray, extension: String): String? = null
                override fun readTools(checkAccess: () -> Unit): List<ChatTool> = emptyList()
            }
            conversation = Conversation(Settings(), HistoryRepository(store, File(dir, "$name-context")) { null }, cards, prompts,
                controller, emitter, { "2026-12-18" }, mainLine = mainLine, answersArrivals = answersArrivals)
            conversation.onRepliesArrived = { arrived += it }
        }
        fun messages() = store.transaction { messages() }
    }

    private class Pair(dir: File) {
        @Volatile var reachable = true
        val handedOff = Collections.synchronizedList(mutableListOf<Long>())
        val phone = Device(dir, "phone", object : Conversation.MainLine {
            override fun reachable() = reachable
            override fun handedOff() { handedOff += System.nanoTime() }
        }, answersArrivals = false)
        val desktop = Device(dir, "desktop", null, answersArrivals = true)
        private val peer = BlobHash.of("phone identity".toByteArray()).value
        private val client = SealedPersonalExchange(phone.store)
        private val server = SealedPersonalExchange(desktop.store)
        private val pairing = server.pairDirect(JSONObject().put("library", desktop.store.libraryId.value).put("phone", peer))
            .let { client.saveDirectPairing(it, desktop.store.libraryId, peer) { true } }

        /** One sync, then each side reloads its conversation as the hosts do after a transfer. */
        fun sync() {
            client.transfer(pairing, { true }) { packet, part -> server.acceptTransfer(JSONObject(packet.toString()), part).payload }
            desktop.conversation.reloadPersonalMessages()
            phone.conversation.reloadPersonalMessages()
        }
    }

    private fun await(what: String, check: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!check()) { check(System.nanoTime() < deadline) { "Timed out: $what" }; Thread.sleep(10) }
    }

    @Test fun pe01ToPe08OneQuestionFromThePhoneIsAnsweredByTheComputerAndHeardOnce() {
        val p = Pair(temporary.root)
        p.sync()
        assertTrue(p.phone.conversation.submit("明天提醒我交报告"))
        val asked = p.phone.messages().single { it.role == "user" }
        assertEquals("PE01 no model request on the phone", 0, p.phone.requests.size)
        assertEquals(1, p.handedOff.size)
        assertEquals("the voice turn is released at once", 1, p.phone.released.size)
        assertTrue(p.phone.conversation.awaitingMainLine())

        p.sync()
        val received = p.desktop.messages().single { it.id == asked.id }
        assertEquals("PE02", asked.content, received.content)
        await("PE03 one main-line request") { p.desktop.requests.size == 1 }
        assertEquals(asked.id.value, p.desktop.requests.single().origin?.messageId)
        assertEquals("the main line gets only the words, no assembled context",
            listOf(asked.content), p.desktop.requests.single().messages.map { it.content })
        await("PE05 the answer is in the library") { p.desktop.messages().any { it.role == "assistant" } }

        p.sync(); p.sync()
        assertEquals("PE04 no second submission", 1, p.desktop.requests.size)
        val answer = p.desktop.messages().single { it.role == "assistant" }
        assertTrue("PE06", p.phone.messages().any { it.id == answer.id && it.content == answer.content })
        assertEquals("PE06 reported once", listOf(answer.id.value), p.phone.arrived.map { it.id })
        assertTrue(!p.phone.conversation.awaitingMainLine())

        val heard = HeardOnce(File(temporary.root, "heard.json")) { 0L }
        assertEquals("PE07", listOf(answer.id.value), heard.take(p.phone.arrived.map { it.id to it.at }))
        p.sync()
        assertEquals("PE08", emptyList<String>(), HeardOnce(File(temporary.root, "heard.json")) { 0L }.take(p.phone.arrived.map { it.id to it.at }))
        assertEquals(0, p.phone.requests.size)
    }

    @Test fun ob01ToOb05TheOfflineBranchAnswersOnThePhoneAndFoldsBackIntoTheMainLine() {
        val p = Pair(temporary.root)
        p.sync()
        p.reachable = false
        assertTrue(p.phone.conversation.submit("卡片里写了什么"))
        await("OB01 the phone answers") { p.phone.requests.size == 1 }
        assertTrue(LeaveForMainLine.NAME in p.phone.requests.single().tools.map { it.name })
        await("OB02 branch reply saved") { p.phone.messages().any { it.role == "assistant" } }
        val branch = p.phone.messages().single { it.role == "assistant" }
        assertTrue(branch.id.value.startsWith(SyncedTurns.BRANCH) && !branch.id.value.startsWith(SyncedTurns.BRANCH_TODO))
        assertEquals("OB01 the computer has not heard it", 0, p.desktop.messages().size)

        p.reachable = true
        p.sync()
        assertEquals("OB04 the branch is kept as history", listOf("卡片里写了什么", "phone 答：卡片里写了什么"), p.desktop.remembered.map { it.text })
        assertEquals("OB04 no main-line request", 0, p.desktop.requests.size)
        assertTrue("OB03 the phone hands off again", p.phone.conversation.submit("好的"))
        assertEquals(1, p.phone.requests.size)
        p.sync()
        await("the handed-off question is answered on the computer") { p.desktop.messages().count { it.role == "assistant" } == 2 }
        p.sync()

        p.reachable = false
        assertTrue(p.phone.conversation.submit("帮我派工整理卡片"))
        await("OB05 branch reply that left work") { p.phone.messages().any { it.id.value.startsWith(SyncedTurns.BRANCH_TODO) } }
        val question = p.phone.messages().filter { it.role == "user" }.maxBy { it.at }
        p.reachable = true
        p.sync()
        await("OB05 the main line is woken on the question") { p.desktop.requests.size == 2 }
        assertEquals(question.id.value, p.desktop.requests.last().origin?.messageId)
        p.sync()
        assertEquals("no second wake", 2, p.desktop.requests.size)
        assertEquals("each branch line is kept once", p.desktop.remembered.map { it.id }.distinct(), p.desktop.remembered.map { it.id })
    }
}
