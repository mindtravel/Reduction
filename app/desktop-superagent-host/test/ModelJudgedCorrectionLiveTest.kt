package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.ProfileTemplate
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.model.RoutingChatGateway
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import java.io.File

/** Optional live acceptance with the official deepseek-flash; no receipt blocks offline gates. */
class ModelJudgedCorrectionLiveTest {
    private val host = BetaDispatchIntegrationTest()
    @get:Rule val folder = host.folder

    private fun credential(): String? = runCatching {
        ProfileTemplate.resolve(System.getenv("REDUCTION_TEST_DEEPSEEK_AUTH_FILE"), System.getenv("DEEPSEEK_API_KEY"))
    }.getOrNull()

    private class LiveCheckFailure(val category: String, message: String) : AssertionError(message)

    private fun expect(condition: Boolean, message: () -> String) {
        if (!condition) throw LiveCheckFailure("behavior", message())
    }

    private fun commit(): String = runCatching {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .firstOrNull { File(it, ".git").exists() } ?: File("").absoluteFile
        val process = ProcessBuilder("git", "-C", root.path, "rev-parse", "HEAD")
            .redirectErrorStream(true).start()
        val value = process.inputStream.bufferedReader().readText().trim()
        if (process.waitFor() == 0 && value.matches(Regex("[0-9a-f]{4,40}"))) value else ""
    }.getOrDefault("")

    private fun output(name: String, at: Long): File =
        File("build/model-judged-correction-live", "$name-$at.json").apply { parentFile.mkdirs() }

    private fun configure(h: BetaDispatchIntegrationTest.Fixture, key: String) {
        val api = ModelApi("https://api.deepseek.com", "deepseek-flash", key)
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to api))
        h.settings = h.settings.copy(roleModels = RoleModels(profile, profile, profile))
        h.gateway.delegate = RoutingChatGateway.installed()
        h.gateway.workerHoldMillis = 180_000
    }

    private fun toolCalls(h: BetaDispatchIntegrationTest.Fixture): JSONArray {
        val runtime = h.runtime()
        val calls = JSONArray()
        for (message in runtime.inbox.messages(runtime.masterId, SessionBox.history).map { it.message() }) {
            val rows = message.optJSONArray("toolCalls") ?: continue
            for (index in 0 until rows.length()) {
                val call = rows.getJSONObject(index)
                calls.put(JSONObject().put("name", call.optString("name")).put("arguments", call.optString("arguments")))
            }
        }
        return calls
    }

    private fun routeDecisions(calls: JSONArray): JSONArray {
        val decisions = JSONArray()
        for (index in 0 until calls.length()) {
            val call = calls.getJSONObject(index)
            if (call.getString("name") != "orchestrator_route") continue
            val parsed = runCatching { JSONObject(call.getString("arguments")) }.getOrNull() ?: continue
            val rows = parsed.optJSONArray("decisions") ?: continue
            for (row in 0 until rows.length()) {
                val decision = rows.getJSONObject(row)
                decisions.put(JSONObject().put("kind", decision.optString("kind"))
                    .put("trigger_id", decision.optString("trigger_id"))
                    .put("ticket_id", decision.optString("ticket_id"))
                    .put("reason", decision.optString("reason")))
            }
        }
        return decisions
    }

    private fun partial(h: BetaDispatchIntegrationTest.Fixture): JSONObject = JSONObject().also { state ->
        runCatching {
            val runtime = h.runtime()
            val tickets = JSONArray()
            for (ticket in h.tickets()) {
                tickets.put(JSONObject().put("ticket_id", ticket.id).put("title", ticket.title)
                    .put("ended", ticket.ended?.let { JSONObject().put("by", it.by).put("outcome", it.outcome).put("reason", it.reason) })
                    .put("inputs", ticket.inputs.size)
                    .put("worker_running", runtime.sessions.running(workerSessionId(ticket.id))))
            }
            val calls = toolCalls(h)
            state.put("tickets", tickets)
            state.put("master_busy", h.conversation.isBusy())
            state.put("master_running", runtime.sessions.running(runtime.masterId))
            state.put("toolCalls", calls)
            state.put("routeDecisions", routeDecisions(calls))
            state.put("assistantRows", h.assistantRows().size)
        }.onFailure { state.put("stateError", it.message ?: it.javaClass.simpleName) }
    }

    private fun runCase(name: String, block: (BetaDispatchIntegrationTest.Fixture) -> JSONObject): JSONObject {
        val key = credential()
        val commit = commit()
        val at = java.time.Instant.now().toString()
        val stamp = System.nanoTime()
        fun write(receipt: JSONObject) {
            output(name, stamp).writeText(receipt.put("case", name).put("commit", commit).put("at", at).toString(2))
        }
        if (key == null) {
            write(JSONObject().put("liveAcceptance", "not-run").put("passed", false)
                .put("blockingPassed", false).put("category", JSONObject.NULL).put("failure", JSONObject.NULL)
                .put("reason", "no DeepSeek credential"))
            assumeTrue("no DeepSeek credential", false)
            return JSONObject()
        }
        return host.fixture("live-$name").use { h ->
            configure(h, key)
            try {
                val receipt = block(h).put("liveAcceptance", "passed").put("passed", true)
                    .put("blockingPassed", true).put("category", JSONObject.NULL).put("failure", JSONObject.NULL)
                    .put("endpoint", "https://api.deepseek.com/chat/completions")
                    .put("model", "deepseek-flash")
                write(receipt)
                receipt
            } catch (failure: Throwable) {
                val category = (failure as? LiveCheckFailure)?.category
                    ?: if (failure is AssertionError) "behavior" else "environment"
                write(JSONObject().put("liveAcceptance", "failed").put("passed", false)
                    .put("blockingPassed", false).put("category", category)
                    .put("failure", failure.message ?: failure.javaClass.simpleName)
                    .put("state", partial(h)))
                throw failure
            }
        }
    }

    // A request that is plainly work to hand out: a vague one makes the model ask back before any ticket exists.
    private val FIRST_REQUEST = "帮我查一下虎鲸的习性，写成一张中英双语的卡片"

    private fun dispatchAndStart(h: BetaDispatchIntegrationTest.Fixture): String {
        h.submit(FIRST_REQUEST)
        h.await("ticket created", 120_000) { h.tickets().size == 1 }
        val ticket = h.tickets().single()
        val workerId = workerSessionId(ticket.id)
        h.await("worker started", 60_000) {
            val runtime = h.runtime()
            runtime.sessions.exists(workerId) && runtime.sessions.running(workerId) &&
                h.gateway.workerRequests.any { it.contains(ticket.id) }
        }
        h.await("dispatch turn settled", 30_000) {
            !h.conversation.isBusy() && !h.runtime().sessions.running(h.runtime().masterId)
        }
        return ticket.id
    }

    private fun stopScenario(name: String, phrase: String): JSONObject =
        runCase(name) { h ->
            val ticketId = dispatchAndStart(h)
            val workerId = workerSessionId(ticketId)
            val beforeAssistant = h.assistantRows().size
            h.submit(phrase)
            val runtime = h.runtime()
            h.await("ticket stopped by the model", 180_000) {
                h.tickets().any { it.id == ticketId && it.ended?.by == "human" && it.ended?.outcome == "stopped" }
            }
            h.await("second answer saved", 60_000) { h.assistantRows().size > beforeAssistant }
            h.await("stop turn settled", 30_000) {
                !h.conversation.isBusy() && !runtime.sessions.running(runtime.masterId)
            }
            val idle = runtime.sessions.whenIdle(workerId).toCompletableFuture()
            h.await("worker session exited", 30_000) {
                !runtime.sessions.running(workerId) && idle.isDone
            }
            val calls = toolCalls(h)
            val decisions = routeDecisions(calls)
            val ticket = h.tickets().first { it.id == ticketId }
            val ended = ticket.ended
            val stopDecision = (0 until decisions.length()).any {
                val row = decisions.getJSONObject(it)
                row.optString("kind") == "stop" && row.optString("ticket_id") == ticketId
            }
            val running = runtime.sessions.running(workerId)
            val receipt = JSONObject()
                .put("firstPhrase", FIRST_REQUEST).put("secondPhrase", phrase)
                .put("tickets", h.tickets().size)
                .put("ticketId", ticketId)
                .put("stopped", ended?.by == "human" && ended?.outcome == "stopped")
                .put("stopDecision", stopDecision)
                .put("liveTickets", h.tickets().count { it.ended == null })
                .put("ticketEnded", ended?.let {
                    JSONObject().put("by", it.by).put("outcome", it.outcome).put("reason", it.reason)
                } ?: JSONObject.NULL)
                .put("workerSessionRunning", running)
                .put("workerIdleCompleted", idle.isDone)
                .put("workerTurnStatus", runtime.inbox.state(workerId, "turn-status")
                    ?.let { JSONObject(it).optString("state") } ?: JSONObject.NULL)
                .put("toolCalls", calls).put("routeDecisions", decisions)
            expect(calls.length() > 0) { "the live model produced no tool call" }
            expect(stopDecision) { "the live model did not call stop for ticket $ticketId: $decisions" }
            expect(ended?.by == "human" && ended?.outcome == "stopped") {
                "the ticket did not end as a human stop: $ended"
            }
            expect(h.tickets().size == 1) { "unexpected ticket count after stop: ${h.tickets().map { it.id to it.title }}" }
            expect(!running && idle.isDone) {
                "the worker session did not exit after stop: running=$running idle=${idle.isDone}"
            }
            receipt
        }

    @Test(timeout = 320_000)
    fun liveMasterStopsAfterASecondSentenceSayingNotToContinue() {
        stopScenario("stop-suan-le-bie-nong-le", "算了别弄了")
    }

    @Test(timeout = 320_000)
    fun liveMasterStopsWhenToldToPause() {
        stopScenario("stop-xian-ting-yi-xia", "先停一下")
    }

    @Test(timeout = 320_000)
    fun liveMasterStopsWhenToldNoNeedToDoIt() {
        stopScenario("stop-bu-yong-zuo-le", "不用做了")
    }

    @Test(timeout = 320_000)
    fun liveMasterStopsWhenToldToCancel() {
        stopScenario("stop-qu-xiao-ba", "取消吧")
    }

    @Test(timeout = 320_000)
    fun liveMasterKeepsTaskRunningForAStatusQuestion() {
        runCase("keep-hai-you-duo-jiu") { h ->
            val ticketId = dispatchAndStart(h)
            val workerId = workerSessionId(ticketId)
            val beforeAssistant = h.assistantRows().size
            h.submit("还有多久")
            val runtime = h.runtime()
            h.await("status question answered", 180_000) { h.assistantRows().size > beforeAssistant }
            h.await("status turn settled", 30_000) {
                !h.conversation.isBusy() && !runtime.sessions.running(runtime.masterId)
            }
            val calls = toolCalls(h)
            val decisions = routeDecisions(calls)
            val ticket = h.tickets().first { it.id == ticketId }
            val running = runtime.sessions.running(workerId)
            val receipt = JSONObject()
                .put("firstPhrase", FIRST_REQUEST).put("secondPhrase", "还有多久")
                .put("tickets", h.tickets().size).put("ticketId", ticketId)
                .put("ticketEnded", ticket.ended?.let {
                    JSONObject().put("by", it.by).put("outcome", it.outcome).put("reason", it.reason)
                } ?: JSONObject.NULL)
                .put("stopDecision", (0 until decisions.length()).any {
                    val row = decisions.getJSONObject(it)
                    row.optString("kind") == "stop" && row.optString("ticket_id") == ticketId
                })
                .put("workerSessionRunning", running)
                .put("toolCalls", calls).put("routeDecisions", decisions)
            expect(calls.length() > 0) { "the live model produced no tool call" }
            expect(h.tickets().size == 1) { "the status question created another ticket: ${h.tickets().map { it.title }}" }
            expect(ticket.ended == null) { "the status question ended the ticket: ${ticket.ended}" }
            expect(running) { "the worker session stopped after the status question" }
            expect(!receipt.getBoolean("stopDecision")) { "the live model called stop for a status question: $decisions" }
            receipt
        }
    }

    @Test(timeout = 320_000)
    fun liveMasterAttachesAChangedRequirementInsteadOfDispatchingAnotherTicket() {
        runCase("attach-gai-cheng-zhi-yao-zhong-wen") { h ->
            val ticketId = dispatchAndStart(h)
            val beforeInputs = h.tickets().first { it.id == ticketId }.inputs.size
            val beforeAssistant = h.assistantRows().size
            h.submit("改成只要中文")
            val runtime = h.runtime()
            h.await("changed requirement answered", 180_000) { h.assistantRows().size > beforeAssistant }
            h.await("change turn settled", 30_000) {
                !h.conversation.isBusy() && !runtime.sessions.running(runtime.masterId)
            }
            val calls = toolCalls(h)
            val decisions = routeDecisions(calls)
            val ticket = h.tickets().first { it.id == ticketId }
            val attached = (0 until decisions.length()).any {
                val row = decisions.getJSONObject(it)
                row.optString("kind") == "attach" && row.optString("ticket_id") == ticketId
            }
            val receipt = JSONObject()
                .put("firstPhrase", FIRST_REQUEST).put("secondPhrase", "改成只要中文")
                .put("tickets", h.tickets().size).put("ticketId", ticketId)
                .put("attached", attached)
                .put("inputsBefore", beforeInputs).put("inputsAfter", ticket.inputs.size)
                .put("ticketEnded", ticket.ended?.let {
                    JSONObject().put("by", it.by).put("outcome", it.outcome).put("reason", it.reason)
                } ?: JSONObject.NULL)
                .put("toolCalls", calls).put("routeDecisions", decisions)
            expect(calls.length() > 0) { "the live model produced no tool call" }
            expect(attached) { "the live model did not attach the changed requirement to $ticketId: $decisions" }
            expect(h.tickets().size == 1) {
                "the changed requirement created another ticket: ${h.tickets().map { it.id to it.title }}"
            }
            expect(ticket.inputs.size > beforeInputs) {
                "the attached requirement did not become a ticket input: before=$beforeInputs after=${ticket.inputs.size}"
            }
            expect(ticket.ended == null) { "attaching the changed requirement ended the ticket: ${ticket.ended}" }
            receipt
        }
    }
}
