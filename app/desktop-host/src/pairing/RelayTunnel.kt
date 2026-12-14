package com.mindtravel.reduction.app.desktophost.pairing

import com.mindtravel.reduction.logging.diagnostics.Logs
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.net.URI
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps one outbound WebSocket tunnel to the relay service. The server sends the same phone
 * requests it receives; this client answers through DesktopPhoneRoutes.
 */
class RelayTunnel(
    private val baseUrl: String,
    private val desktopToken: String,
    private val handler: (String, String, Map<String, String>, ByteArray) -> DesktopPhoneRoutes.Reply?,
    private val currentCredential: () -> Pair<String, String>? = { null },
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build(),
) {
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val socket = java.util.concurrent.atomic.AtomicReference<WebSocket?>(null)
    private val connected = AtomicBoolean(false)
    private val acks = ConcurrentHashMap<String, CompletableFuture<Unit>>()
    private val reconnect = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "reduction-relay-tunnel").apply { isDaemon = true }
    }
    private val workers = Executors.newFixedThreadPool(4) { task ->
        Thread(task, "reduction-relay-job").apply { isDaemon = true }
    }
    private var delayMs = 1_000L
    @Volatile var state: String = "offline"
        private set

    private fun tunnelUrl(): String {
        val uri = URI(baseUrl.trimEnd('/') + "/desktop/tunnel")
        val scheme = when (uri.scheme) {
            "https", "wss" -> "wss"
            "http", "ws" -> "ws"
            else -> error("Unsupported relay URL scheme")
        }
        return URI(scheme, null, uri.host, uri.port, uri.path, null, null).toASCIIString()
    }

    fun start() {
        if (!started.compareAndSet(false, true)) return
        connect()
    }

    fun close() {
        closed.set(true)
        state = "closed"
        reconnect.shutdownNow()
        workers.shutdownNow()
        socket.getAndSet(null)?.let { ws ->
            runCatching { ws.close(1000, "desktop closing") }
            runCatching { ws.cancel() }
        }
        connected.set(false)
        failAcks()
    }

    private fun connect() {
        if (closed.get()) return
        state = "connecting"
        val request = try {
            Request.Builder().url(tunnelUrl())
                .header("Authorization", "Bearer $desktopToken")
                .header("X-Reduction-Relay", "1")
                .build()
        } catch (error: Exception) {
            Logs.add("Relay tunnel configuration invalid: ${error.javaClass.simpleName}")
            return
        }
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (closed.get()) { webSocket.close(1000, "closed"); return }
                socket.set(webSocket)
                connected.set(true)
                state = "online"
                delayMs = 1_000L
                currentCredential()?.let { (phone, credential) ->
                    runCatching { announce(webSocket, phone, credential) }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val frame = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (frame.optString("type")) {
                    "request" -> workers.submit { answer(webSocket, frame) }
                    "ack" -> acks.remove(frame.optString("id"))?.complete(Unit)
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                onDisconnected(webSocket)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                Logs.add("Relay tunnel disconnected: ${t.javaClass.simpleName}")
                onDisconnected(webSocket)
            }
        })
        socket.set(ws)
    }

    private fun onDisconnected(webSocket: WebSocket) {
        if (socket.compareAndSet(webSocket, null) || connected.get()) {
            connected.set(false)
            failAcks()
            if (!closed.get()) {
                state = "reconnecting"
                scheduleReconnect()
            } else state = "closed"
        }
    }

    private fun scheduleReconnect() {
        val wait = delayMs
        delayMs = (delayMs * 2).coerceAtMost(5_000L)
        runCatching { reconnect.schedule({ connect() }, wait, TimeUnit.MILLISECONDS) }
    }

    private fun sendFrame(webSocket: WebSocket, frame: JSONObject): Boolean =
        webSocket.send(frame.toString())

    private fun announce(webSocket: WebSocket, phone: String, credential: String) {
        val id = java.util.UUID.randomUUID().toString()
        val waiter = CompletableFuture<Unit>()
        acks[id] = waiter
        sendFrame(webSocket, JSONObject().put("type", "allow").put("id", id)
            .put("phone", phone).put("credential", credential))
        try { waiter.get(5, TimeUnit.SECONDS) } catch (_: Exception) { acks.remove(id) }
    }

    fun allow(phone: String, credential: String) {
        val ws = socket.get() ?: return
        runCatching { announce(ws, phone, credential) }
    }

    fun revoke(phone: String) {
        val ws = socket.get()
        if (ws == null) {
            // The desktop already dropped the key; a stale server allowance cannot pass the desktop check.
            return
        }
        val id = java.util.UUID.randomUUID().toString()
        val waiter = CompletableFuture<Unit>()
        acks[id] = waiter
        sendFrame(ws, JSONObject().put("type", "revoke").put("id", id).put("phone", phone))
        runCatching { waiter.get(5, TimeUnit.SECONDS) }
        acks.remove(id)
    }

    private fun failAcks() {
        val pending = acks.keys.toList()
        for (key in pending) acks.remove(key)?.completeExceptionally(IllegalStateException("tunnel closed"))
    }

    private fun answer(webSocket: WebSocket, frame: JSONObject) {
        val id = frame.optString("id")
        val method = frame.optString("method")
        val path = frame.optString("path")
        val headers = mutableMapOf<String, String>()
        frame.optJSONObject("headers")?.let { obj ->
            for (key in obj.keys()) headers[key.lowercase()] = obj.optString(key)
        }
        val body = runCatching { Base64.getDecoder().decode(frame.optString("body")) }.getOrElse { ByteArray(0) }
        val reply = try {
            val uri = URI(path)
            val target = uri.rawPath + (uri.rawQuery?.let { "?$it" } ?: "")
            handler(method, target, headers, body)
        } catch (error: Exception) {
            Logs.add("Relay phone request failed: ${error.javaClass.simpleName}")
            null
        } ?: DesktopPhoneRoutes.Reply(404, mapOf("Content-Type" to "application/json; charset=utf-8"), "{}".toByteArray())
        val responseHeaders = JSONObject()
        for ((key, value) in reply.headers) {
            if (key.lowercase() in setOf("content-type", "content-range", "etag", "content-length")) responseHeaders.put(key, value)
        }
        val response = JSONObject().put("type", "response").put("id", id).put("status", reply.status)
            .put("responseHeaders", responseHeaders)
            .put("body", Base64.getEncoder().encodeToString(reply.body))
        sendFrame(webSocket, response)
    }
}
