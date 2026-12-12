package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.runtime.api.ApiException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * 豆包实时语音的两个独立用途，共用一条连接的协议编解码：
 *
 * - [listen] 把麦克风的 16 kHz 单声道 PCM16LE 一段段送出，边收临时文字；松手发
 *   `session.close`，服务端把尾句定稿后返回全部定稿文字。分句交给服务端 VAD，不经过对话
 *   模型，也没有“整理中”。
 * - [speak] 把回答文字逐句送入，收到音频块就交给播放；打断时发 `response.cancel`，之后
 *   到达的音频不再交给播放。
 *
 * 这里不解析 WAV，也不再提供“整段录音 → 一次调用返回文字/音频”的用法。
 */
class DoubaoRealtime(
    private val transcriptionEndpoint: String = DEFAULT_TRANSCRIPTION_ENDPOINT,
    private val dialogueEndpoint: String = DEFAULT_DIALOGUE_ENDPOINT,
    private val model: String = DEFAULT_MODEL,
    private val timeoutMillis: Long = DEFAULT_TIMEOUT_MILLIS,
    private val client: OkHttpClient = OkHttpClient(),
    private val diagnostics: (String) -> Unit = {}
) {
    private val sockets = client.newBuilder()
        .connectTimeout(timeoutMillis, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    /** One press-to-talk utterance. Send microphone frames, read partials, then [finish] for the final text. */
    fun listen(apiKey: String, onPartial: (String) -> Unit): Listen =
        Listen(apiKey, onPartial).also { it.open() }

    /** One spoken reply. Text may be committed句-by-句; audio is forwarded as it arrives. */
    fun speak(apiKey: String, voice: String?): Speak = Speak(apiKey, voice)

    private inner class Wire(
        private val apiKey: String,
        private val endpoint: String,
        private val type: String
    ) {
        val incoming = LinkedBlockingQueue<Event>()
        private val opened = java.util.concurrent.CountDownLatch(1)
        @Volatile var socket: WebSocket? = null
        @Volatile protected var failure: String? = null

        fun open(create: JSONObject) {
            val request = Request.Builder().url(endpoint).header("X-Api-Key", apiKey).build()
            socket = sockets.newWebSocket(request, Sender())
            if (!opened.await(timeoutMillis, TimeUnit.MILLISECONDS)) throw ApiException("豆包连接超时")
            failure?.let { throw ApiException(it) }
            if (!send(create)) throw ApiException("豆包连接已关闭")
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)
            while (true) {
                when (val event = poll(deadline)) {
                    is Event.Failure -> throw ApiException(event.message)
                    Event.Closed -> throw ApiException("豆包连接已关闭")
                    is Event.Text -> {
                        val message = runCatching { JSONObject(event.json) }.getOrNull()
                            ?: throw ApiException("豆包返回了无法解析的消息")
                        when (message.optString("type")) {
                            "session.created" -> return
                            "session.failed", "error" ->
                                throw ApiException("$type 连接失败：${errorMessage(message)}")
                        }
                    }
                }
            }
        }

        fun send(event: JSONObject): Boolean = socket?.send(event.toString()) ?: false

        fun failure() = failure

        protected fun onText(text: String) {
            incoming.offer(Event.Text(text))
        }

        protected fun fail(message: String) {
            failure = redact(message)
            opened.countDown()
            incoming.offer(Event.Failure(failure.orEmpty()))
        }

        protected fun closed() {
            incoming.offer(Event.Closed)
        }

        fun poll(deadline: Long): Event {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw ApiException("豆包响应超时")
            return incoming.poll(remaining, TimeUnit.NANOSECONDS) ?: throw ApiException("豆包响应超时")
        }

        fun close() {
            runCatching { socket?.close(1000, null) }
            socket = null
        }

        fun errorMessage(event: JSONObject): String {
            val error = event.optJSONObject("error")
            return redact(
                (if (error != null) error.optString("message").ifBlank { error.optString("type") }
                else event.optString("message").ifBlank { event.optString("reason") })
                    .ifBlank { event.optString("type", "未知错误") }
            )
        }

        fun redact(value: String): String =
            if (apiKey.isBlank()) value else value.replace(apiKey, "[redacted]")

        private inner class Sender : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { opened.countDown() }
            override fun onMessage(webSocket: WebSocket, text: String) = onText(text)
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = closed()
            override fun onFailure(webSocket: WebSocket, error: Throwable, response: Response?) =
                fail(handshakeMessage(response, error))
        }

        private fun handshakeMessage(response: Response?, error: Throwable): String {
            if (response == null) return "豆包连接失败：${error.message.orEmpty()}"
            val detail = runCatching { response.body?.string() }.getOrNull()
                ?.let { body -> runCatching { JSONObject(body) }.getOrNull() }
                ?.optJSONObject("error")?.optString("message").orEmpty()
            return if (detail.isBlank()) "豆包连接失败（HTTP ${response.code}）"
            else "豆包连接失败（HTTP ${response.code}）：$detail"
        }
    }

    /** Microphone-in, text-out. Partials are the current sentence's whole tentative text. */
    inner class Listen internal constructor(
        private val apiKey: String,
        private val onPartial: (String) -> Unit
    ) {
        private val wire = Wire(apiKey, transcriptionEndpoint, "豆包听写")
        private val finalized = ArrayList<String>()
        private val finalizedItems = HashSet<String>()
        @Volatile private var currentItem = ""
        @Volatile private var currentPartial = ""
        @Volatile private var cancelled = false
        @Volatile private var closing = false
        @Volatile private var result: String? = null
        @Volatile private var failure: String? = null
        private val done = java.util.concurrent.CountDownLatch(1)
        private val reader: Thread

        init {
            reader = Thread({ read() }, "doubao-listen").apply { isDaemon = true }
        }

        fun open() {
            wire.open(listenCreate())
            reader.start()
        }

        fun send(pcm: ByteArray) {
            if (cancelled || closing || pcm.isEmpty()) return
            val ok = wire.send(JSONObject().put("type", "input_audio_buffer.append")
                .put("event_id", eventId()).put("audio", Base64.getEncoder().encodeToString(pcm)))
            if (!ok) throw ApiException("豆包连接已关闭")
        }

        fun cancel() {
            if (cancelled) return
            cancelled = true
            runCatching { wire.send(JSONObject().put("type", "session.close").put("event_id", eventId())) }
            wire.close()
            done.countDown()
            reader.interrupt()
        }

        /** Sends the end of the utterance and returns all finalized text joined in order. */
        fun finish(): String {
            if (cancelled) throw ApiException("已取消录音")
            closing = true
            val sent = wire.send(JSONObject().put("type", "session.close").put("event_id", eventId()))
            try {
                if (!done.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                    throw ApiException(if (sent) "豆包听写超时" else "豆包连接已关闭")
                }
                failure?.let { throw ApiException(it) }
                return (result ?: finalized.joinToString("")).trim()
            } finally {
                wire.close()
                reader.interrupt()
            }
        }

        private fun read() {
            try {
                while (true) {
                    val event = wire.poll(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis))
                    when (event) {
                        is Event.Failure -> { failure = event.message; done.countDown(); return }
                        is Event.Closed -> {
                            if (!closing && !cancelled) failure = "豆包连接已断开"
                            done.countDown(); return
                        }
                        is Event.Text -> {
                            val message = runCatching { JSONObject(event.json) }.getOrNull()
                                ?: run { failure = "豆包返回了无法解析的消息"; done.countDown(); return }
                            when (message.optString("type")) {
                                "conversation.item.input_audio_transcription.partial" -> {
                                    currentItem = message.optString("item_id")
                                    currentPartial = message.optString("partial_transcript")
                                    if (!cancelled) onPartial(combined())
                                }
                                "conversation.item.input_audio_transcription.completed" -> {
                                    val item = message.optString("item_id")
                                    val transcript = message.optString("transcript")
                                    if (item.isBlank() || finalizedItems.add(item)) {
                                        if (transcript.isNotBlank()) finalized += transcript
                                    }
                                    currentPartial = ""
                                    if (!cancelled) onPartial(combined())
                                }
                                "conversation.item.input_audio_transcription.failed", "session.failed", "error" -> {
                                    failure = "豆包听写失败：${wire.errorMessage(message)}"
                                    done.countDown(); return
                                }
                                "session.closed" -> {
                                    result = combined()
                                    done.countDown(); return
                                }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                failure = wire.redact(error.message ?: "豆包连接中断")
                done.countDown()
            }
        }

        private fun combined(): String {
            val prefix = finalized.joinToString("")
            return prefix + currentPartial
        }

        private fun listenCreate(): JSONObject {
            val input = JSONObject()
                .put("format", JSONObject().put("type", "pcm").put("rate", INPUT_RATE))
                .put("transcription", JSONObject().put("model", TRANSCRIPTION_MODEL))
                .put("turn_detection", JSONObject().put("type", "server_vad")
                    .put("silence_duration_ms", VAD_SILENCE_MILLIS))
            return JSONObject().put("type", "session.create").put("event_id", eventId())
                .put("session", JSONObject().put("type", "transcription")
                    .put("audio", JSONObject().put("input", input)))
        }
    }

    /** Text-in, audio-out, one sentence at a time on a single connection. */
    inner class Speak internal constructor(
        private val apiKey: String,
        private val voice: String?
    ) {
        private val wire = Wire(apiKey, dialogueEndpoint, "豆包朗读")
        private val queue = LinkedBlockingQueue<AudioEvent>()
        @Volatile private var opened = false
        @Volatile private var cancelled = false
        @Volatile private var closed = false
        private var reader: Thread? = null

        fun start() {
            if (opened) return
            openConnection()
            opened = true
        }

        /** Speaks [text]; returns false when it was interrupted before `response.done`. */
        suspend fun say(text: String, emit: suspend (ByteArray) -> Boolean): Boolean {
            if (cancelled) return false
            start()
            if (!wire.send(JSONObject().put("type", "speech_text_buffer.commit")
                    .put("event_id", eventId()).put("text", text)))
                throw ApiException("豆包连接已关闭")
            while (true) {
                currentCoroutineContext().ensureActive()
                val event = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                when (event) {
                    is AudioEvent.Delta -> if (!cancelled && !emit(event.bytes)) {
                        interrupt(); return false
                    }
                    AudioEvent.Done -> return true
                    AudioEvent.Canceled -> return false
                    is AudioEvent.Failure -> throw ApiException(event.message)
                }
            }
        }

        fun interrupt() {
            if (cancelled) return
            cancelled = true
            runCatching { wire.send(JSONObject().put("type", "response.cancel").put("event_id", eventId())) }
            queue.clear()
            reader?.interrupt()
        }

        fun finish() {
            if (closed) return
            closed = true
            runCatching { wire.send(JSONObject().put("type", "session.close").put("event_id", eventId())) }
            wire.close()
            reader?.interrupt()
        }

        fun cancel() {
            interrupt()
            finish()
        }

        private fun openConnection() {
            wire.open(dialogueCreate())
            reader = Thread({ read() }, "doubao-speak").apply { isDaemon = true; start() }
            if (!wire.send(JSONObject().put("type", "input_audio_mute.commit").put("event_id", eventId())))
                throw ApiException("豆包连接已关闭")
        }

        private fun read() {
            try {
                while (true) {
                    val event = wire.poll(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis))
                    when (event) {
                        is Event.Failure -> { queue.offer(AudioEvent.Failure(event.message)); return }
                        is Event.Closed -> { if (!cancelled) queue.offer(AudioEvent.Failure("豆包连接已关闭")); return }
                        is Event.Text -> {
                            val message = runCatching { JSONObject(event.json) }.getOrNull()
                                ?: run { queue.offer(AudioEvent.Failure("豆包返回了无法解析的消息")); return }
                            when (message.optString("type")) {
                                "response.output_audio.delta" -> {
                                    if (cancelled) continue
                                    val bytes = runCatching { Base64.getDecoder().decode(message.optString("delta")) }
                                        .getOrDefault(ByteArray(0))
                                    if (bytes.isNotEmpty() && !cancelled) queue.offer(AudioEvent.Delta(bytes))
                                }
                                "response.done" -> queue.offer(AudioEvent.Done)
                                "response.canceled" -> queue.offer(AudioEvent.Canceled)
                                "error", "session.failed", "response.failed" -> {
                                    if (!cancelled) queue.offer(AudioEvent.Failure("豆包朗读失败：${wire.errorMessage(message)}"))
                                    return
                                }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                if (!cancelled && !closed) queue.offer(AudioEvent.Failure(wire.redact(error.message ?: "豆包朗读中断")))
            }
        }

        private fun dialogueCreate(): JSONObject {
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
            return JSONObject().put("type", "session.create").put("event_id", eventId())
                .put("session", session)
        }
    }

    private sealed interface Event {
        data class Text(val json: String) : Event
        data class Failure(val message: String) : Event
        object Closed : Event
    }

    private sealed interface AudioEvent {
        data class Delta(val bytes: ByteArray) : AudioEvent
        object Done : AudioEvent
        object Canceled : AudioEvent
        data class Failure(val message: String) : AudioEvent
    }

    private fun eventId() = "evt_" + java.util.UUID.randomUUID().toString().replace("-", "")

    companion object {
        const val DEFAULT_TRANSCRIPTION_ENDPOINT =
            "wss://openspeech.bytedance.com/api/v3/speech-to-text/realtime"
        const val DEFAULT_DIALOGUE_ENDPOINT =
            "wss://openspeech.bytedance.com/api/v3/duplex/realtime/dialogue"
        const val TRANSCRIPTION_MODEL = "seed-asr-realtime-2.0"
        const val DEFAULT_MODEL = "1.2.6.1"
        const val INPUT_RATE = 16_000
        const val OUTPUT_RATE = 24_000
        const val VAD_SILENCE_MILLIS = 800
        const val DEFAULT_TIMEOUT_MILLIS = 30_000L
    }
}
