package com.mindtravel.reduction.plugin.model.deepseek.search


import com.mindtravel.reduction.runtime.api.model.SearchResult
import com.mindtravel.reduction.plugin.model.deepseek.search.DeepSeekSearchApi

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.HttpStatusException
import com.mindtravel.reduction.runtime.http.DeepSeekHttp
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/** docs/plugin/tool/search.md: SC05 is a valid empty result; SC06 rejects protocol failures. */
class DeepSeekSearchProtocolTest {
    @Test fun sc05ExplicitEmptyResultsAreSuccessful() {
        assertEquals(emptyList<SearchResult>(), exchange(200, """{"results":[]}""").getOrThrow())
    }

    @Test fun sc04ValidResultsReachTheCaller() {
        val result = exchange(200, """{"results":[{"title":"Fixture title","url":"https://example.invalid/source","summary":"Fixture summary"}]}""").getOrThrow()
        assertEquals(listOf(SearchResult("Fixture title", "https://example.invalid/source", "Fixture summary")), result)
    }

    @Test fun sc04ThePageTextComesWithAResultWhenTheServiceReadIt() {
        val result = exchange(200, """{"results":[{"title":"T","url":"https://example.invalid/a","summary":"S","content":" page text \n second line "},{"title":"U","url":"https://example.invalid/b","summary":"S2","content":""}]}""").getOrThrow()
        assertEquals("page text \n second line", result[0].content)
        assertEquals("", result[1].content)
    }

    @Test fun sc06MissingResultsMustBeRejected() {
        requireProtocolFailure(exchange(200, "{}"), "missing results")
    }

    @Test fun sc06NonArrayResultsMustBeRejected() {
        requireProtocolFailure(exchange(200, """{"results":"not-an-array"}"""), "non-array results")
    }

    @Test fun sc06Http401CannotBecomeEmptySuccess() {
        val outcome = exchange(401, """{"error":{"message":"fixture denied"}}""")
        val failure = outcome.exceptionOrNull()
        assertTrue("SC06: HTTP 401 must remain a typed HTTP failure; actual=$outcome", failure is HttpStatusException)
        assertEquals(401, (failure as HttpStatusException).status)
    }

    private fun requireProtocolFailure(outcome: Result<List<SearchResult>>, description: String) {
        val failure = outcome.exceptionOrNull()
        assertTrue("docs/plugin/tool/search.md SC06: $description must fail, not become an empty success; actual=$outcome",
            failure is ApiException && failure !is HttpStatusException)
    }

    private data class Request(val method: String, val path: String, val authorization: String?, val body: String)

    private fun exchange(status: Int, responseBody: String): Result<List<SearchResult>> {
        JSONObject(responseBody) // All fixtures are syntactically valid JSON, including the malformed search envelopes.
        val sentinel = "search-protocol-fixture-key"
        val request = AtomicReference<Request>()
        val handlerFailure = AtomicReference<Throwable>()
        val count = AtomicInteger()
        val sent = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false)
            .callTimeout(5, TimeUnit.SECONDS).build()
        server.createContext("/") { connection ->
            try {
                count.incrementAndGet()
                request.set(Request(connection.requestMethod, connection.requestURI.toString(),
                    connection.requestHeaders.getFirst("Authorization"),
                    connection.requestBody.use { String(it.readBytes(), Charsets.UTF_8) }))
                val bytes = responseBody.toByteArray(Charsets.UTF_8)
                connection.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
                connection.sendResponseHeaders(status, bytes.size.toLong())
                connection.responseBody.use { it.write(bytes) }
            } catch (failure: Throwable) {
                handlerFailure.set(failure)
            } finally {
                connection.close()
                sent.countDown()
            }
        }
        server.start()
        try {
            val api = DeepSeekSearchApi(DeepSeekHttp(client, "http://127.0.0.1:${server.address.port}"))
            val outcome = runCatching { api.search(sentinel, "protocol fixture", 3) }
            assertTrue("HTTP fixture did not finish sending its response", sent.await(5, TimeUnit.SECONDS))
            assertNull("HTTP fixture failed", handlerFailure.get())
            assertEquals("The real adapter must issue exactly one request", 1, count.get())
            val actual = requireNotNull(request.get())
            assertEquals("POST", actual.method)
            assertEquals("/v1/tools/search", actual.path)
            assertEquals("Bearer $sentinel", actual.authorization)
            assertTrue("Unexpected search request: ${actual.body}", JSONObject(actual.body).similar(
                JSONObject().put("query", "protocol fixture").put("count", 3).put("need_content", true)))
            println("Search protocol HTTP receipt: POST ${actual.path}, count=${count.get()}, status=$status, response=$responseBody")
            return outcome
        } finally {
            server.stop(0)
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdownNow()
        }
    }
}
