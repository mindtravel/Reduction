package com.mindtravel.reduction.app.desktophost.transport

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetSocketAddress
import java.net.URI
import java.util.UUID

/** A fixed local reply creates the completed source turn required by Codex thread/sample.
 * User text is sent only to the sample. Image inputs need to be present in the source turn. */
internal class CodexSampleSeed(val imageCount: Int) : AutoCloseable {
    val capability: String = UUID.randomUUID().toString()
    private val server = HttpServer.create(InetSocketAddress(DesktopDefaults.bindAddress, 0), 0)
    val url = URI("http", null, server.address.address.hostAddress, server.address.port, "/$capability/v1", null, null).toASCIIString()
    @Volatile var accepted = false
        private set

    init {
        server.createContext("/") { http ->
            http.use {
                if (http.requestURI.path != "/$capability/v1/responses" || http.requestMethod != "POST" ||
                    http.requestHeaders.getFirst("Authorization") != "Bearer $capability") {
                    http.sendResponseHeaders(403,-1)
                    return@use
                }
                try {
                    val input = JSONObject(http.requestBody.bufferedReader(Charsets.UTF_8).use { r -> r.readText() }).getJSONArray("input")
                    var images = 0
                    for (i in 0 until input.length()) {
                        val message = input.getJSONObject(i)
                        val parts = message.optJSONArray("content") ?: continue
                        for (p in 0 until parts.length()) if (parts.optJSONObject(p)?.optString("type") == "input_image") images++
                    }
                    check(images == imageCount)
                    val output = JSONObject().put("id","msg_seed").put("type","message").put("role","assistant").put("status","completed")
                        .put("content",JSONArray().put(JSONObject().put("type","output_text").put("text","Ready.")))
                    val response = JSONObject().put("id","resp_seed").put("status","completed").put("output",JSONArray().put(output))
                    val events = listOf(
                        JSONObject().put("type","response.created").put("response",JSONObject().put("id","resp_seed")),
                        JSONObject().put("type","response.output_item.done").put("output_index",0).put("item",output),
                        JSONObject().put("type","response.completed").put("response",response)
                    ).joinToString("") { e -> "data: $e\n\n" }.toByteArray()
                    http.responseHeaders.set("Content-Type","text/event-stream")
                    accepted = true
                    http.sendResponseHeaders(200, events.size.toLong())
                    http.responseBody.write(events)
                } catch (_: Exception) {
                    http.sendResponseHeaders(400,-1)
                }
            }
        }
        server.start()
    }
    override fun close() = server.stop(0)
}
