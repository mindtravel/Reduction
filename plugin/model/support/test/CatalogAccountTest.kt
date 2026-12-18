package com.mindtravel.reduction.plugin.model.support

import com.mindtravel.reduction.runtime.api.QuotaExhaustedException
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.runtime.chat.TestChatCallbacks
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.mindtravel.reduction.runtime.model.AccountBalance
import com.mindtravel.reduction.runtime.model.AccountTarget
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.model.ModelAccount
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class CatalogAccountTest {
    private val key = "fixture-auth"
    // A provider whose catalogue row declares a balance read; the test names no vendor.
    private val provider = requireNotNull(ModelPlugins.providers.firstOrNull { it.balance != null }) { "需要一个声明了余额查询的目录行" }
    private val query = requireNotNull(provider.balance)

    private fun client(seen: MutableList<Request> = mutableListOf(), status: Int = 200, body: String = "") =
        OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request(); seen += request
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("fixture")
                .body(body.toResponseBody("application/json".toMediaType())).build()
        }.build()

    // The documented answer of GET /user/balance, field for field.
    private val documented = """{"is_available":true,"balance_infos":[{"currency":"CNY","total_balance":"110.00",
        "granted_balance":"10.00","topped_up_balance":"100.00"}]}"""

    @Test fun aDeclaredBalanceIsReadWithTheRolesKeyFromTheDeclaredAddress() {
        val seen = mutableListOf<Request>()
        val account = catalogAccount(AccountTarget(provider.id, provider.defaultBaseUrl, key), client(seen, body = documented))
        assertEquals(ModelAccount(balances = listOf(AccountBalance("110.00", "CNY"))), account)
        assertEquals(1, seen.size)
        assertEquals(query.url, seen.single().url.toString())
        assertEquals("GET", seen.single().method)
        assertEquals("Bearer $key", seen.single().header("Authorization"))
    }

    @Test fun severalCurrenciesAndAnUnavailableAccountAreKept() {
        val answer = JSONObject("""{"is_available":false,"balance_infos":[{"currency":"CNY","total_balance":"0.00"},
            {"currency":"USD","total_balance":"1.5"},{"currency":"USD","total_balance":"n/a"}]}""")
        assertEquals(ModelAccount(listOf(AccountBalance("0.00", "CNY"), AccountBalance("1.5", "USD")), exhausted = true),
            balanceAnswer(query, answer))
    }

    @Test fun aSingleObjectAnswerNeedsNoList() {
        val flat = ModelPlugins.BalanceQuery("https://fixture.invalid/balance", amount = "credits")
        assertEquals(ModelAccount(listOf(AccountBalance("42", ""))), balanceAnswer(flat, JSONObject("""{"credits":42}""")))
        assertNull(balanceAnswer(flat, JSONObject("""{"other":1}""")))
    }

    @Test fun nothingKnownIsNullAndNeverAnError() {
        val target = AccountTarget(provider.id, provider.defaultBaseUrl, key)
        assertNull("An unexpected answer shows nothing", catalogAccount(target, client(body = """{"unexpected":true}""")))
        assertNull("A refusal shows nothing", catalogAccount(target, client(status = 401, body = "{}")))
        assertNull("Text that is not JSON shows nothing", catalogAccount(target, client(body = "<html>")))
        val offline = OkHttpClient.Builder().addInterceptor { throw IOException("offline") }.build()
        assertNull("A network failure shows nothing", catalogAccount(target, offline))
    }

    @Test fun theKeyIsNeverSentForAnotherAddressOrACustomEntry() {
        val seen = mutableListOf<Request>()
        assertNull(catalogAccount(AccountTarget(provider.id, "https://gateway.invalid/v1", key), client(seen, body = documented)))
        assertNull(catalogAccount(AccountTarget("ext-custom-entry", "https://gateway.invalid/v1", key), client(seen, body = documented)))
        assertNull(catalogAccount(AccountTarget(provider.id, provider.defaultBaseUrl, ""), client(seen, body = documented)))
        assertTrue(seen.isEmpty())
        assertFalse(AccountTarget(provider.id, "", key).toString().contains(key))
    }

    @Test fun http402StopsWithTheProvidersNameAndIsNotRetried() {
        val seen = mutableListOf<Request>()
        val refusal = """{"error":{"message":"Insufficient Balance","type":"unknown_error","param":null,"code":"invalid_request_error"}}"""
        val gateway = CompletionsGateway(ModelHttp(client(seen, 402, refusal), provider.defaultBaseUrl))
        val request = ChatRequest(key, provider.defaultModel, listOf(ChatMessage(Role.USER, "fixture")), emptyList(), modelPlugin = provider.id)
        var failed: String? = null
        try {
            ChatSession(gateway).run(request, ToolRegistry(emptyList()), object : TestChatCallbacks() {
                override fun onFailed(message: String) { failed = message }
            })
        } catch (failure: QuotaExhaustedException) { failed = failure.message }
        val expected = QuotaExhaustedException.sentence(provider.name, QuotaExhaustedException.Kind.BALANCE, null)
        assertEquals("${provider.name} 余额不足，已停止。充值后可继续。", expected)
        assertEquals(expected, failed)
        assertEquals("A used-up balance is asked once, never retried", 1, seen.size)
    }

    @Test fun otherRefusalsPassThroughUnchanged() {
        val failure = com.mindtravel.reduction.runtime.api.HttpStatusException(401, "fixture")
        assertTrue(quotaFailure(failure, provider.id, "fixture.invalid") === failure)
        val custom = quotaFailure(com.mindtravel.reduction.runtime.api.HttpStatusException(402, "fixture"), "ext-custom-entry", "gateway.invalid")
        assertEquals("gateway.invalid 余额不足，已停止。充值后可继续。", custom.message)
    }

    @Test fun aUsageSentenceSaysWhenItComesBack() {
        val zone = java.time.ZoneId.of("Asia/Shanghai")
        val now = java.time.ZonedDateTime.of(2026, 1, 2, 9, 0, 0, 0, zone).toInstant()
        val today = java.time.ZonedDateTime.of(2026, 1, 2, 16, 0, 0, 0, zone).toInstant()
        val later = java.time.ZonedDateTime.of(2026, 1, 5, 8, 30, 0, 0, zone).toInstant()
        val usage = QuotaExhaustedException.Kind.USAGE
        assertEquals("ChatGPT 订阅 额度已用完，已停止。预计 16:00 恢复。", QuotaExhaustedException.sentence("ChatGPT 订阅", usage, today, zone, now))
        assertEquals("ChatGPT 订阅 额度已用完，已停止。预计 1月5日 08:30 恢复。", QuotaExhaustedException.sentence("ChatGPT 订阅", usage, later, zone, now))
        assertEquals("模型服务 额度已用完，已停止。额度恢复后可继续。", QuotaExhaustedException.sentence("", usage, null, zone, now))
    }
}
