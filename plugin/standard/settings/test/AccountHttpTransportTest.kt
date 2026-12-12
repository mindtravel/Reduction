package com.mindtravel.reduction.checks.application.core.account

import com.mindtravel.reduction.plugin.standard.settings.account.AccountDeviceClient
import com.mindtravel.reduction.plugin.standard.settings.account.AccountSessionStore
import com.mindtravel.reduction.plugin.standard.settings.account.accountRequestAt
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.net.InetSocketAddress
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class AccountHttpTransportTest {
    @Test fun localOwnerLookupDoesNotWaitForTheAccountStatusHttpRequest() {
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val workers = Executors.newFixedThreadPool(3)
        server.executor = workers
        server.createContext("/") { exchange ->
            entered.countDown(); release.await(5, TimeUnit.SECONDS)
            val body = "{\"account\":{\"id\":\"fixture-owner\",\"username\":\"fixture\"}}".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
        }
        val stored = JSONObject().put("owner", "fixture-owner").put("token", "fixture-token-12345678901234567890").put("expiresAt", 1_000_000L).toString()
        val store = object : AccountSessionStore {
            @Volatile var value: String? = stored
            override fun load() = value
            override fun save(value: String) { this.value = value }
            override fun clear() { value = null }
        }
        val client = AccountDeviceClient("android", store, { route, packet, token, signal ->
            accountRequestAt("http://127.0.0.1:${server.address.port}/$route", route, packet, token, signal)
        }, { 0L })
        try {
            server.start()
            val request = workers.submit { client.perform("status") }
            assertTrue("status HTTP was not actually blocked", entered.await(2, TimeUnit.SECONDS))
            val local = workers.submit<String?> { client.sessionOwner() }
            assertEquals("fixture-owner", local.get(500, TimeUnit.MILLISECONDS))
            assertFalse("test did not overlap the actual status HTTP", request.isDone)
            release.countDown(); request.get(2, TimeUnit.SECONDS)
        } finally { release.countDown(); server.stop(0); workers.shutdownNow(); assertTrue(workers.awaitTermination(3, TimeUnit.SECONDS)) }
    }

    @Test fun productionHttpTransportPreservesHeadersRedirectAndBodyBounds() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val calls = AtomicInteger(); val captured = AtomicReference<JSONObject>()
        server.createContext("/") { exchange ->
            calls.incrementAndGet()
            captured.set(JSONObject().put("method", exchange.requestMethod).put("authorization", exchange.requestHeaders.getFirst("Authorization"))
                .put("accept", exchange.requestHeaders.getFirst("Accept")).put("contentType", exchange.requestHeaders.getFirst("Content-Type"))
                .put("body", exchange.requestBody.bufferedReader().use { it.readText() }))
            when (exchange.requestURI.path) {
                "/redirect" -> { exchange.responseHeaders.add("Location", "/ok"); exchange.sendResponseHeaders(302, -1) }
                "/large" -> { val body = ByteArray(4097) { 65 }; exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) } }
                else -> { val body = "{\"ok\":true}".toByteArray(); exchange.responseHeaders.add("Retry-After", "7"); exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) } }
            }
            exchange.close()
        }
        try {
            server.start(); val base = "http://127.0.0.1:${server.address.port}"
            val payload = JSONObject().put("sample", "isolated")
            val result = accountRequestAt("$base/ok", "device/start", payload, "fixture-token", CancelSignal())
            assertEquals(200, result.status); assertEquals(7, result.retryAfterSeconds)
            assertEquals("POST", captured.get().getString("method")); assertEquals("Bearer fixture-token", captured.get().getString("authorization"))
            assertEquals("application/json", captured.get().getString("accept")); assertTrue(captured.get().getString("contentType").startsWith("application/json"))
            assertEquals(payload.toString(), captured.get().getString("body"))
            assertEquals(302, accountRequestAt("$base/redirect", "session", null, null, null).status)
            assertEquals("redirect must not be followed", 2, calls.get())
            assertThrows(IllegalStateException::class.java) { accountRequestAt("$base/large", "sync/health", null, null, null) }
            assertThrows(IllegalStateException::class.java) { accountRequestAt("$base/ok", "device/start", JSONObject().put("tooLarge", "x".repeat(17000)), null, null) }
            assertEquals("oversized request reached the server", 3, calls.get())
        } finally { server.stop(0) }
    }
}
