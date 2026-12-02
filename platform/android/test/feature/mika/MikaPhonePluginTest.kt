package com.mindtravel.reduction.platform.android.feature.mika

import com.mindtravel.reduction.platform.android.mika.MikaPhonePlugin
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException

class MikaPhonePluginTest {
    private val token = "isolated_mika_fixture-token-01234567890"
    private val taskId = "dd7d9605-185d-321c-8324-74b5e831f593"

    @Test fun runsTheFourToolsThroughTheChatRegistry() {
        Fixture().use { fixture ->
            val registry = ToolRegistry(MikaPhonePlugin.tools(fixture.port, token) {})
            assertEquals(setOf("mika_phone_task", "mika_phone_status", "mika_phone_reply", "mika_phone_cancel"),
                registry.specs().map { it.name }.toSet())
            val doctor = call(registry, "status")
            assertTrue(doctor.getJSONObject("device").getBoolean("ready"))
            assertTrue(doctor.getJSONObject("device").getBoolean("helper_available"))

            val submit = JSONObject().put("goal", "打开时钟").put("request_id", "test_clock_20261126")
            repeat(2) { assertEquals(taskId, call(registry, "task", submit).getString("task_id")) }
            val existing = JSONObject().put("task_id", taskId)
            assertEquals("done", call(registry, "status", existing).getString("status"))
            val waiting = JSONObject().put("task_id", taskId).put("wait_seconds", 8)
            assertEquals("[redacted]", call(registry, "status", waiting).getJSONArray("extra").getString(0))
            for (action in listOf("answer", "steer")) {
                val params = JSONObject().put("task_id", taskId).put("action", action).put("text", "继续")
                assertTrue(call(registry, "reply", params).getBoolean("accepted"))
            }
            assertTrue(call(registry, "cancel", existing).getBoolean("accepted"))
            val seen = fixture.requests.toList()
            assertEquals(listOf(
                "GET /api/v1", "GET /api/v1/device", "POST /api/v1/tasks", "POST /api/v1/tasks",
                "GET /api/v1/tasks/$taskId", "POST /api/v1/tasks/$taskId/wait",
                "POST /api/v1/tasks/$taskId/answer", "POST /api/v1/tasks/$taskId/steer",
                "POST /api/v1/tasks/$taskId/cancel"
            ), seen.map { it.method + " " + it.path })
            assertTrue(seen.all { it.authorized && it.host == "127.0.0.1:${fixture.port}" })
            for (index in 2..3) {
                val body = seen[index].body
                assertEquals("打开时钟", body.getString("goal"))
                assertEquals(taskId, body.getString("request_id"))
                assertFalse(body.has("summary"))
            }
            assertEquals(8, seen[5].body.getInt("timeout_s"))
            assertEquals("继续", seen[6].body.getString("text"))
            assertEquals("继续", seen[7].body.getString("text"))
            assertEquals(0, seen[8].body.length())
        }
    }

    @Test fun staleToolsAndUnknownArgumentsCannotReachMika() {
        Fixture().use { fixture ->
            var enabled = false
            val registry = ToolRegistry(MikaPhonePlugin.tools(fixture.port, token) {
                if (!enabled) throw ToolProblem("permission", "插件已停用")
            })
            val disabled = registry.executeWithOutcome("mika_phone_task", """{"goal":"打开时钟"}""")
            assertEquals("permission", disabled.errorCode)
            assertTrue(fixture.requests.isEmpty())
            enabled = true
            val unknown = registry.executeWithOutcome("mika_phone_status", """{"url":"http://elsewhere"}""")
            assertEquals("invalid_arguments", unknown.errorCode)
            assertTrue(fixture.requests.isEmpty())
        }
    }

    @Test fun authErrorsAndRedirectsNeverRevealTheToken() {
        Fixture().use { fixture ->
            val registry = ToolRegistry(MikaPhonePlugin.tools(fixture.port, token) {})
            fixture.mode = "auth"
            val rejected = registry.executeWithOutcome("mika_phone_status", "{}")
            assertEquals("mika_auth", rejected.errorCode)
            assertFalse(rejected.text.contains(token))
            fixture.mode = "redirect"
            val redirect = registry.executeWithOutcome("mika_phone_status", "{}")
            assertEquals("mika_http_302", redirect.errorCode)
            assertEquals(listOf("/api/v1", "/api/v1"), fixture.requests.map { it.path })
        }
    }

    @Test fun aLostOrMismatchedReceiptRetainsTheOriginalTaskId() {
        Fixture().use { fixture ->
            val registry = ToolRegistry(MikaPhonePlugin.tools(fixture.port, token) {})
            fixture.mode = "mismatch"
            val submit = JSONObject().put("goal", "打开时钟").put("request_id", "test_clock_20261126")
            val failure = registry.executeWithOutcome("mika_phone_task", submit.toString())
            assertEquals("mika_protocol", failure.errorCode)
            assertEquals(taskId, JSONObject(failure.text).getString("task_id"))
        }
    }

    private fun call(registry: ToolRegistry, operation: String, args: JSONObject = JSONObject()): JSONObject {
        val result = registry.executeWithOutcome("mika_phone_$operation", args.put("summary", "测试 Mika").toString())
        assertEquals(result.text, ToolExecution.Status.SUCCEEDED, result.status)
        assertFalse(result.text.contains(token))
        return JSONObject(result.text)
    }

    private data class Seen(val method: String, val path: String, val host: String?, val authorized: Boolean, val body: JSONObject)

    private inner class Fixture : AutoCloseable {
        private val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val port = server.localPort
        val requests = java.util.concurrent.CopyOnWriteArrayList<Seen>()
        @Volatile var mode = "ok"
        private val worker = Thread({ serve() }, "mika-fixture").apply {
            isDaemon = true
            start()
        }

        override fun close() {
            server.close()
            worker.join(5000)
            assertFalse(worker.isAlive)
        }

        private fun serve() {
            while (!server.isClosed) {
                val client = try { server.accept() } catch (error: SocketException) {
                    if (server.isClosed) return
                    throw error
                }
                client.use(::handle)
            }
        }

        private fun handle(client: Socket) {
            client.soTimeout = 5000
            val input = DataInputStream(BufferedInputStream(client.getInputStream()))
            val (method, path) = line(input).split(' ', limit = 3)
            val headers = buildMap {
                var header = line(input)
                while (header.isNotEmpty()) {
                    put(header.substringBefore(':').lowercase(), header.substringAfter(':').trim())
                    header = line(input)
                }
            }
            val bytes = ByteArray(headers["content-length"]?.toInt() ?: 0)
            input.readFully(bytes)
            val request = Seen(method, path, headers["host"], headers["authorization"] == "Bearer $token",
                if (bytes.isEmpty()) JSONObject() else JSONObject(bytes.toString(Charsets.UTF_8)))
            requests += request
            if (mode == "redirect") {
                reply(client, 302, JSONObject(), "Location: http://127.0.0.1:$port/leak\r\n")
                return
            }
            if (mode == "auth" || !request.authorized) {
                reply(client, 401, JSONObject().put("error", JSONObject().put("message", token)))
                return
            }
            val task = JSONObject().put("task_id", if (mode == "mismatch") "unexpected" else taskId).put("status", "done")
            when (request.path) {
                "/api/v1" -> reply(client, 200, JSONObject().put("api_version", 1).put("server_version", "0.1.50")
                    .put("capabilities", JSONArray().put("tasks")))
                "/api/v1/device" -> reply(client, 200, JSONObject().put("device", JSONObject().put("ready", true).put("helper_available", true)))
                "/api/v1/tasks" -> reply(client, 201, task.put("status", "queued"))
                "/api/v1/tasks/$taskId" -> reply(client, 200, task)
                "/api/v1/tasks/$taskId/wait" -> reply(client, 200, task.put("extra", JSONArray().put(token)))
                else -> reply(client, 202, JSONObject().put("task_id", taskId).put("accepted", true))
            }
        }

        private fun line(input: DataInputStream): String {
            val line = ByteArrayOutputStream()
            while (true) {
                val next = input.readUnsignedByte()
                if (next == '\n'.code) return line.toString(Charsets.US_ASCII.name())
                if (next != '\r'.code) line.write(next)
            }
        }

        private fun reply(client: Socket, status: Int, payload: JSONObject, headers: String = "") {
            val bytes = payload.toString().toByteArray(Charsets.UTF_8)
            val head = "HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\n" +
                headers + "Connection: close\r\n\r\n"
            client.getOutputStream().apply { write(head.toByteArray(Charsets.US_ASCII)); write(bytes); flush() }
        }
    }
}
