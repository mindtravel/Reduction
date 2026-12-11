package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.data.files.media.WavPcm
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.audio.AudioGateway
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 豆包实时语音只承担听写和照念：输入 16 kHz PCM，输出 24 kHz 单声道 PCM16LE。
 * 每次调用开一条自己的 WebSocket，结束后发送 session.close 并关闭套接字。
 */
class DoubaoRealtimeAudio(
    private val transcriptionEndpoint: String = DEFAULT_TRANSCRIPTION_ENDPOINT,
    private val dialogueEndpoint: String = DEFAULT_DIALOGUE_ENDPOINT,
    private val model: String = DEFAULT_MODEL,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val pacer: Pacer = Pacer { Thread.sleep(PACKET_MILLIS) },
    private val onAudioChunk: (ByteArray) -> Unit = {},
    client: OkHttpClient = OkHttpClient()
) : AudioGateway {

    fun interface Pacer { fun beforePacket(index: Int) }

    private val sockets = client.newBuilder()
        .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val lock = Any()
    private var active: Session? = null

    override fun transcribe(apiKey: String, wav: ByteArray): String {
        requirePcm16(wav)
        val pcm = WavPcm.parse(wav)
        if (pcm.sampleRate != INPUT_RATE || pcm.channels != 1) {
            throw ApiException("豆包听写只接受 16 kHz 单声道 16-bit WAV")
        }
        val session = start(apiKey, transcriptionEndpoint)
        try {
            session.open(transcriptionCreate())
            var index = 0
            var offset = 0
            while (offset < pcm.data.size) {
                session.requireNotCancelled()
                pacer.beforePacket(index++)
                session.requireNotCancelled()
                val end = minOf(offset + PACKET_BYTES, pcm.data.size)
                session.send(JSONObject()
                    .put("type", "input_audio_buffer.append")
                    .put("audio", Base64.getEncoder().encodeToString(pcm.data.copyOfRange(offset, end))))
                offset = end
            }
            session.send(JSONObject().put("type", "input_audio_buffer.commit"))
            return session.awaitTranscript()
        } finally {
            session.close()
            clear(session)
        }
    }

    override fun synthesize(apiKey: String, text: String, voice: String): ByteArray {
        if (text.isBlank()) throw ApiException("没有可朗读的文本")
        val session = start(apiKey, dialogueEndpoint)
        try {
            session.open(dialogueCreate(voice))
            session.send(JSONObject().put("type", "input_audio_mute.commit"))
            session.send(JSONObject()
                .put("type", "speech_text_buffer.commit")
                .put("text", text))
            return session.awaitAudio()
        } finally {
            session.close()
            clear(session)
        }
    }

    /** Stops the current call before it commits input. The caller sees [ApiException]. */
    fun cancel() {
        synchronized(lock) { active }?.cancel()
    }

    /** Stops the current spoken response; audio that arrives later is discarded. */
    fun interrupt() {
        synchronized(lock) { active }?.interrupt()
    }

    private fun start(apiKey: String, endpoint: String): Session {
        val session = Session(apiKey, endpoint)
        synchronized(lock) {
            check(active == null) { "豆包语音请求正在运行" }
            active = session
        }
        return session
    }

    private fun clear(session: Session) {
        synchronized(lock) { if (active === session) active = null }
    }

    private fun transcriptionCreate(): JSONObject {
        val input = JSONObject()
            .put("format", JSONObject().put("type", "pcm").put("rate", INPUT_RATE))
            .put("transcription", JSONObject().put("model", TRANSCRIPTION_MODEL))
        val session = JSONObject()
            .put("type", "transcription")
            .put("audio", JSONObject().put("input", input))
        return JSONObject().put("type", "session.create").put("session", session)
    }

    private fun dialogueCreate(voice: String?): JSONObject {
        val output = JSONObject()
            .put("format", JSONObject().put("type", "pcm_s16le").put("rate", OUTPUT_RATE))
        if (!voice.isNullOrBlank()) output.put("voice", voice)
        val session = JSONObject()
            .put("model", model)
            .put("audio", JSONObject()
                .put("input", JSONObject()
                    .put("format", JSONObject().put("type", "pcm").put("rate", INPUT_RATE))
                    .put("turn_detection", JSONObject.NULL))
                .put("output", output))
        return JSONObject().put("type", "session.create").put("session", session)
    }

    /** The provider takes signed 16-bit samples; refuse lossy 8-bit or float input instead of converting. */
    private fun requirePcm16(wav: ByteArray) {
        if (wav.size < 12 || String(wav, 0, 4, Charsets.US_ASCII) != "RIFF" ||
            String(wav, 8, 4, Charsets.US_ASCII) != "WAVE") {
            throw ApiException("豆包听写只接受 16-bit PCM WAV")
        }
        var offset = 12
        val buffer = java.nio.ByteBuffer.wrap(wav).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        while (offset + 8 <= wav.size) {
            val id = String(wav, offset, 4, Charsets.US_ASCII)
            val size = buffer.getInt(offset + 4)
            val body = offset + 8
            if (size < 0 || body + size > wav.size) break
            if (id == "fmt " && size >= 16) {
                val format = buffer.getShort(body).toInt() and 0xffff
                val bits = buffer.getShort(body + 14).toInt() and 0xffff
                if (format != 1 || bits != 16) throw ApiException("豆包听写只接受 16-bit PCM WAV")
                return
            }
            offset = body + size + (size and 1)
        }
        throw ApiException("豆包听写只接受 16-bit PCM WAV")
    }

    private inner class Session(private val apiKey: String, private val endpoint: String) {
        private val opened = CountDownLatch(1)
        private val closed = CountDownLatch(1)
        private val incoming = LinkedBlockingQueue<Any>()
        private val audio = ByteArrayOutputStream()
        @Volatile private var failure: String? = null
        @Volatile private var socket: WebSocket? = null
        @Volatile private var cancelled = false
        @Volatile private var interrupted = false
        @Volatile private var closeRequested = false

        private val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                opened.countDown()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                incoming.offer(text)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                closed.countDown()
                incoming.offer(Closed)
            }

            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) {
                failure = redact(handshakeMessage(response, error))
                opened.countDown()
                closed.countDown()
                incoming.offer(Failure(failure.orEmpty()))
            }
        }

        fun open(create: JSONObject) {
            val request = Request.Builder().url(endpoint).header("X-Api-Key", apiKey).build()
            socket = sockets.newWebSocket(request, listener)
            if (!opened.await(timeoutMillis, TimeUnit.MILLISECONDS)) throw ApiException("豆包连接超时")
            failure?.let { throw ApiException(it) }
            send(create)
            val deadline = deadline()
            while (true) {
                val event = poll(deadline)
                when (event.optString("type")) {
                    "session.created" -> return
                    "session.failed", "error" ->
                        throw ApiException("豆包连接失败：${errorMessage(event)}")
                }
            }
        }

        fun send(event: JSONObject) {
            val current = socket ?: throw ApiException("豆包连接已关闭")
            if (!current.send(event.toString())) throw ApiException("豆包连接已关闭")
        }

        fun requireNotCancelled() {
            if (cancelled) throw ApiException("已取消录音")
        }

        fun cancel() {
            cancelled = true
        }

        fun interrupt() {
            interrupted = true
            runCatching { send(JSONObject().put("type", "response.cancel")) }
        }

        fun awaitTranscript(): String {
            val deadline = deadline()
            while (true) {
                requireNotCancelled()
                val event = poll(deadline)
                when (event.optString("type")) {
                    "conversation.item.input_audio_transcription.completed" -> {
                        val text = event.optString("transcript")
                        if (text.isBlank()) throw ApiException("没有识别到文字")
                        return text
                    }
                    "conversation.item.input_audio_transcription.failed", "session.failed" ->
                        throw ApiException("豆包听写失败：${errorMessage(event)}")
                    "error" -> throw ApiException("豆包听写失败：${errorMessage(event)}")
                }
            }
        }

        fun awaitAudio(): ByteArray {
            val deadline = deadline()
            while (true) {
                if (cancelled) throw ApiException("已取消合成")
                val event = poll(deadline)
                when (event.optString("type")) {
                    "response.output_audio.delta" -> {
                        if (!interrupted) {
                            val bytes = decode(event.optString("delta"))
                            if (bytes.isNotEmpty()) {
                                audio.write(bytes)
                                onAudioChunk(bytes)
                            }
                        }
                    }
                    "response.done" -> return audio.toByteArray()
                    "response.canceled" -> if (interrupted) return audio.toByteArray()
                    "error", "session.failed", "response.failed" ->
                        throw ApiException("豆包合成失败：${errorMessage(event)}")
                }
            }
        }

        fun close() {
            if (closeRequested) return
            closeRequested = true
            runCatching { send(JSONObject().put("type", "session.close")) }
            runCatching { socket?.close(1000, null) }
            if (!closed.await(CLOSE_WAIT_MILLIS, TimeUnit.MILLISECONDS)) runCatching { socket?.cancel() }
            socket = null
        }

        private fun poll(deadline: Long): JSONObject {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw ApiException("豆包响应超时")
            return when (val item = incoming.poll(remaining, TimeUnit.NANOSECONDS)) {
                null -> throw ApiException("豆包响应超时")
                is Failure -> throw ApiException(item.message)
                Closed -> throw ApiException("豆包连接已关闭")
                is String -> try {
                    JSONObject(item)
                } catch (_: Throwable) {
                    throw ApiException("豆包返回了无法解析的消息")
                }
                else -> throw ApiException("豆包返回了无法解析的消息")
            }
        }

        private fun deadline(): Long =
            System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)

        private fun errorMessage(event: JSONObject): String {
            val error = event.optJSONObject("error")
            val message = when {
                error != null -> error.optString("message").ifBlank { error.optString("type") }
                else -> event.optString("message").ifBlank { event.optString("reason") }
            }
            return redact(message.ifBlank { event.optString("type", "未知错误") })
        }

        private fun decode(encoded: String): ByteArray = try {
            if (encoded.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(encoded)
        } catch (_: IllegalArgumentException) {
            throw ApiException("豆包返回了无效的音频块")
        }

        private fun handshakeMessage(response: Response?, error: Throwable): String {
            if (response == null) return "豆包连接失败：${error.message.orEmpty()}"
            val detail = runCatching { response.body?.string() }.getOrNull()
                ?.let { body -> runCatching { JSONObject(body) }.getOrNull() }
                ?.optJSONObject("error")?.optString("message").orEmpty()
            return if (detail.isBlank()) "豆包连接失败（HTTP ${response.code}）"
            else "豆包连接失败（HTTP ${response.code}）：$detail"
        }

        private fun redact(value: String): String =
            if (apiKey.isBlank()) value else value.replace(apiKey, "[redacted]")
    }

    private object Closed

    private class Failure(val message: String)

    companion object {
        const val DEFAULT_TRANSCRIPTION_ENDPOINT =
            "wss://openspeech.bytedance.com/api/v3/speech-to-text/realtime"
        const val DEFAULT_DIALOGUE_ENDPOINT =
            "wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue"
        const val TRANSCRIPTION_MODEL = "seed-asr-realtime-2.0"
        const val DEFAULT_MODEL = "1.2.6.1"
        const val INPUT_RATE = 16_000
        const val OUTPUT_RATE = 24_000
        const val PACKET_BYTES = 640
        const val PACKET_MILLIS = 20L
        const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        const val CLOSE_WAIT_MILLIS = 2_000L
    }
}
