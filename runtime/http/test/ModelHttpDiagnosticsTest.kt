package com.mindtravel.reduction.runtime.http

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticCapture
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList

class ModelHttpDiagnosticsTest {
    private class CountingJson : JSONObject() {
        var toStringCalls = 0
        override fun toString(): String {
            toStringCalls++
            return super.toString()
        }
    }

    private class RecordingSpan : DiagnosticSpan {
        val events = CopyOnWriteArrayList<Pair<String, JSONObject>>()
        override val traceId = "http-trace"
        override val spanId = "http-span"
        override val parentSpanId: String? = null
        override val component = "transport"
        override val businessRefs = JSONObject()
        override val links = JSONArray()
        override fun child(component: String, refs: JSONObject): DiagnosticSpan = this
        override fun withLinks(links: JSONArray): DiagnosticSpan = this
        override fun relatedTrace(traceId: String, component: String, refs: JSONObject, relation: String): DiagnosticSpan = this
        override fun registerSecrets(vararg values: String) = Unit
        override fun event(type: String, data: JSONObject, outcome: String, eventId: String?, occurredAtUtc: String?): JSONObject {
            events.add(type to JSONObject(data.toString()))
            return JSONObject().put("eventType", type)
        }
        override fun prepare(type: String, data: JSONObject, outcome: String, eventId: String, occurredAtUtc: String?): JSONObject =
            JSONObject().put("eventType", type).put("data", JSONObject(data.toString()))
        override fun text(value: String, mimeType: String, name: String): JSONObject = JSONObject().put("mimeType", mimeType).put("name", name)
        override fun json(value: Any, name: String): JSONObject = JSONObject().put("name", name)
        override fun blob(bytes: ByteArray, mimeType: String, name: String): JSONObject =
            JSONObject().put("mimeType", mimeType).put("name", name).put("size", bytes.size)
        override fun openTextCapture(name: String, mimeType: String): DiagnosticCapture = object : DiagnosticCapture {
            override fun append(chunk: String) = Unit
            override fun interrupted(reason: String) = Unit
            override fun finish(): JSONObject = JSONObject()
        }
        override fun failure(type: String, error: Throwable, data: JSONObject, outcome: String): JSONObject {
            events.add(type to JSONObject(data.toString()).put("error", error.message))
            return JSONObject().put("eventType", type)
        }
    }

    @Test fun diagnosticsMeasureTheAlreadyBuiltUtf8RequestBodyWithoutEncodingItAgain() {
        val rawRequests = CopyOnWriteArrayList<ByteArray>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/chat/completions") { exchange ->
            rawRequests.add(exchange.requestBody.readBytes())
            val response = "data: [DONE]\n\n".toByteArray(Charsets.UTF_8)
            exchange.responseHeaders.add("Content-Type", "text/event-stream")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        server.start()
        try {
            val body = CountingJson()
            body.put("model", "deepseek-flash").put("stream", true)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "中文请求🙂")))
                .put("reasoning_content", "HIDDEN_SECRET_879")
            val span = RecordingSpan()
            val http = ModelHttp(baseUrl = "http://127.0.0.1:${server.address.port}")
            http.stream("/chat/completions", "fixture-key", body, diagnostic = span) {}
            assertEquals(1, rawRequests.size)
            val raw = rawRequests.single()
            val wire = span.events.single { it.first == "model.wire.request" }.second
            assertEquals(raw.size, wire.getInt("serializedBytes"))
            assertEquals("中文请求🙂", JSONObject(String(raw, Charsets.UTF_8))
                .getJSONArray("messages").getJSONObject(0).getString("content"))
            assertTrue(String(raw, Charsets.UTF_8).contains("中文请求🙂"))
            val projected = wire.getJSONObject("body").getJSONObject("reasoning_content")
            assertEquals("hidden_reasoning", projected.getString("diagnosticOmission"))
            assertFalse(wire.toString().contains("HIDDEN_SECRET_879"))
            val metric = JSONObject().put("toStringCalls", body.toStringCalls)
                .put("serializedBytes", wire.getInt("serializedBytes")).put("rawBytes", raw.size)
            val dir = File("build/reports/s22-perf").apply { mkdirs() }
            File(dir, "item5-model-http.json").writeText(metric.toString(2))
            assertEquals("diagnostics must reuse the built request string", 1, body.toStringCalls)
        } finally {
            server.stop(0)
        }
    }
}
