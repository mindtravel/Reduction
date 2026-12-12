package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.config.AudioServiceBinding
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.sun.net.httpserver.HttpServer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * The gateway serves the separate ASR/TTS provider only. The realtime voice choice never reaches
 * it: it has its own chain and its own connection, so a Doubao handle must not be routed here.
 */
class BoundAudioGatewayTest {

    private val http = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
    private val requests = CopyOnWriteArrayList<Pair<String, String>>()
    private val pool = Executors.newCachedThreadPool { task -> Thread(task).apply { isDaemon = true } }

    @After fun stop() {
        http.stop(0)
        pool.shutdownNow()
    }

    @Test
    fun theSeparateBindingServesBothDirectionsWithoutLeakingTheCredential() {
        http.executor = pool
        http.createContext("/") { exchange ->
            val path = exchange.requestURI.path
            requests.add(path to exchange.requestHeaders.getFirst("Authorization").orEmpty())
            exchange.requestBody.readBytes()
            when (path) {
                "/v1/tools/asr" -> reply(exchange, """{"text":"separate-asr"}""".toByteArray(), "application/json")
                "/v1/tools/tts" -> reply(exchange, byteArrayOf(1, 2, 3, 4), "application/octet-stream")
                else -> exchange.sendResponseHeaders(404, -1)
            }
            exchange.close()
        }
        http.start()
        val base = "http://127.0.0.1:${http.address.port}"
        val before = Logs.since(0).second
        val gateway = BoundAudioGateway(
            binding = { service ->
                val handle = if (service == "asr") "sep-asr" else "sep-tts"
                AudioServiceBinding(handle, base, "separate-key", legacy = false)
            },
            currentHandle = { service -> if (service == "asr") "sep-asr" else "sep-tts" },
            legacyHttp = ModelHttp(baseUrl = base)
        )
        val wav = WavEncoder.pcm16ToWav(ByteArray(640) { (it * 3 % 251).toByte() }, 16_000)

        assertEquals("separate-asr", gateway.transcribe("sep-asr", wav))
        assertEquals("/v1/tools/asr" to "Bearer separate-key", requests.last())
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), gateway.synthesize("sep-tts", "念这句", "stella"))
        assertEquals("/v1/tools/tts" to "Bearer separate-key", requests.last())

        val lines = Logs.since(before).first.joinToString("\n")
        assertFalse("the credential must not reach the log", lines.contains("separate-key"))
    }

    @Test
    fun aDoubaoHandleIsNotServedByTheSeparateGateway() {
        val gateway = BoundAudioGateway(
            binding = { service ->
                AudioServiceBinding(if (service == "asr") "sep-asr" else "sep-tts",
                    "http://127.0.0.1:1", "separate-key", legacy = false)
            },
            currentHandle = { _ -> "doubao-handle" },
            legacyHttp = ModelHttp(baseUrl = "http://127.0.0.1:1")
        )
        val wav = WavEncoder.pcm16ToWav(ByteArray(640) { 1 }, 16_000)
        val error = runCatching { gateway.transcribe("doubao-handle", wav) }.exceptionOrNull()
        assertEquals("语音服务配置已改变，请重试", error?.message)
    }

    private fun reply(exchange: com.sun.net.httpserver.HttpExchange, bytes: ByteArray, type: String) {
        exchange.responseHeaders.set("Content-Type", type)
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
}
