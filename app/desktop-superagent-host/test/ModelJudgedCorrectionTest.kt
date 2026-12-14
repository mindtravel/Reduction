package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.model.ChatRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** The model, not text matching, decides what a follow-up sentence means at the next tool boundary. */
class ModelJudgedCorrectionTest {
    private val host = BetaDispatchIntegrationTest()
    @get:Rule val folder = host.folder

    private fun tool(onEvent: (ChatStreamEvent) -> Unit, name: String, arguments: JSONObject, slot: Int = 0) {
        onEvent(ChatStreamEvent.ToolCallDelta(slot, UUID.randomUUID().toString(), name, arguments.toString()))
    }

    private fun submit(onEvent: (ChatStreamEvent) -> Unit, summary: String, slot: Int = 1) {
        onEvent(ChatStreamEvent.ToolCallDelta(slot, UUID.randomUUID().toString(), "submit_reply",
            StructuredReply(summary, summary).toJson().toString()))
    }

    private fun accept(onEvent: (ChatStreamEvent) -> Unit, prompt: JSONObject, title: String) {
        tool(onEvent, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(JSONObject()
            .put("kind", "accept").put("trigger_id", prompt.getString("trigger_id"))
            .put("title", title).put("acknowledgement", "先给你一份整理清单。"))))
    }

    private fun maxWorkers(h: BetaDispatchIntegrationTest.Fixture, value: Int) {
        val runtime = h.runtime()
        runtime.command {
            val settings = runtime.store.settings()
            runtime.store.saveSettings(settings.copy(executor = settings.executor.copy(maxWorkers = value)))
        }.join()
    }

    private fun userTexts(request: ChatRequest): List<String> =
        request.messages.filter { it.role == Role.USER }.mapNotNull { message ->
            runCatching { JSONObject(message.content.orEmpty()).optString("text") }.getOrNull()
        }

    private fun stopScenario(name: String, phrase: String): JSONObject {
        val trace = JSONArray()
        return host.fixture("model-stop-$name").use { h ->
            maxWorkers(h, 1)
            h.submit("先做一个长任务")
            h.await("blocking ticket") { h.tickets().size == 1 }
            val blocker = h.tickets().single()
            h.await("blocking worker occupies the one slot") { h.gateway.workerRequests.any { it.contains(blocker.id) } }
            h.await("blocker dispatch finished") { !h.conversation.isBusy() }

            val calls = AtomicInteger()
            val secondRequest = CountDownLatch(1)
            val release = CountDownLatch(1)
            val boundary = CountDownLatch(1)
            val firstTurnRunning = AtomicReference<Boolean>()
            val sawBoth = AtomicReference(false)
            val sourceMessage = AtomicReference<String?>()
            val pendingState = AtomicReference<String?>()
            val scriptError = AtomicReference<Throwable?>()
            h.gateway.masterTurn = { request, onEvent -> try {
                val lastUser = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
                val prompt = runCatching { JSONObject(lastUser) }.getOrDefault(JSONObject())
                when (calls.getAndIncrement()) {
                    0 -> {
                        firstTurnRunning.set(h.runtime().sessions.running(h.runtime().masterId))
                        accept(onEvent, prompt, "整理卡片")
                    }
                    1 -> {
                        secondRequest.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        tool(onEvent, "orchestrator_read", JSONObject().put("resource", "tickets"))
                    }
                    2 -> {
                        val texts = userTexts(request)
                        sawBoth.set(prompt.optString("text") == phrase &&
                            texts.contains("帮我整理卡片") && texts.contains(phrase))
                        boundary.countDown()
                        val open = prompt.optJSONArray("open_tickets") ?: JSONArray()
                        val row = (0 until open.length()).map { open.getJSONObject(it) }
                            .firstOrNull { it.optString("source_message") == "帮我整理卡片" }
                            ?: error("open_tickets did not show the pending ticket's source message: $prompt")
                        sourceMessage.set(row.optString("source_message"))
                        pendingState.set(row.optString("state"))
                        val ticketId = row.getString("ticket_id")
                        tool(onEvent, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(JSONObject()
                            .put("kind", "stop").put("trigger_id", prompt.getString("trigger_id"))
                            .put("ticket_id", ticketId).put("reason", "用户要求停止"))), 0)
                        submit(onEvent, "已停止。", 1)
                    }
                    else -> error("unexpected master request")
                }
                true
            } catch (failure: Throwable) { scriptError.set(failure); throw failure } }
            h.submit("帮我整理卡片")
            assertTrue("first master turn did not reach its next request", secondRequest.await(15, TimeUnit.SECONDS))
            assertTrue("MJ01 first sentence starts a running master turn", firstTurnRunning.get() == true)
            trace.put(JSONObject().put("event", "MJ01").put("state", "Busy"))
            h.submit(phrase)
            h.await("second sentence saved into the running turn's next step") {
                h.runtime().inbox.messages(h.runtime().masterId, SessionBox.nextStep)
                    .any { it.message().optString("content").contains(phrase) }
            }
            trace.put(JSONObject().put("event", "MJ02").put("state", "QueuedNext"))
            release.countDown()
            try {
                h.await("model stops the queued ticket", timeoutMs = 5000) {
                    h.tickets().any { it.id != blocker.id && it.ended?.by == "human" && it.ended?.outcome == "stopped" }
                }
            } catch (failure: AssertionError) {
                throw AssertionError("script error: ${scriptError.get()}; tickets=${h.tickets().map { it.id to it.ended }}; users=${h.gateway.masterUserMessages}", failure)
            }
            val target = h.tickets().first { it.id != blocker.id }
            trace.put(JSONObject().put("event", "MJ03").put("state", "Seen"))
            assertTrue("MJ03 open_tickets carries the source message: ${sourceMessage.get()}",
                sourceMessage.get() == "帮我整理卡片")
            assertEquals("MJ03 pending ticket state is visible", "working/queued", pendingState.get())
            h.runtime().control.submit {}.get(5, TimeUnit.SECONDS)
            val launched = h.gateway.workerRequests.any { it.contains(target.id) } ||
                h.runtime().sessions.exists(workerSessionId(target.id))
            val stopped = h.runtime().store.tickets.get(target.id)?.ended?.outcome == "stopped" && !launched
            assertTrue("MJ04 stopped before launch: launched=$launched ticket=${target.id}", stopped)
            trace.put(JSONObject().put("event", "MJ04").put("state", "Stopped"))
            return@use JSONObject().put("scenario", name).put("phrase", phrase)
                .put("bothSentences", sawBoth.get()).put("sourceMessage", sourceMessage.get())
                .put("pendingState", pendingState.get()).put("ticketStopped", stopped)
                .put("workerLaunched", launched).put("trace", trace)
        }
    }

    private fun ignoreScenario(phrase: String): JSONObject {
        val trace = JSONArray()
        return host.fixture("model-ignore").use { h ->
            val calls = AtomicInteger()
            val secondRequest = CountDownLatch(1)
            val release = CountDownLatch(1)
            val boundary = CountDownLatch(1)
            val sawBoth = AtomicReference(false)
            val sourceMessage = AtomicReference<String?>()
            val firstTurnRunning = AtomicReference<Boolean>()
            h.gateway.masterTurn = { request, onEvent ->
                val lastUser = request.messages.lastOrNull { it.role == Role.USER }?.content.orEmpty()
                val prompt = runCatching { JSONObject(lastUser) }.getOrDefault(JSONObject())
                when (calls.getAndIncrement()) {
                    0 -> {
                        firstTurnRunning.set(h.runtime().sessions.running(h.runtime().masterId))
                        accept(onEvent, prompt, "整理卡片")
                    }
                    1 -> {
                        secondRequest.countDown()
                        check(release.await(15, TimeUnit.SECONDS))
                        tool(onEvent, "orchestrator_read", JSONObject().put("resource", "tickets"))
                    }
                    2 -> {
                        val texts = userTexts(request)
                        sawBoth.set(prompt.optString("text") == phrase &&
                            texts.contains("帮我整理卡片") && texts.contains(phrase))
                        boundary.countDown()
                        val open = prompt.optJSONArray("open_tickets") ?: JSONArray()
                        val row = (0 until open.length()).map { open.getJSONObject(it) }
                            .firstOrNull { it.optString("source_message") == "帮我整理卡片" }
                            ?: error("open_tickets did not show the ticket: $prompt")
                        sourceMessage.set(row.optString("source_message"))
                        tool(onEvent, "orchestrator_route", JSONObject().put("decisions", JSONArray().put(JSONObject()
                            .put("kind", "ignore").put("trigger_id", prompt.getString("trigger_id"))
                            .put("reason", "普通追问"))), 0)
                        submit(onEvent, "还在整理，稍等。", 1)
                    }
                    else -> error("unexpected master request")
                }
                true
            }
            h.submit("帮我整理卡片")
            assertTrue("first master turn did not reach its next request", secondRequest.await(15, TimeUnit.SECONDS))
            assertTrue("MJ01 first sentence starts a running master turn", firstTurnRunning.get() == true)
            trace.put(JSONObject().put("event", "MJ01").put("state", "Busy"))
            h.submit(phrase)
            h.await("second sentence saved into the running turn's next step") {
                h.runtime().inbox.messages(h.runtime().masterId, SessionBox.nextStep)
                    .any { it.message().optString("content").contains(phrase) }
            }
            trace.put(JSONObject().put("event", "MJ02").put("state", "QueuedNext"))
            release.countDown()
            assertTrue("second sentence did not reach the next tool boundary", boundary.await(15, TimeUnit.SECONDS))
            assertTrue("MJ03 model request at the next tool boundary contains both sentences", sawBoth.get())
            h.await("follow-up ignored without stopping the ticket") {
                h.assistantRows().any { it.getString("content").contains("还在整理") }
            }
            val ticket = h.tickets().single()
            h.await("original worker starts") { h.gateway.workerRequests.any { it.contains(ticket.id) } }
            trace.put(JSONObject().put("event", "MJ03").put("state", "Seen"))
            assertEquals("帮我整理卡片", sourceMessage.get())
            assertNull("MJ05 the original ticket keeps running", h.runtime().store.tickets.get(ticket.id)?.ended)
            assertEquals(1, h.tickets().size)
            trace.put(JSONObject().put("event", "MJ05").put("state", "Running"))
            return@use JSONObject().put("scenario", "ignore").put("phrase", phrase)
                .put("bothSentences", sawBoth.get()).put("sourceMessage", sourceMessage.get())
                .put("ticketEnded", h.runtime().store.tickets.get(ticket.id)?.ended != null)
                .put("workerStarted", true).put("trace", trace)
        }
    }

    @Test(timeout = 120_000)
    fun modelDecidesStopIgnoreAndDifferentWordingThroughTheSamePath() {
        val stop = stopScenario("stop", "说岔了，忽略")
        val rewording = stopScenario("rewording", "算了别弄了")
        val ignore = ignoreScenario("还有多久")
        assertFalse("stop launches no worker", stop.getBoolean("workerLaunched"))
        assertFalse("rewording launches no worker", rewording.getBoolean("workerLaunched"))
        assertEquals("both withdrawal wordings take the same observed path",
            stop.getJSONArray("trace").toString(), rewording.getJSONArray("trace").toString())
        val evidence = JSONArray().put(stop).put(rewording).put(ignore)
        File("build/request-correction.json").apply { parentFile.mkdirs() }.writeText(evidence.toString())
    }
}
