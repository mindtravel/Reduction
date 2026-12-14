package com.mindtravel.reduction.platform.android.sync

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

private class TunnelConnection(private val socket: Socket) {
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = BufferedOutputStream(socket.getOutputStream())
    @Volatile var open = true

    fun readMessage(): String? {
        val chunks = ByteArrayOutputStream()
        while (true) {
            val first = input.read()
            if (first < 0) return null
            val second = input.read()
            if (second < 0) return null
            val opcode = first and 0x0f
            val masked = second and 0x80 != 0
            var length = (second and 0x7f).toLong()
            if (length == 126L) {
                length = ((input.readUnsignedByte() shl 8) or input.readUnsignedByte()).toLong()
            } else if (length == 127L) {
                length = input.readLong()
            }
            if (length < 0 || length > 96L * 1024 * 1024) throw IOException("frame too large")
            val mask = if (masked) ByteArray(4).also(input::readFully) else null
            val payload = ByteArray(length.toInt())
            input.readFully(payload)
            if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
            when (opcode) {
                0x8 -> return null
                0x9 -> { writeFrame(0xA, payload); continue }
                0xA -> continue
                0x0, 0x1, 0x2 -> {
                    chunks.write(payload)
                    // OkHttp sends each JSON message in one FIN frame.
                    return chunks.toString(Charsets.UTF_8.name())
                }
            }
        }
    }

    private fun writeFrame(opcode: Int, payload: ByteArray) {
        synchronized(output) {
            output.write(0x80 or opcode)
            when {
                payload.size < 126 -> output.write(payload.size)
                payload.size <= 0xffff -> {
                    output.write(126); output.write(payload.size shr 8); output.write(payload.size and 0xff)
                }
                else -> {
                    output.write(127)
                    for (shift in 56 downTo 0 step 8) output.write(((payload.size.toLong() shr shift) and 0xff).toInt())
                }
            }
            output.write(payload)
            output.flush()
        }
    }

    fun sendText(text: String) = writeFrame(0x1, text.toByteArray(Charsets.UTF_8))

    fun close() {
        open = false
        runCatching { socket.close() }
    }
}

private class FakeRelay(val library: String, private val desktopToken: String) {
    private val lock = Any()
    private val allowed = ConcurrentHashMap<String, String>()
    private val pending = ConcurrentHashMap<String, CompletableFuture<JSONObject>>()
    private val jobs = JSONArray()
    private var tunnel: TunnelConnection? = null
    private var tunnelConnections = 0
    @Volatile private var delivered = 0
    @Volatile private var corruptUpdate = false
    @Volatile private var corruptManifest = false

    private fun sha256(value: String): String = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    private fun credential(header: String?): String? {
        val value = header?.substringAfter(' ', "")?.takeIf { header.startsWith("Bearer ", ignoreCase = true) }
        return value?.takeIf { allowed.containsKey(sha256(it)) }
    }

    private fun json(status: Int, body: JSONObject) = jsonBytes(status, "application/json; charset=utf-8", body.toString().toByteArray(Charsets.UTF_8))
    private fun jsonBytes(status: Int, contentType: String, body: ByteArray, extra: Map<String, String> = emptyMap()) = HttpResponse(status, mapOf("Content-Type" to contentType) + extra, body)

    private data class HttpResponse(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun respond(socket: Socket, response: HttpResponse) {
        val reason = when (response.status) {
            200 -> "OK"; 206 -> "Partial Content"; 400 -> "Bad Request"; 401 -> "Unauthorized"; 404 -> "Not Found";
            426 -> "Upgrade Required"; 503 -> "Service Unavailable"; else -> "Error"
        }
        val out = BufferedOutputStream(socket.getOutputStream())
        val head = buildString {
            append("HTTP/1.1 ${response.status} $reason\r\n")
            for ((key, value) in response.headers) append("$key: $value\r\n")
            append("Content-Length: ${response.body.size}\r\nConnection: close\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.US_ASCII))
        out.write(response.body)
        out.flush()
    }

    private fun forward(method: String, path: String, headers: Map<String, String>, body: ByteArray): HttpResponse {
        val conn = synchronized(lock) { tunnel } ?: return json(503, JSONObject().put("error", "desktop_unavailable"))
        val id = java.util.UUID.randomUUID().toString()
        val future = CompletableFuture<JSONObject>()
        pending[id] = future
        val frame = JSONObject().put("type", "request").put("id", id).put("method", method).put("path", path)
            .put("headers", JSONObject(headers))
            .put("body", Base64.getEncoder().encodeToString(body))
        try {
            conn.sendText(frame.toString())
            delivered++
        } catch (error: Exception) {
            pending.remove(id)
            return json(503, JSONObject().put("error", "desktop_unavailable"))
        }
        val response = try {
            future.get(65, TimeUnit.SECONDS)
        } catch (error: Exception) {
            pending.remove(id)
            return json(503, JSONObject().put("error", "desktop_unavailable"))
        }
        val raw = Base64.getDecoder().decode(response.optString("body"))
        val responseHeaders = mutableMapOf<String, String>()
        response.optJSONObject("responseHeaders")?.let { obj ->
            for (key in obj.keys()) responseHeaders[key] = obj.optString(key)
        }
        val status = response.optInt("status", 502)
        var bytes = raw
        if (corruptUpdate && path.startsWith("/update/file") && status in listOf(200, 206) && bytes.isNotEmpty()) {
            bytes = bytes.copyOf()
            bytes[0] = (bytes[0].toInt() xor 1).toByte()
        }
        if (corruptManifest && path == "/update/manifest" && status == 200 && bytes.isNotEmpty()) {
            val text = String(bytes, Charsets.UTF_8)
            val marker = "\"signature\":\""
            val at = text.indexOf(marker)
            check(at >= 0) { "fixture manifest lacks the expected signature" }
            val index = at + marker.length
            val changed = if (text[index] == 'A') 'B' else 'A'
            bytes = (text.substring(0, index) + changed + text.substring(index + 1)).toByteArray(Charsets.UTF_8)
        }
        return HttpResponse(status, responseHeaders + mapOf("Content-Type" to (responseHeaders["Content-Type"] ?: "application/json; charset=utf-8")), bytes)
    }

    private fun job(method: String, path: String, body: ByteArray, headers: Map<String, String>) {
        synchronized(jobs) {
            jobs.put(JSONObject().put("method", method).put("path", path).put("bodyLength", body.size)
                .put("range", headers["range"].orEmpty()))
        }
    }

    private fun oldClient() = jsonBytes(426, "application/json; charset=utf-8",
        JSONObject().put("error", "client_version_too_old").put("message", "版本过旧，请同时升级电脑、服务器和手机上的 Reduction").toString().toByteArray())

    private fun handleApi(connection: Socket, method: String, target: String, headers: Map<String, String>, body: ByteArray, socket: Socket): HttpResponse? {
        val path = target.substringBefore('?')
        val query = target.substringAfter('?', "")
        if (!path.startsWith("/Reduction/relay/api/")) return null
        val isPairInfo = method == "GET" && path == "/Reduction/relay/api/pair/info"
        val isRedeem = method == "POST" && path == "/Reduction/relay/api/pair/redeem"
        val isSync = method == "GET" && path == "/Reduction/relay/api/personal/health" ||
            method == "POST" && (path == "/Reduction/relay/api/personal/join" || path == "/Reduction/relay/api/personal/exchange" ||
                path == "/Reduction/relay/api/personal/parts" || path == "/Reduction/relay/api/control/exchange")
        val isUpdate = method == "GET" && (path == "/Reduction/relay/api/update/manifest" || path == "/Reduction/relay/api/update/file")
        if (!isPairInfo && !isRedeem && !isSync && !isUpdate) return json(404, JSONObject().put("error", "not_found"))
        if (isPairInfo) return json(200, JSONObject().put("library", library))
        if (isRedeem) {
            val wrapped = runCatching { JSONObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return json(400, JSONObject().put("error", "invalid_request"))
            val packet = wrapped.optJSONObject("packet") ?: return json(400, JSONObject().put("error", "invalid_pairing_packet"))
            val packetBytes = packet.toString().toByteArray(Charsets.UTF_8)
            job(method, "/personal/join", packetBytes, headers)
            val reply = forward("POST", "/personal/join", mapOf("X-Reduction" to "1", "Content-Type" to "application/json"), packetBytes)
            if (reply.status != 200) return json(if (reply.status in listOf(400, 401, 403)) 400 else 503, JSONObject().put("error", "invalid_pairing_code"))
            val replyJson = runCatching { JSONObject(String(reply.body, Charsets.UTF_8)) }.getOrNull()
                ?: return json(502, JSONObject().put("error", "desktop_exchange_failed"))
            return json(200, JSONObject().put("library", library).put("reply", replyJson))
        }
        val isJoin = path == "/Reduction/relay/api/personal/join"
        val credential = credential(headers["authorization"])
        if (!isJoin && credential == null) return json(401, JSONObject().put("error", "not_authenticated"))
        val desktopPath = when (path) {
            "/Reduction/relay/api/personal/health" -> "/personal/health"
            "/Reduction/relay/api/personal/join" -> "/personal/join"
            "/Reduction/relay/api/personal/exchange" -> "/personal/exchange"
            "/Reduction/relay/api/personal/parts" -> "/personal/parts"
            "/Reduction/relay/api/control/exchange" -> "/control/exchange"
            "/Reduction/relay/api/update/manifest" -> "/update/manifest"
            "/Reduction/relay/api/update/file" -> "/update/file"
            else -> return json(404, JSONObject().put("error", "not_found"))
        }
        val targetPath = if (desktopPath == "/update/file" && query.isNotEmpty()) "$desktopPath?$query" else desktopPath
        val forwardedHeaders = mutableMapOf("X-Reduction" to "1")
        if (credential != null) forwardedHeaders["Authorization"] = "Bearer $credential"
        if (method == "POST") forwardedHeaders["Content-Type"] = "application/json"
        headers["range"]?.takeIf { it.isNotBlank() }?.let { forwardedHeaders["Range"] = it }
        job(method, targetPath, body, headers)
        return forward(method, targetPath, forwardedHeaders, body)
    }

    private fun handleDebug(method: String, target: String): HttpResponse? {
        val path = target.substringBefore('?')
        if (!path.startsWith("/debug/")) return null
        if (path == "/debug/corrupt-update") {
            val query = target.substringAfter('?', "")
            corruptUpdate = query.split('&').any { it == "enabled=1" || it == "enabled=true" }
            return json(200, JSONObject().put("corruptUpdate", corruptUpdate))
        }
        if (path == "/debug/drop-tunnel") {
            synchronized(lock) { tunnel?.close() }
            return json(200, JSONObject().put("dropped", true))
        }
        if (path == "/debug/corrupt-manifest") {
            val query = target.substringAfter('?', "")
            corruptManifest = query.split('&').any { it == "enabled=1" || it == "enabled=true" }
            return json(200, JSONObject().put("corruptManifest", corruptManifest))
        }
        if (path == "/debug/state") {
            val allowedJson = JSONObject()
            for ((key, value) in allowed) allowedJson.put(key, value)
            return json(200, JSONObject().put("tunnelConnections", tunnelConnections).put("delivered", delivered)
                .put("allowed", allowedJson).put("jobs", JSONArray(jobs.toString()))
                .put("corruptUpdate", corruptUpdate).put("corruptManifest", corruptManifest))
        }
        return json(404, JSONObject().put("error", "not_found"))
    }

    fun handle(socket: Socket) {
        try {
            val rawInput = BufferedInputStream(socket.getInputStream())
            val requestLine = readLine(rawInput) ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = readLine(rawInput) ?: break
                if (line.isEmpty()) break
                val index = line.indexOf(':')
                if (index > 0) headers[line.substring(0, index).trim().lowercase()] = line.substring(index + 1).trim()
            }
            if (target.substringBefore('?') == "/Reduction/relay/desktop/tunnel") {
                if (headers["authorization"] != "Bearer $desktopToken" || headers["x-reduction-relay"] != "1" ||
                    !headers["upgrade"].orEmpty().equals("websocket", true)) {
                    respond(socket, json(401, JSONObject().put("error", "not_authenticated")))
                    return
                }
                val key = headers["sec-websocket-key"] ?: return
                val accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)))
                val out = BufferedOutputStream(socket.getOutputStream())
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII))
                out.flush()
                val connection = TunnelConnection(socket)
                synchronized(lock) { tunnel?.close(); tunnel = connection; tunnelConnections++ }
                try {
                    while (true) {
                        val text = connection.readMessage() ?: break
                        val frame = runCatching { JSONObject(text) }.getOrNull() ?: continue
                        when (frame.optString("type")) {
                            "response" -> pending.remove(frame.optString("id"))?.complete(frame)
                            "allow" -> {
                                val cred = frame.optString("credential")
                                val phone = frame.optString("phone")
                                if (cred.isEmpty() && phone.isEmpty()) allowed.clear()
                                else {
                                    allowed.clear()
                                    allowed[sha256(cred)] = phone
                                }
                                if (frame.optString("id").isNotEmpty()) connection.sendText(JSONObject().put("type", "ack").put("id", frame.optString("id")).toString())
                            }
                            "revoke" -> {
                                val phone = frame.optString("phone")
                                val remove = allowed.entries.filter { it.value == phone }.map { it.key }
                                remove.forEach { allowed.remove(it) }
                                if (frame.optString("id").isNotEmpty()) connection.sendText(JSONObject().put("type", "ack").put("id", frame.optString("id")).toString())
                            }
                        }
                    }
                } finally {
                    synchronized(lock) { if (tunnel === connection) tunnel = null }
                    for (entry in pending.entries.toList()) {
                        entry.value.completeExceptionally(IOException("tunnel closed"))
                        pending.remove(entry.key)
                    }
                    connection.close()
                }
                return
            }
            val length = headers["content-length"]?.toLongOrNull() ?: 0L
            val body = ByteArray(length.toInt())
            if (body.isNotEmpty()) {
                val rest = ByteArray(length.toInt())
                var offset = 0
                while (offset < rest.size) {
                    val read = rawInput.read(rest, offset, rest.size - offset)
                    if (read < 0) break
                    offset += read
                }
                System.arraycopy(rest, 0, body, 0, offset)
            }
            val path = target.substringBefore('?')
            if (path == "/Reduction/relay/healthz") {
                respond(socket, json(200, JSONObject().put("status", "ok")))
                return
            }
            if (path == "/Reduction/account" || path.startsWith("/Reduction/account/")) {
                respond(socket, oldClient()); return
            }
            if (path.startsWith("/Reduction/relay/") && headers["x-reduction-relay"] != "1") {
                respond(socket, oldClient()); return
            }
            val response = handleDebug(method, target) ?: handleApi(socket, method, target, headers, body, socket)
                ?: json(404, JSONObject().put("error", "not_found"))
            respond(socket, response)
        } catch (_: Exception) {
            runCatching { socket.close() }
        } finally {
            runCatching { socket.close() }
        }
    }

    private fun readLine(input: BufferedInputStream): String? {
        val bytes = ByteArrayOutputStream()
        while (true) {
            val value = input.read()
            if (value < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.US_ASCII.name())
            if (value == '\n'.code) return bytes.toString(Charsets.US_ASCII.name()).trimEnd('\r')
            bytes.write(value)
        }
    }
}

fun main(args: Array<String>) {
    val library = args[0]
    val token = args[1]
    val server = ServerSocket(0, 50, java.net.InetAddress.getByName("127.0.0.1"))
    println(server.localPort)
    System.out.flush()
    val relay = FakeRelay(library, token)
    val executor = Executors.newCachedThreadPool { task -> Thread(task, "fake-relay-connection").apply { isDaemon = true } }
    while (true) {
        val socket = try { server.accept() } catch (_: Exception) { break }
        executor.submit { relay.handle(socket) }
    }
}
