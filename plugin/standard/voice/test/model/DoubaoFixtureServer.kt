package com.mindtravel.reduction.plugin.standard.voice.model

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A minimal WebSocket server for the Doubao adapter's offline contract tests. It performs the
 * RFC 6455 handshake, records the real frames the client sends, and lets a scenario script
 * answer them. It closes every accepted socket when the server is closed.
 */
class DoubaoFixtureServer(
    private val rejectStatus: Int? = null,
    private val rejectBody: String = "{\"error\":{\"message\":\"requested resource not granted\"}}",
    private val script: (JSONObject, Client) -> Unit = { _, _ -> }
) : AutoCloseable {

    interface Client {
        fun send(json: JSONObject)
        fun close()
    }

    val received = CopyOnWriteArrayList<JSONObject>()
    val requests = CopyOnWriteArrayList<Map<String, String>>()
    val paths = CopyOnWriteArrayList<String>()
    val sent = CopyOnWriteArrayList<JSONObject>()
    val sessionClose = CountDownLatch(1)
    val connectionClosed = CountDownLatch(1)
    private val appended = ByteArrayOutputStream()
    private val sockets = CopyOnWriteArrayList<Socket>()
    private val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
    private val stopped = AtomicBoolean(false)

    val url: String get() = "ws://127.0.0.1:${server.localPort}"

    fun endpoint(path: String): String = url + path

    private val acceptor = Thread({ acceptLoop() }, "doubao-fixture-accept").apply {
        isDaemon = true
        start()
    }

    fun appendedAudio(): ByteArray = synchronized(appended) { appended.toByteArray() }

    fun events(type: String): List<JSONObject> = received.filter { it.optString("type") == type }

    fun sentEvents(type: String): List<JSONObject> = sent.filter { it.optString("type") == type }

    fun awaitSessionClose(millis: Long = 2_000): Boolean = sessionClose.await(millis, TimeUnit.MILLISECONDS)

    fun awaitConnectionClosed(millis: Long = 2_000): Boolean = connectionClosed.await(millis, TimeUnit.MILLISECONDS)

    private fun acceptLoop() {
        while (!stopped.get()) {
            val socket = try {
                server.accept()
            } catch (_: Throwable) {
                return
            }
            sockets.add(socket)
            Thread({ serve(socket) }, "doubao-fixture-connection").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun serve(socket: Socket) {
        try {
            socket.use { serveConnection(socket) }
        } finally {
            connectionClosed.countDown()
        }
    }

    private fun serveConnection(socket: Socket) {
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val header = readHeader(input) ?: return
            val lines = header.split("\r\n").filter { it.isNotBlank() }
            val headers = lines.drop(1).mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
            }.toMap()
            requests.add(headers)
            paths.add(header.substringBefore("\r\n").split(" ").getOrNull(1).orEmpty())
            if (rejectStatus != null) {
                val body = rejectBody.toByteArray()
                output.write(("HTTP/1.1 $rejectStatus Rejected\r\n" +
                    "Content-Type: application/json\r\n" +
                    "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray())
                output.write(body)
                output.flush()
                return
            }
            val key = headers["sec-websocket-key"] ?: return
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + GUID).toByteArray())
            )
            output.write(("HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\nConnection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
            output.flush()
            val client = object : Client {
                override fun send(json: JSONObject) {
                    sent.add(json)
                    synchronized(output) { writeFrame(output, 0x1, json.toString().toByteArray()) }
                }
                override fun close() {
                    runCatching { synchronized(output) { writeFrame(output, 0x8, ByteArray(0)) } }
                    runCatching { socket.close() }
                }
            }
            readFrames(input, output, client)
    }

    private fun readFrames(input: InputStream, output: java.io.OutputStream, client: Client) {
        while (true) {
            val frame = readFrame(input) ?: return
            when (frame.opcode) {
                0x1 -> {
                    val json = try {
                        JSONObject(String(frame.payload, Charsets.UTF_8))
                    } catch (_: Throwable) {
                        return
                    }
                    received.add(json)
                    when (json.optString("type")) {
                        "input_audio_buffer.append" -> {
                            val bytes = runCatching {
                                Base64.getDecoder().decode(json.optString("audio"))
                            }.getOrDefault(ByteArray(0))
                            synchronized(appended) { appended.write(bytes) }
                        }
                        "session.close" -> sessionClose.countDown()
                    }
                    script(json, client)
                }
                0x8 -> {
                    runCatching { synchronized(output) { writeFrame(output, 0x8, ByteArray(0)) } }
                    return
                }
                0x9 -> runCatching { synchronized(output) { writeFrame(output, 0xA, frame.payload) } }
            }
        }
    }

    private data class Frame(val opcode: Int, val payload: ByteArray)

    private fun readFrame(input: InputStream): Frame? {
        val first = input.read()
        if (first < 0) return null
        val second = input.read()
        if (second < 0) return null
        val opcode = first and 0x0f
        val masked = second and 0x80 != 0
        var length = (second and 0x7f).toLong()
        if (length == 126L) {
            length = readFully(input, 2).fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 0xff) }
        } else if (length == 127L) {
            length = readFully(input, 8).fold(0L) { value, byte -> (value shl 8) or (byte.toLong() and 0xff) }
        }
        if (length > MAX_FRAME) return null
        val mask = if (masked) readFully(input, 4) else null
        val payload = readFully(input, length.toInt())
        if (mask != null) for (index in payload.indices) payload[index] = (payload[index].toInt() xor mask[index % 4].toInt()).toByte()
        return Frame(opcode, payload)
    }

    private fun writeFrame(output: java.io.OutputStream, opcode: Int, payload: ByteArray) {
        output.write(0x80 or opcode)
        when {
            payload.size < 126 -> output.write(payload.size)
            payload.size < 65536 -> {
                output.write(126)
                output.write(payload.size shr 8)
                output.write(payload.size and 0xff)
            }
            else -> {
                output.write(127)
                for (shift in 56 downTo 0 step 8) output.write((payload.size.toLong() shr shift).toInt() and 0xff)
            }
        }
        output.write(payload)
        output.flush()
    }

    private fun readHeader(input: InputStream): String? {
        val buffer = StringBuilder()
        while (buffer.length < MAX_HEADER) {
            val next = input.read()
            if (next < 0) return null
            buffer.append(next.toChar())
            if (buffer.endsWith("\r\n\r\n")) return buffer.toString()
        }
        return null
    }

    private fun readFully(input: InputStream, count: Int): ByteArray {
        val bytes = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(bytes, offset, count - offset)
            if (read < 0) throw java.io.EOFException()
            offset += read
        }
        return bytes
    }

    override fun close() {
        stopped.set(true)
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        sockets.clear()
        acceptor.join(1_000)
    }

    private companion object {
        const val GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val MAX_FRAME = 1 shl 20
        const val MAX_HEADER = 16 * 1024
    }
}
