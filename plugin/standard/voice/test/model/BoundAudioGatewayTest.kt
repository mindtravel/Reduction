package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.data.files.media.WavEncoder
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.config.AudioServiceBinding
import com.mindtravel.reduction.runtime.config.DoubaoAudioBinding
import com.mindtravel.reduction.runtime.http.ModelHttp
import com.sun.net.httpserver.HttpServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

/**
 * The gateway owns the single switching point: each call reads the current voice-service choice.
 * The separate branch talks to an ordinary HTTP fixture; the Doubao branch talks to the loopback
 * WebSocket fixture used by the adapter contracts.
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
    fun switchingTheChoiceTakesEffectOnTheNextCallAndKeepsSecretsOutOfLogs() {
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
        DoubaoFixtureServer { event, client ->
            when (event.optString("type")) {
                "session.create" -> client.send(JSONObject().put("type", "session.created"))
                "input_audio_buffer.commit" -> client.send(JSONObject()
                    .put("type", "conversation.item.input_audio_transcription.completed")
                    .put("transcript", "doubao-asr"))
                "speech_text_buffer.commit" -> {
                    client.send(JSONObject().put("type", "response.output_audio.delta")
                        .put("delta", Base64.getEncoder().encodeToString(byteArrayOf(9, 8, 7))))
                    client.send(JSONObject().put("type", "response.done"))
                }
            }
        }.use { doubao ->
            var choice = "separate"
            val gateway = BoundAudioGateway(
                binding = { service ->
                    val handle = if (service == "asr") "sep-asr" else "sep-tts"
                    AudioServiceBinding(handle, base, "separate-key", legacy = false)
                },
                currentHandle = { service ->
                    if (choice == "doubao") "doubao-handle"
                    else if (service == "asr") "sep-asr" else "sep-tts"
                },
                legacyHttp = ModelHttp(baseUrl = base),
                doubaoBinding = {
                    if (choice == "doubao") DoubaoAudioBinding(
                        handle = "doubao-handle", credential = "doubao-secret", voice = "zh_female",
                        transcriptionEndpoint = doubao.endpoint(TRANSCRIPTION_PATH),
                        dialogueEndpoint = doubao.endpoint(DIALOGUE_PATH)
                    ) else null
                }
            )
            val wav = WavEncoder.pcm16ToWav(ByteArray(640) { (it * 3 % 251).toByte() }, 16_000)

            assertEquals("separate-asr", gateway.transcribe("sep-asr", wav))
            assertEquals("/v1/tools/asr" to "Bearer separate-key", requests.last())

            choice = "doubao"
            assertEquals("doubao-asr", gateway.transcribe("doubao-handle", wav))
            assertEquals(listOf(TRANSCRIPTION_PATH), doubao.paths)
            assertEquals("doubao-secret", doubao.requests.single()["x-api-key"])

            choice = "separate"
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), gateway.synthesize("sep-tts", "念这句", "stella"))
            assertEquals("/v1/tools/tts" to "Bearer separate-key", requests.last())

            choice = "doubao"
            assertArrayEquals(byteArrayOf(9, 8, 7), gateway.synthesize("doubao-handle", "念这句", "stella"))
            assertTrue(doubao.paths.contains(DIALOGUE_PATH))
            assertEquals("念这句", doubao.events("speech_text_buffer.commit").single().getString("text"))
        }
        val lines = Logs.since(before).first.joinToString("\n")
        assertFalse("the separate credential must not reach the log", lines.contains("separate-key"))
        assertFalse("the Doubao credential must not reach the log", lines.contains("doubao-secret"))
    }

    private fun reply(exchange: com.sun.net.httpserver.HttpExchange, bytes: ByteArray, type: String) {
        exchange.responseHeaders.set("Content-Type", type)
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }

    private companion object {
        const val TRANSCRIPTION_PATH = "/api/v3/speech-to-text/realtime"
        const val DIALOGUE_PATH = "/api/v3/duplex/realtime/dialogue"
    }
}
