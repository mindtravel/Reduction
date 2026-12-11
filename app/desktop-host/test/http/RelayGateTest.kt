package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class RelayGateTest {
    private val temporary = Files.createTempDirectory("desktop-relay-gate-").toFile()
    private val store = PersonalStore(JdbcLedger(File(temporary, "pc.db")))
    private val exchange = SealedPersonalExchange(store)
    private val phone = BlobHash.of("relay gate phone".toByteArray()).value
    private val delivered = AtomicInteger()
    private val client = HttpClient.newHttpClient()
    private lateinit var server: HttpServer

    @Before fun start() {
        exchange.pairDirect(JSONObject().put("phone", phone).put("library", store.libraryId.value))
        val gate = RelayGate(exchange::authorizeRelay) { http, _ ->
            delivered.incrementAndGet()
            val body = """{"business":true}""".toByteArray()
            http.responseHeaders.add("Content-Type", "application/json")
            http.sendResponseHeaders(200, body.size.toLong())
            http.responseBody.use { it.write(body) }
        }
        server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.createContext("/") { http ->
            try {
                gate.handle(http)
            } finally {
                http.close()
            }
        }
        server.start()
    }

    @After fun close() {
        server.stop(0)
        temporary.deleteRecursively()
    }

    private fun request(path: String, authorization: String? = null,
                        method: String = "POST"): HttpResponse<String> {
        val builder = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.address.port}$path"))
            .method(method, HttpRequest.BodyPublishers.ofString("{}"))
        authorization?.let { builder.header("Authorization", it) }
        return client.send(builder.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test fun thePairedCredentialReachesTheSameBusinessHandler() {
        val credential = requireNotNull(exchange.relayCredential())
        assertEquals(200, request("/personal/exchange", "Bearer $credential").statusCode())
        assertEquals(200, request("/update/manifest", "Bearer $credential", "GET").statusCode())
        assertEquals(2, delivered.get())
    }

    @Test fun missingOrChangedCredentialNeverReachesBusiness() {
        assertEquals(401, request("/personal/exchange").statusCode())
        assertEquals(401, request("/personal/exchange", "Bearer " + "0".repeat(64)).statusCode())
        val credential = requireNotNull(exchange.relayCredential())
        // Change the last hex digit to a fixed different one, so this never becomes "no change".
        val changed = credential.dropLast(1) + if (credential.last() == '0') '1' else '0'
        assertEquals(401, request("/personal/parts", "Bearer $changed").statusCode())
        // A carried credential whose length differs, whose scheme case differs, or whose token is
        // empty is refused before the business handler. (The hex token itself is case-insensitive.)
        assertEquals(401, request("/personal/parts", "Bearer ${credential}0").statusCode())
        assertEquals(401, request("/personal/parts", "Bearer ${credential.dropLast(1)}").statusCode())
        assertEquals(401, request("/personal/parts", "bearer $credential").statusCode())
        assertEquals(401, request("/personal/parts", "Bearer ").statusCode())
        assertEquals(0, delivered.get())
    }

    @Test fun removingThePhoneRejectsItsOldCredentialAtTheEntry() {
        val credential = requireNotNull(exchange.relayCredential())
        assertEquals(200, request("/personal/exchange", "Bearer $credential").statusCode())
        store.transaction { setMeta("seal.phone", null) }
        assertEquals(401, request("/personal/exchange", "Bearer $credential").statusCode())
        assertEquals(1, delivered.get())
    }

    @Test fun theBootstrapJoinNeedsNoCredentialButOtherPathsAreClosed() {
        assertEquals(200, request("/personal/join").statusCode())
        assertEquals(1, delivered.get())
        assertEquals(404, request("/account-client").statusCode())
        assertEquals(404, request("/events", method = "GET").statusCode())
        assertTrue(request("/health").statusCode() == 404)
        assertFalse(delivered.get() > 1)
    }
}
