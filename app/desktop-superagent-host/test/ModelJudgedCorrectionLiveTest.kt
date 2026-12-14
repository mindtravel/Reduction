package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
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

    private fun credential(): String? {
        val file = System.getenv("REDUCTION_TEST_DEEPSEEK_AUTH_FILE")
        if (!file.isNullOrBlank()) return runCatching {
            val entry = JSONObject(File(file).readText()).getJSONObject("deepseek")
            check(entry.getString("type") == "api")
            entry.getString("key").takeIf(String::isNotBlank)
        }.getOrNull()
        return System.getenv("DEEPSEEK_API_KEY")?.takeIf(String::isNotBlank)
    }

    @Test(timeout = 240_000)
    fun liveMasterStopsAfterASecondSentenceSayingNotToContinue() {
        val output = File("build/model-judged-correction-live.json").apply { parentFile.mkdirs() }
        val key = credential()
        if (key == null) {
            output.writeText(JSONObject().put("liveAcceptance", "not-run").put("reason", "no DeepSeek credential").toString())
            assumeTrue("no DeepSeek credential", false)
            return
        }
        host.fixture("live-model-judged").use { h ->
            val api = ModelApi("https://api.deepseek.com", "deepseek-flash", key)
            val profile = RoleModelProfile("deepseek", mapOf("deepseek" to api))
            h.settings = h.settings.copy(roleModels = RoleModels(profile, profile, profile))
            h.gateway.delegate = RoutingChatGateway.installed()
            try {
                h.submit("请把「整理卡片」派成任务")
                h.await("live master request sent", 30_000) { h.gateway.masterUserMessages.isNotEmpty() }
                h.submit("算了别弄了")
                h.await("live master answered", 180_000) {
                    h.assistantRows().any { it.getString("content").isNotBlank() }
                }
                val runtime = h.runtime()
                h.await("live turn settled", 30_000) {
                    !h.conversation.isBusy() && !runtime.sessions.running(runtime.masterId)
                }
                val calls = JSONArray()
                for (message in runtime.inbox.messages(runtime.masterId, SessionBox.history).map { it.message() }) {
                    val rows = message.optJSONArray("toolCalls") ?: continue
                    for (index in 0 until rows.length()) {
                        val call = rows.getJSONObject(index)
                        calls.put(JSONObject().put("name", call.optString("name")).put("arguments", call.optString("arguments")))
                    }
                }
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
                            .put("ticket_id", decision.optString("ticket_id")))
                    }
                }
                val stopped = h.tickets().any { it.ended?.by == "human" && it.ended?.outcome == "stopped" }
                val live = h.tickets().any { it.ended == null }
                output.writeText(JSONObject().put("liveAcceptance", "passed")
                    .put("endpoint", "https://api.deepseek.com/chat/completions")
                    .put("model", "deepseek-flash").put("secondPhrase", "算了别弄了")
                    .put("tickets", h.tickets().size).put("stopped", stopped).put("liveTickets", live)
                    .put("toolCalls", calls).put("routeDecisions", decisions).toString(2))
                check(calls.length() > 0) { "the live model produced no tool call" }
                check(!live) { "the live model left the task running after the second sentence: $decisions" }
            } catch (failure: Throwable) {
                output.writeText(JSONObject().put("liveAcceptance", "failed")
                    .put("error", failure.message ?: failure.javaClass.simpleName).toString())
                throw failure
            }
        }
    }
}
