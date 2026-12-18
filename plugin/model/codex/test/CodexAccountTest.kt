package com.mindtravel.reduction.plugin.model.codex

import com.mindtravel.reduction.runtime.api.QuotaExhaustedException
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.model.ModelAccount
import com.mindtravel.reduction.runtime.model.UsageWindow
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.time.Instant

class CodexAccountTest {
    /** An in-memory App Server: each request is answered by [reply]; [pushed] lines come first. */
    private class Server(pushed: List<JSONObject> = emptyList(), val reply: (String, JSONObject) -> JSONObject?) {
        val lines = ArrayDeque(pushed.map(JSONObject::toString))
        val methods = mutableListOf<String>()
        val wire = CodexWire({ lines.removeFirstOrNull() }) { message ->
            val method = message.optString("method")
            if (message.has("id") && method.isNotEmpty()) {
                methods += method
                reply(method, message.optJSONObject("params") ?: JSONObject())?.let { lines.addLast(JSONObject().put("id", message.get("id")).put("result", it).toString()) }
                    ?: lines.addLast(JSONObject().put("id", message.get("id")).put("error", JSONObject().put("code", -32601).put("message", "unknown")).toString())
            }
        }
    }

    private val limits = JSONObject("""{"rateLimits":{"planType":"pro",
        "primary":{"usedPercent":32,"windowDurationMins":300,"resetsAt":1767340800},
        "secondary":{"usedPercent":10,"windowDurationMins":10080,"resetsAt":null}},"ordinaryUsageAllowed":true}""")

    @Test fun planAndUsageComeFromTheTwoReadOnlyMethods() {
        val server = Server { method, params ->
            when (method) {
                "account/read" -> JSONObject("""{"account":{"type":"chatgpt","email":"fixture@example.invalid","planType":"pro"},"requiresOpenaiAuth":true}""")
                "account/rateLimits/read" -> limits.also { assertTrue(params.getBoolean("excludeResetCreditDetails")) }
                else -> null
            }
        }
        assertEquals(ModelAccount(plan = "ChatGPT Pro", windows = listOf(UsageWindow(32, 1767340800, "5 小时"), UsageWindow(10, null, "每周"))),
            server.wire.account())
        assertEquals(listOf("account/read", "account/rateLimits/read"), server.methods)
        // The email is never part of what is shown.
        assertTrue("fixture@" !in server.wire.account().toString())
    }

    @Test fun anAppServerWithoutUsageStillShowsThePlan() {
        val server = Server { method, _ -> if (method == "account/read") JSONObject("""{"account":{"type":"chatgpt","email":null,"planType":"prolite"}}""") else null }
        assertEquals(ModelAccount(plan = "ChatGPT Pro Lite"), server.wire.account())
    }

    @Test fun plansAndWindowsReadPlainly() {
        assertEquals("", CodexAccount.plan(JSONObject("""{"type":"apiKey"}""")))
        assertEquals("", CodexAccount.plan(JSONObject("""{"type":"chatgpt","planType":"unknown"}""")))
        assertEquals("ChatGPT Self Serve Business Usage Based", CodexAccount.plan(JSONObject("""{"type":"chatgpt","planType":"self_serve_business_usage_based"}""")))
        assertEquals(listOf("1 天", "90 分钟", ""), CodexAccount.windows(JSONObject("""{"primary":{"usedPercent":1,"windowDurationMins":1440},
            "secondary":{"usedPercent":2,"windowDurationMins":90}}""")).map { it.label } +
            CodexAccount.windows(JSONObject("""{"primary":{"usedPercent":3}}""")).map { it.label })
        assertTrue(CodexAccount.account(null, JSONObject("""{"rateLimits":{"rateLimitReachedType":"rate_limit_reached"}}""")).exhausted)
    }

    private fun turn(vararg pushed: JSONObject): Throwable {
        val server = Server(pushed.toList()) { _, _ -> null }
        try { server.wire.awaitTurnAction("thread-1", "turn-1", emptySet()); fail("the turn must stop") }
        catch (failure: ModelFailure) { return failure }
        error("unreachable")
    }

    @Test fun aUsedUpPlanStopsWithWhenItComesBack() {
        val full = JSONObject().put("method", "account/rateLimits/updated").put("params", JSONObject("""{"rateLimits":{
            "primary":{"usedPercent":100,"windowDurationMins":300,"resetsAt":1767340800},
            "secondary":{"usedPercent":40,"windowDurationMins":10080,"resetsAt":1767900000}}}"""))
        val error = JSONObject().put("method", "error").put("params", JSONObject("""{"threadId":"thread-1","turnId":"turn-1","willRetry":false,
            "error":{"message":"You've hit your usage limit.","codexErrorInfo":"usageLimitExceeded"}}"""))
        val failure = turn(full, error)
        val quota = failure.cause as QuotaExhaustedException
        assertEquals(QuotaExhaustedException.Kind.USAGE, quota.kind)
        assertEquals(Instant.ofEpochSecond(1767340800), quota.resetsAt)
        assertEquals(quota.message, failure.message)
        assertTrue(failure.message!!.startsWith("ChatGPT 订阅 额度已用完，已停止。预计 "))
    }

    @Test fun aFailedTurnWithTheUsageCodeStopsTooAndOtherFailuresStayGeneral() {
        val completed = JSONObject().put("method", "turn/completed").put("params", JSONObject("""{"threadId":"thread-1","turn":{"id":"turn-1",
            "status":"failed","error":{"message":"limit","codexErrorInfo":"usageLimitExceeded"}}}"""))
        val quota = turn(completed).cause as QuotaExhaustedException
        assertNull(quota.resetsAt)
        val other = JSONObject().put("method", "error").put("params", JSONObject("""{"willRetry":false,
            "error":{"message":"busy","codexErrorInfo":"serverOverloaded"}}"""))
        val general = turn(other)
        assertNull(general.cause)
        assertEquals("Codex 请求失败", general.message)
    }
}
