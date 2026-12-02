package com.mindtravel.reduction.plugin.model.adapters.search

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.model.adapters.DeepSeekHttp
import com.mindtravel.reduction.runtime.api.search.SearchFailureCode
import com.mindtravel.reduction.runtime.api.search.SearchProviderBinding
import com.mindtravel.reduction.runtime.api.search.SearchProviderDescriptor
import com.mindtravel.reduction.runtime.api.search.SearchProviderOutcome
import com.mindtravel.reduction.runtime.api.search.SearchProviderRegistry
import com.mindtravel.reduction.runtime.api.search.SearchRequest
import com.mindtravel.reduction.runtime.api.search.SearchSendProgress
import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.CancellationException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** docs/plugin/tool/search.md SC03-SC06, SE01-SE02 for the production DeepSeek adapter. */
class DeepSeekSearchProviderTest {
    private val sentinel = "SEARCH_SENTINEL_BOUND"
    private val voiceSentinel = "VOICE_SENTINEL_UNBOUND"

    private data class Captured(val method: String, val path: String, val authorization: String?, val body: String)
    private data class Reply(val status: Int, val body: String = "", val headers: Map<String, String> = emptyMap())

    private class Fixture : AutoCloseable {
        val requests = CopyOnWriteArrayList<Captured>()
        @Volatile var handler: (Captured) -> Reply = { Reply(200, """{"results":[]}""") }
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)

        val baseUrl: String get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { exchange ->
                val request = Captured(
                    exchange.requestMethod,
                    exchange.requestURI.toString(),
                    exchange.requestHeaders.getFirst("Authorization"),
                    exchange.requestBody.use { String(it.readBytes(), Charsets.UTF_8) }
                )
                requests += request
                val reply = try {
                    handler(request)
                } catch (_: Throwable) {
                    Reply(500, """{"error":{"message":"fixture failure"}}""")
                }
                try {
                    reply.headers.forEach { (name, value) -> exchange.responseHeaders.set(name, value) }
                    if (!exchange.responseHeaders.containsKey("Content-Type"))
                        exchange.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
                    val bytes = reply.body.toByteArray(Charsets.UTF_8)
                    exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                } catch (_: Throwable) {
                    // A cancelled client may close the socket before this fixture replies.
                } finally {
                    exchange.close()
                }
            }
            server.start()
        }

        override fun close() = server.stop(0)
    }

    private fun binding(
        endpoint: String,
        credential: String? = sentinel,
        cancellation: CancelSignal? = null,
        onProgress: (SearchSendProgress) -> Unit = {}
    ) = SearchProviderBinding(
        descriptor = DeepSeekSearchProviderFactory.DESCRIPTOR,
        endpoint = endpoint,
        credential = credential?.let { value -> { value } },
        bindingVersion = "fixture-binding-version",
        callId = "call-fixture",
        cancellation = cancellation,
        progress = onProgress
    )

    private fun assertProtocolFailure(outcome: SearchProviderOutcome, description: String) {
        assertTrue("$description must be rejected, actual=$outcome", outcome is SearchProviderOutcome.Failed)
        assertEquals(SearchFailureCode.INVALID_RESPONSE, (outcome as SearchProviderOutcome.Failed).code)
    }

    @Test fun descriptorIsExplicitSearchProviderWithCredential() {
        val descriptor = DeepSeekSearchProviderFactory.DESCRIPTOR
        assertEquals("deepseek", descriptor.id)
        assertEquals("search", descriptor.purpose)
        assertEquals(1, descriptor.protocolVersion)
        assertTrue(descriptor.credentialRequired)
        assertTrue(descriptor.endpointSchemes.contains("https"))
        assertNotEquals("", descriptor.instance)

        val factory = DeepSeekSearchProviderFactory()
        val registry = SearchProviderRegistry(listOf(factory))
        assertTrue(registry.installed("deepseek"))
        assertSame(factory, registry.factory("deepseek"))
        assertNull(registry.factory("other"))
    }

    @Test fun sendsOnlyTheBoundCredentialToTheBoundEndpoint() {
        Fixture().use { fixture ->
            fixture.handler = {
                Reply(200, """{"results":[{"title":"Fixture title","url":"https://example.invalid/a","summary":"Fixture summary"}]}""")
            }
            var progress = SearchSendProgress()
            val bound = binding(fixture.baseUrl, onProgress = { progress = it })
            val outcome = DeepSeekSearchProviderFactory().bind(bound).search(SearchRequest("fixture query", 3), bound)

            assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Received)
            val received = outcome as SearchProviderOutcome.Received
            assertEquals("Fixture title", received.results.single().title)
            assertEquals(1, fixture.requests.size)
            val sent = fixture.requests.single()
            assertEquals("POST", sent.method)
            assertEquals("/v1/tools/search", sent.path)
            assertEquals("Bearer $sentinel", sent.authorization)
            assertFalse("voice key must never be sent", sent.authorization.orEmpty().contains(voiceSentinel))
            assertTrue(JSONObject(sent.body).similar(JSONObject()
                .put("query", "fixture query").put("count", 3).put("need_content", false)))
            assertTrue(progress.requestSent)
            assertEquals("observed body bytes, not planned payload size",
                sent.body.toByteArray(Charsets.UTF_8).size.toLong(), requireNotNull(progress.bytesSent))
            assertTrue(progress.responseStarted)
            assertFalse(progress.remoteWithdrawal)
        }
    }

    @Test fun explicitEmptyResultsAreReceivedAsEmptyNotFailure() {
        Fixture().use { fixture ->
            fixture.handler = { Reply(200, """{"results":[]}""") }
            val bound = binding(fixture.baseUrl)
            val outcome = DeepSeekSearchProviderFactory().bind(bound).search(SearchRequest("empty", 5), bound)
            assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Received)
            assertTrue((outcome as SearchProviderOutcome.Received).results.isEmpty())
        }
    }

    @Test fun validResultKeepsUrlFallbackForMissingTitleAndSummary() {
        Fixture().use { fixture ->
            fixture.handler = { Reply(200, """{"results":[{"url":"https://example.invalid/fallback"}]}""") }
            val bound = binding(fixture.baseUrl)
            val outcome = DeepSeekSearchProviderFactory().bind(bound)
                .search(SearchRequest("fallback", 3), bound)
            assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Received)
            val result = (outcome as SearchProviderOutcome.Received).results.single()
            assertEquals("https://example.invalid/fallback", result.title)
            assertEquals("https://example.invalid/fallback", result.url)
            assertEquals("", result.summary)
        }
    }

    @Test fun missingAndNonArrayResultsAreProtocolFailures() {
        Fixture().use { fixture ->
            val bound = binding(fixture.baseUrl)
            val adapter = DeepSeekSearchProviderFactory().bind(bound)

            fixture.handler = { Reply(200, "{}") }
            assertProtocolFailure(adapter.search(SearchRequest("missing", 3), bound), "missing results")

            fixture.handler = { Reply(200, """{"results":"not-an-array"}""") }
            assertProtocolFailure(adapter.search(SearchRequest("non-array", 3), bound), "non-array results")

            fixture.handler = { Reply(200, "not json") }
            assertProtocolFailure(adapter.search(SearchRequest("malformed", 3), bound), "malformed json")

            val malformedEntries = linkedMapOf(
                "null element" to """{"results":[null]}""",
                "missing url" to """{"results":[{"title":"x"}]}""",
                "non-object element" to """{"results":[42]}""",
                "empty object" to """{"results":[{}]}"""
            )
            for ((description, payload) in malformedEntries) {
                fixture.handler = { Reply(200, payload) }
                assertProtocolFailure(adapter.search(SearchRequest("bad element", 3), bound), description)
            }
        }
    }

    @Test fun httpAuthAndRateLimitErrorsKeepTypedCodesAndRedactTheCredential() {
        Fixture().use { fixture ->
            val bound = binding(fixture.baseUrl)
            val adapter = DeepSeekSearchProviderFactory().bind(bound)

            fixture.handler = { Reply(401, """{"error":{"message":"denied $sentinel"}}""") }
            val unauthorized = adapter.search(SearchRequest("denied", 3), bound) as SearchProviderOutcome.Failed
            assertEquals(SearchFailureCode.AUTH_FAILED, unauthorized.code)
            assertEquals(401, unauthorized.httpStatus)
            assertTrue(unauthorized.progress.requestSent)
            assertFalse("diagnostics must not echo the bound secret", unauthorized.message.contains(sentinel))

            fixture.handler = { Reply(403, """{"error":{"message":"forbidden"}}""") }
            val forbidden = adapter.search(SearchRequest("forbidden", 3), bound) as SearchProviderOutcome.Failed
            assertEquals(SearchFailureCode.AUTH_FAILED, forbidden.code)
            assertEquals(403, forbidden.httpStatus)

            fixture.handler = { Reply(429, """{"error":{"message":"slow down"}}""") }
            val limited = adapter.search(SearchRequest("limited", 3), bound) as SearchProviderOutcome.Failed
            assertEquals(SearchFailureCode.RATE_LIMITED, limited.code)
            assertEquals(429, limited.httpStatus)
        }
    }

    @Test fun timeoutAndNetworkFailureAreDistinct() {
        val shortRead = OkHttpClient.Builder()
            .connectTimeout(1, TimeUnit.SECONDS)
            .readTimeout(150, TimeUnit.MILLISECONDS)
            .callTimeout(2, TimeUnit.SECONDS)
            .build()
        Fixture().use { fixture ->
            fixture.handler = {
                Thread.sleep(700)
                Reply(200, """{"results":[]}""")
            }
            val bound = binding(fixture.baseUrl)
            val outcome = DeepSeekSearchProviderFactory(client = shortRead).bind(bound)
                .search(SearchRequest("slow", 3), bound)
            assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Failed)
            assertEquals(SearchFailureCode.TIMEOUT, (outcome as SearchProviderOutcome.Failed).code)
        }

        val closed = Fixture()
        val unavailable = closed.baseUrl
        closed.close()
        val bound = binding(unavailable)
        val outcome = DeepSeekSearchProviderFactory().bind(bound).search(SearchRequest("offline", 3), bound)
        assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Failed)
        assertEquals(SearchFailureCode.NETWORK_FAILED, (outcome as SearchProviderOutcome.Failed).code)
        assertFalse(outcome.progress.requestSent)
    }

    @Test fun cancellationBeforeSendIssuesZeroRequests() {
        Fixture().use { fixture ->
            val cancellation = CancelSignal().apply { cancel() }
            val bound = binding(fixture.baseUrl, cancellation = cancellation)
            val outcome = DeepSeekSearchProviderFactory().bind(bound)
                .search(SearchRequest("cancelled", 3), bound)
            assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Failed)
            val failure = outcome as SearchProviderOutcome.Failed
            assertEquals(SearchFailureCode.CANCELLED, failure.code)
            assertFalse(failure.progress.requestSent)
            assertNull(failure.progress.bytesSent)
            assertEquals(0, fixture.requests.size)
        }
    }

    @Test fun cancellationAtPublishBoundaryCancelsOwnedCallBeforeExecute() {
        Fixture().use { fixture ->
            val cancellation = CancelSignal()
            val http = DeepSeekHttp(
                client = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).retryOnConnectionFailure(false).build(),
                baseUrl = fixture.baseUrl
            )
            val thrown = runCatching {
                http.postJsonObservedWithHook(
                    path = "/v1/tools/search",
                    apiKey = sentinel,
                    body = JSONObject().put("query", "race").put("count", 3).put("need_content", false),
                    cancellation = cancellation,
                    onProgress = {},
                    beforePublish = { cancellation.cancel() }
                )
            }.exceptionOrNull()
            assertTrue("actual=$thrown", thrown is CancellationException)
            assertEquals("a cancellation before execute must send zero requests", 0, fixture.requests.size)
        }
    }

    @Test fun cancellationAfterSendRecordsActualProgressAndNoRemoteWithdrawal() {
        val received = CountDownLatch(1)
        val release = CountDownLatch(1)
        Fixture().use { fixture ->
            fixture.handler = {
                received.countDown()
                release.await(5, TimeUnit.SECONDS)
                Reply(200, """{"results":[]}""")
            }
            val cancellation = CancelSignal()
            val bound = binding(fixture.baseUrl, cancellation = cancellation)
            val outcome = AtomicReference<SearchProviderOutcome>()
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit {
                    outcome.set(DeepSeekSearchProviderFactory().bind(bound)
                        .search(SearchRequest("in flight", 3), bound))
                }
                assertTrue("fixture did not receive the request", received.await(5, TimeUnit.SECONDS))
                cancellation.cancel()
                future.get(5, TimeUnit.SECONDS)
            } finally {
                release.countDown()
                executor.shutdownNow()
            }
            val failure = outcome.get() as SearchProviderOutcome.Failed
            assertEquals(SearchFailureCode.CANCELLED, failure.code)
            assertTrue("the request had already been sent", failure.progress.requestSent)
            assertEquals("the fixture received the whole body", fixture.requests.single().body.toByteArray(Charsets.UTF_8).size.toLong(),
                requireNotNull(failure.progress.bytesSent))
            assertFalse("a sent request is never reported as withdrawn remotely", failure.progress.remoteWithdrawal)
            assertEquals(1, fixture.requests.size)
        }
    }

    @Test fun crossSiteRedirectIsRejectedWithoutLeakingTheCredential() {
        Fixture().use { origin ->
            Fixture().use { otherSite ->
                origin.handler = {
                    Reply(302, "", mapOf("Location" to "${otherSite.baseUrl}/v1/tools/search"))
                }
                val bound = binding(origin.baseUrl)
                val outcome = DeepSeekSearchProviderFactory().bind(bound)
                    .search(SearchRequest("redirect", 3), bound)

                assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Failed)
                assertEquals(SearchFailureCode.INVALID_RESPONSE, (outcome as SearchProviderOutcome.Failed).code)
                assertEquals("Bearer $sentinel", origin.requests.single().authorization)
                assertEquals("the other site must receive no request", 0, otherSite.requests.size)
                assertNull(otherSite.requests.firstOrNull()?.authorization)
            }
        }
    }

    @Test fun nonLoopbackPlainHttpEndpointAndMismatchedProviderAreRejected() {
        val bound = binding("http://example.invalid")
        val outcome = DeepSeekSearchProviderFactory().bind(bound).search(SearchRequest("plain", 3), bound)
        assertTrue("actual=$outcome", outcome is SearchProviderOutcome.Failed)
        assertEquals(SearchFailureCode.NOT_SENT, (outcome as SearchProviderOutcome.Failed).code)

        val foreign = SearchProviderDescriptor("other-provider", 1, "other-v1", true, "search", setOf("https"))
        val foreignBinding = bound.copy(descriptor = foreign)
        val rejected = runCatching { DeepSeekSearchProviderFactory().bind(foreignBinding) }.exceptionOrNull()
        assertTrue("actual=$rejected", rejected is IllegalArgumentException)
    }
}
