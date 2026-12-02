package com.mindtravel.reduction.plugin.model.adapters.chat



import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelTransportResponse
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.*

class ModelSessionCleanupTest {
    private val tool = ToolSpec.fromDeclaration(JSONObject("""{"type":"function","name":"lookup","parameters":{"type":"object","properties":{},"additionalProperties":false}}"""))
    private val input = ModelInput(listOf(ChatMessage(Role.USER, "isolated cleanup")), listOf(tool), requirement = ToolRequirement.REQUIRED)

    @Test fun failedCloseKeepsTheActualRemoteLeaseUntilExplicitRetryConfirmsRelease() {
        LeaseServer().use { remote ->
            val model = remote.model()
            model.stream(input) {}
            assertEquals(1, remote.pending.size)
            val original = remote.pending.single()
            val trace = JSONArray()
            val close = CompletableFuture.runAsync { model.close() }
            assertTrue(remote.releaseEntered.await(5, TimeUnit.SECONDS))
            trace.put(remote.observe("MC01", close))
            remote.releaseAllowed.countDown()
            val first = assertThrows(ExecutionException::class.java) { close.get(5, TimeUnit.SECONDS) }
            assertEquals(ModelFailureKind.CLEANUP_FAILED, (first.cause as ModelFailure).kind)
            assertEquals(setOf(original), remote.pending.toSet())
            trace.put(remote.observe("MC02", close))
            assertEquals(ModelFailureKind.CLOSED, assertThrows(ModelFailure::class.java) { model.negotiate(input) }.kind)
            val second = assertThrows(ModelFailure::class.java) { model.close() }
            assertEquals(ModelFailureKind.CLEANUP_FAILED, second.kind)
            assertEquals(listOf(original, original), remote.releases.toList())
            assertEquals(setOf(original), remote.pending.toSet())
            trace.put(remote.observe("MC03"))
            remote.succeed = true
            model.close()
            assertTrue(remote.pending.isEmpty())
            assertEquals(listOf(original, original, original), remote.releases.toList())
            trace.put(remote.observe("MC04"))
            model.close()
            assertEquals(3, remote.releases.size)
            trace.put(remote.observe("MC05"))
            evidence("failure", trace)
        }
    }

    @Test fun everyConcurrentCloseWaitsForTheHeldReleaseResponse() {
        LeaseServer().use { remote ->
            remote.succeed = true
            val model = remote.model()
            model.stream(input) {}
            val first = CompletableFuture.runAsync { model.close() }
            assertTrue(remote.releaseEntered.await(5, TimeUnit.SECONDS))
            val trace = JSONArray().put(remote.observe("MC01", first))
            val entered = CountDownLatch(1)
            val second = CompletableFuture.runAsync { entered.countDown();model.close() }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                assertThrows(TimeoutException::class.java) { second.get(200, TimeUnit.MILLISECONDS) }
                assertFalse(first.isDone)
                trace.put(remote.observe("MC06", first).put("secondDone", second.isDone))
            } finally { remote.releaseAllowed.countDown() }
            first.get(5, TimeUnit.SECONDS);second.get(5, TimeUnit.SECONDS)
            assertTrue(remote.pending.isEmpty());assertEquals(1,remote.releases.size)
            trace.put(remote.observe("MC07", first).put("secondDone", second.isDone))
            model.close();assertEquals(1,remote.releases.size)
            trace.put(remote.observe("MC05"))
            evidence("concurrent", trace)
        }
    }

    private fun evidence(name: String, trace: JSONArray) {
        System.getProperty("modelCleanupEvidence")?.let { directory ->
            File(directory).mkdirs();File(directory, name + ".json").writeText(JSONObject().put("trace", trace).toString(2))
        }
    }

    private class LeaseServer : AutoCloseable {
        val pending = ConcurrentHashMap.newKeySet<String>()
        val releases = CopyOnWriteArrayList<String>()
        val releaseEntered = CountDownLatch(1)
        val releaseAllowed = CountDownLatch(1)
        @Volatile var succeed = false
        private val pool = Executors.newCachedThreadPool()
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        init {
            server.executor = pool
            server.createContext("/") { exchange ->
                val body = JSONObject(exchange.requestBody.readAllBytes().toString(Charsets.UTF_8))
                val status: Int
                val response: String
                if (body.has("dots_release_tool_lease")) {
                    val id = body.getString("dots_release_tool_lease")
                    releases.add(id);releaseEntered.countDown()
                    check(releaseAllowed.await(10, TimeUnit.SECONDS))
                    status = if (succeed) 200 else 503
                    if (succeed) pending.remove(id)
                    response = "{}"
                } else {
                    val id = body.getJSONObject("metadata").getString("dots_tool_lease")
                    pending.add(id);status = 200
                    val candidate = JSONObject().put("metadata", body.getJSONObject("metadata")).put("output", JSONArray().put(
                        JSONObject().put("type","function_call").put("call_id","cleanup-call").put("name","lookup").put("arguments","{}")))
                    response = "data: " + JSONObject().put("type","response.completed").put("response",candidate) + "\n\n"
                }
                val bytes = response.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) };exchange.close()
            }
            server.start()
        }
        fun model(): GptDotModelSession {
            val client = HttpClient.newHttpClient()
            return GptDotModelSession(ModelBinding("gpt-dot","cleanup-fixture","isolated"), { bytes, _, _ ->
                val request = HttpRequest.newBuilder(URI("http://127.0.0.1:" + server.address.port + "/"))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build()
                val result = client.send(request, HttpResponse.BodyHandlers.ofByteArray())
                ModelTransportResponse(result.statusCode(), body = result.body().toString(Charsets.UTF_8))
            })
        }
        fun observe(event: String, close: CompletableFuture<Void>? = null) = JSONObject().put("event", event)
            .put("pending", JSONArray(pending.sorted())).put("releases", JSONArray(releases))
            .put("closeDone", close?.isDone ?: JSONObject.NULL)
            .put("closeFailed", close?.isCompletedExceptionally ?: JSONObject.NULL)
        override fun close() { releaseAllowed.countDown();server.stop(0);pool.shutdownNow();check(pool.awaitTermination(5,TimeUnit.SECONDS)) }
    }
}
