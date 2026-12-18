package com.mindtravel.reduction.plugin.standard.voice.model

import com.mindtravel.reduction.runtime.api.ApiException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.Base64
import java.util.concurrent.CountDownLatch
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
 * 每次听一段、每次说一句各有一个只能完成一次的结果（[Turn]）。只有读 WebSocket 的线程能
 * 完成它，连接关闭和读线程退出也会完成它。打断/取消只表达意图：发协议消息，之后到达的音频
 * 或暂定文字由读线程丢弃，谁也不轮询标志。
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

    /** One press-to-talk utterance. Send microphone frames, read partials, then [Listen.finish] for the final text. */
    fun listen(apiKey: String, onPartial: (finalized: String, tentative: String) -> Unit): Listen =
        Listen(apiKey, false, onPartial).also { it.begin() }

    /** Like [listen], but on a connection of its own even when a prepared one is waiting. */
    fun listenFresh(apiKey: String, onPartial: (finalized: String, tentative: String) -> Unit): Listen =
        Listen(apiKey, true, onPartial).also { it.begin() }

    /**
     * Opens the next listen connection ahead of the key press, so the press itself waits for nothing.
     * A spare that the service closed, or that sat too long, is simply thrown away.
     */
    fun prewarm(apiKey: String) {
        if (apiKey.isBlank()) return
        spare.get()?.let { if (it.unusable(apiKey) == null) return }
        if (!warming.compareAndSet(false, true)) return
        Thread({
            val wire = Wire(apiKey, transcriptionEndpoint, "豆包听写")
            try {
                wire.open(listenCreate())
                spare.getAndSet(Spare(apiKey, wire, System.nanoTime()))?.wire?.close()
            } catch (_: Throwable) {
                wire.close()
            } finally {
                warming.set(false)
            }
        }, "doubao-listen-prewarm").apply { isDaemon = true; start() }
    }

    private inner class Spare(val key: String, val wire: Wire, val openedNs: Long) {
        fun ageMillis() = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - openedNs)

        /** Why this spare must not carry a press, or null when it can. */
        fun unusable(apiKey: String): String? = when {
            key != apiKey -> "key"
            wire.dead -> "closed"
            ageMillis() >= SPARE_MAX_AGE_MILLIS -> "age"
            else -> wire.queuedEnd()
        }
    }
    private val spare = java.util.concurrent.atomic.AtomicReference<Spare?>()
    private val warming = java.util.concurrent.atomic.AtomicBoolean(false)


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

    /** One spoken reply. Text may be committed句-by-句; audio is forwarded as it arrives. */
    fun speak(apiKey: String, voice: String?): Speak = Speak(apiKey, voice)

    private fun deadline() =
        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis)

    private inner class Wire(
        private val apiKey: String,
        private val endpoint: String,
        private val type: String
    ) {
        val incoming = LinkedBlockingQueue<Event>()
        private val opened = CountDownLatch(1)
        @Volatile var socket: WebSocket? = null
        @Volatile protected var failure: String? = null
        /** The service or the network ended this connection. */
        @Volatile var dead = false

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

        /**
         * Nobody reads a spare while it waits, so an end the service already sent (an error, a failed
         * or closed session) sits unread in [incoming]; a press must not inherit it.
         */
        fun queuedEnd(): String? = incoming.firstNotNullOfOrNull { event ->
            when (event) {
                is Event.Failure -> "failure"
                Event.Closed -> "closed"
                is Event.Text -> runCatching { JSONObject(event.json).optString("type") }.getOrNull()
                    ?.takeIf { it in ENDING_EVENTS }
            }
        }

        protected fun onText(text: String) {
            incoming.offer(Event.Text(text))
        }

        protected fun fail(message: String) {
            failure = redact(message)
            dead = true
            opened.countDown()
            incoming.offer(Event.Failure(failure.orEmpty()))
        }

        protected fun closed() {
            dead = true
            incoming.offer(Event.Closed)
        }

        fun poll(deadline: Long): Event {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0) throw ApiException("豆包响应超时")
            return incoming.poll(remaining, TimeUnit.NANOSECONDS) ?: throw ApiException("豆包响应超时")
        }

        @Synchronized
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
        fresh: Boolean,
        private val onPartial: (finalized: String, tentative: String) -> Unit
    ) {
        private val offered = if (fresh) null else spare.getAndSet(null)
        /** Why the prepared connection on offer was thrown away, or null when none was or it was used. */
        val spareDiscarded: String? = offered?.unusable(apiKey)
        /** Age of the prepared connection on offer when this press took it, or null when none was. */
        val spareAgeMillis: Long? = offered?.ageMillis()
        private val adopted = offered?.takeIf { spareDiscarded == null }?.wire
        private val wire = adopted ?: Wire(apiKey, transcriptionEndpoint, "豆包听写")
        private val prepared = adopted != null
        /** True when this press runs on the connection prepared after the previous one. */
        val usedSpare: Boolean get() = prepared
        /** True when the session had already ended (closed or failed) before [finish] was asked for. */
        @Volatile var endedBeforeFinish = false
            private set
        /** True when the press was cancelled; its outcome is not a failure to recover from. */
        val cancelled: Boolean get() = turn.cancelled.get()
        /** True when the connection never became ready. */
        val connectFailed: Boolean get() = openFailure != null
        /** Frames spoken before the connection is ready; sent first, in order, once it is. */
        private val waiting = ArrayDeque<ByteArray>()
        private var waitingBytes = 0
        private val gate = Any()
        private var connected = false
        @Volatile private var openFailure: String? = null
        private val settled = CountDownLatch(1)
        private val startedNs = System.nanoTime()
        @Volatile private var firstPartialReported = false
        private val turn = Turn<String>()
        private val finalized = ArrayList<String>()
        private val finalizedItems = HashSet<String>()
        private var currentItem = ""
        private var currentPartial = ""
        private val reader: Thread
        private val readerStopped = CountDownLatch(1)

        init {
            reader = Thread({ read() }, "doubao-listen").apply { isDaemon = true }
            if (offered != null && spareDiscarded != null) {
                offered.wire.close()
                diagnostics("听写备用连接作废：$spareDiscarded ${spareAgeMillis} 毫秒")
            }
        }

        /** Returns at once. The microphone can start now; what it hears is kept until the connection is ready. */
        internal fun begin() {
            if (prepared) { ready(); return }
            Thread({
                try {
                    wire.open(listenCreate())
                    ready()
                } catch (error: Throwable) {
                    openFailure = wire.redact(error.message ?: "豆包连接失败")
                    wire.close()
                    complete(if (turn.cancelled.get()) Outcome.Cancelled else Outcome.Failed(openFailure.orEmpty()))
                    readerStopped.countDown()
                    settled.countDown()
                }
            }, "doubao-listen-open").apply { isDaemon = true; start() }
        }

        private fun ready() {
            synchronized(gate) {
                if (!turn.cancelled.get()) for (frame in waiting) append(frame)
                waiting.clear(); waitingBytes = 0
                connected = true
            }
            diagnostics("听写连接就绪 ${(System.nanoTime() - startedNs) / 1_000_000} 毫秒" + (if (prepared) "（已预备）" else ""))
            reader.start()
            if (turn.cancelled.get()) runCatching { wire.send(JSONObject().put("type", "session.close").put("event_id", eventId())) }
            settled.countDown()
        }

        private fun append(pcm: ByteArray): Boolean = wire.send(JSONObject().put("type", "input_audio_buffer.append")
            .put("event_id", eventId()).put("audio", Base64.getEncoder().encodeToString(pcm)))

        fun send(pcm: ByteArray) {
            openFailure?.let { throw ApiException(it) }
            if (pcm.isEmpty() || turn.cancelled.get() || turn.finishing.get() || turn.result.isCompleted) return
            val held = synchronized(gate) {
                if (connected) null
                else if (waitingBytes + pcm.size <= MAX_WAITING_BYTES) { waiting.addLast(pcm); waitingBytes += pcm.size; true }
                else false
            }
            if (held == true) return
            // The waiting room is full: nothing is dropped, the sender waits for the connection instead.
            if (held == false && !settled.await(timeoutMillis, TimeUnit.MILLISECONDS)) throw ApiException("豆包连接超时")
            openFailure?.let { throw ApiException(it) }
            if (turn.cancelled.get() || turn.result.isCompleted) return
            if (!synchronized(gate) { append(pcm) }) throw ApiException("豆包连接已关闭")
        }

        /** Asks for the end without pretending the utterance has ended; the reader owns the result. */
        fun cancel() {
            if (!turn.cancelled.compareAndSet(false, true)) return
            runCatching { wire.send(JSONObject().put("type", "session.close").put("event_id", eventId())) }
            if (turn.result.isCompleted) wire.close()
        }

        /** Sends the end of the utterance and returns all finalized text joined in order. */
        fun finish(): String {
            if (turn.cancelled.get()) {
                wire.close()
                throw ApiException("已取消录音")
            }
            // Everything spoken before the connection was ready must reach the service before the end is announced.
            if (!settled.await(timeoutMillis, TimeUnit.MILLISECONDS)) {
                wire.close()
                throw ApiException("豆包连接超时")
            }
            openFailure?.let { throw ApiException(it) }
            endedBeforeFinish = turn.result.isCompleted
            turn.finishing.set(true)
            val sent = wire.send(JSONObject().put("type", "session.close").put("event_id", eventId()))
            val outcome = try {
                turn.awaitBlocking()
            } finally {
                wire.close()
            }
            return when (outcome) {
                is Outcome.Completed -> outcome.value.trim()
                Outcome.Cancelled -> throw ApiException("已取消录音")
                is Outcome.Failed -> throw ApiException(outcome.message)
                Outcome.Closed -> throw ApiException(if (sent) "豆包听写超时" else "豆包连接已关闭")
            }
        }

        internal fun awaitReaderStopped(millis: Long = 2_000): Boolean =
            readerStopped.await(millis, TimeUnit.MILLISECONDS)

        private fun read() {
            try {
                while (true) {
                    when (val event = wire.poll(deadline())) {
                        is Event.Failure -> {
                            complete(if (turn.cancelled.get()) Outcome.Cancelled else Outcome.Failed(event.message))
                            return
                        }
                        Event.Closed -> {
                            complete(if (turn.cancelled.get()) Outcome.Cancelled else Outcome.Closed)
                            return
                        }
                        is Event.Text -> {
                            val message = runCatching { JSONObject(event.json) }.getOrNull()
                            if (message == null) {
                                complete(Outcome.Failed("豆包返回了无法解析的消息"))
                                return
                            }
                            when (message.optString("type")) {
                                "conversation.item.input_audio_transcription.partial" -> {
                                    if (turn.cancelled.get()) continue
                                    currentItem = message.optString("item_id")
                                    currentPartial = message.optString("partial_transcript")
                                    if (!firstPartialReported && currentPartial.isNotBlank()) {
                                        firstPartialReported = true
                                        diagnostics("听写首字 ${(System.nanoTime() - startedNs) / 1_000_000} 毫秒")
                                    }
                                    onPartial(finalizedPrefix(), currentPartial)
                                }
                                "conversation.item.input_audio_transcription.completed" -> {
                                    if (turn.cancelled.get()) continue
                                    val item = message.optString("item_id")
                                    val transcript = message.optString("transcript")
                                    if (item.isBlank() || finalizedItems.add(item)) {
                                        if (transcript.isNotBlank()) finalized += transcript
                                    }
                                    currentPartial = ""
                                    onPartial(finalizedPrefix(), "")
                                }
                                "conversation.item.input_audio_transcription.failed", "session.failed", "error" -> {
                                    complete(if (turn.cancelled.get()) Outcome.Cancelled
                                    else Outcome.Failed("豆包听写失败：${wire.errorMessage(message)}"))
                                    return
                                }
                                "session.closed" -> {
                                    complete(when {
                                        turn.cancelled.get() -> Outcome.Cancelled
                                        turn.finishing.get() -> Outcome.Completed(combined())
                                        else -> Outcome.Closed
                                    })
                                    return
                                }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                // A failed read is a connection failure: it must be reported, not silently turned into a cancel.
                complete(Outcome.Failed(wire.redact(error.message ?: "豆包听写中断")))
            } finally {
                if (!turn.result.isCompleted) {
                    turn.complete(if (turn.cancelled.get()) Outcome.Cancelled else Outcome.Closed)
                }
                wire.close()
                readerStopped.countDown()
            }
        }

        private fun complete(outcome: Outcome<String>) {
            turn.complete(outcome)
        }

        private fun combined(): String = finalizedPrefix() + currentPartial

        private fun finalizedPrefix(): String = finalized.joinToString("")

    }

    /** Text-in, audio-out, one sentence at a time on a single connection. */
    inner class Speak internal constructor(
        private val apiKey: String,
        private val voice: String?
    ) {
        private val wire = Wire(apiKey, dialogueEndpoint, "豆包朗读")
        @Volatile private var active: Turn<Boolean>? = null
        @Volatile private var opened = false
        @Volatile private var finished = false
        private var reader: Thread? = null
        private val readerStopped = CountDownLatch(1)

        @Synchronized
        fun start() {
            if (opened) return
            openConnection()
            opened = true
        }

        /** Speaks [text]; returns false when it was interrupted before `response.done`. */
        suspend fun say(text: String, emit: suspend (ByteArray) -> Boolean): Boolean {
            start()
            if (finished) throw ApiException("豆包连接已关闭")
            val turn = Turn<Boolean>()
            active = turn
            if (!wire.send(JSONObject().put("type", "speech_text_buffer.commit")
                    .put("event_id", eventId()).put("text", text)))
                throw ApiException("豆包连接已关闭")
            val outcome = try {
                pump(turn, emit)
            } catch (cancelled: CancellationException) {
                // Coroutine cancellation ends the wait at once and takes the same cancel path.
                requestCancel(turn)
                throw cancelled
            }
            return when (outcome) {
                is Outcome.Completed -> true
                Outcome.Cancelled -> false
                is Outcome.Failed -> throw ApiException(outcome.message)
                Outcome.Closed -> throw ApiException("豆包连接已断开")
            }
        }

        /** Only asks the provider to stop; the reader decides when this sentence has ended. */
        fun interrupt() {
            active?.let(::requestCancel)
        }

        fun finish() {
            if (finished) return
            finished = true
            runCatching { wire.send(JSONObject().put("type", "session.close").put("event_id", eventId())) }
            wire.close()
        }

        fun cancel() {
            interrupt()
            finish()
        }

        internal fun awaitReaderStopped(millis: Long = 2_000): Boolean =
            readerStopped.await(millis, TimeUnit.MILLISECONDS)

        private fun requestCancel(turn: Turn<Boolean>) {
            if (!turn.cancelled.compareAndSet(false, true)) return
            runCatching { wire.send(JSONObject().put("type", "response.cancel").put("event_id", eventId())) }
        }

        @OptIn(ExperimentalCoroutinesApi::class)
        private suspend fun pump(turn: Turn<Boolean>, emit: suspend (ByteArray) -> Boolean): Outcome<Boolean> {
            var audioClosed = false
            while (true) {
                var chunk: ByteArray? = null
                val outcome = select<Outcome<Boolean>?> {
                    turn.result.onAwait { it }
                    if (!audioClosed) turn.audio.onReceiveCatching { received ->
                        if (received.isClosed) audioClosed = true
                        else if (!turn.cancelled.get()) chunk = received.getOrNull()
                        null
                    }
                }
                if (outcome != null) {
                    // Play the pieces that were already queued before `response.done`; on any other
                    // outcome the sentence was interrupted or failed, so the reader dropped them.
                    if (outcome is Outcome.Completed && !drain(turn, emit)) return Outcome.Cancelled
                    return outcome
                }
                val bytes = chunk ?: continue
                if (!turn.cancelled.get() && !emit(bytes)) {
                    interrupt()
                    return Outcome.Cancelled
                }
            }
        }

        private suspend fun drain(turn: Turn<Boolean>, emit: suspend (ByteArray) -> Boolean): Boolean {
            while (true) {
                val bytes = turn.audio.tryReceive().getOrNull() ?: return true
                if (!turn.cancelled.get() && !emit(bytes)) return false
            }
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
                    when (val event = wire.poll(deadline())) {
                        is Event.Failure -> {
                            completeActive(Outcome.Failed(event.message))
                            return
                        }
                        Event.Closed -> {
                            completeActive(Outcome.Closed)
                            return
                        }
                        is Event.Text -> {
                            val message = runCatching { JSONObject(event.json) }.getOrNull()
                            if (message == null) {
                                completeActive(Outcome.Failed("豆包返回了无法解析的消息"))
                                return
                            }
                            val turn = active ?: continue
                            when (message.optString("type")) {
                                "response.output_audio.delta" -> {
                                    if (turn.cancelled.get()) continue
                                    val bytes = runCatching { Base64.getDecoder().decode(message.optString("delta")) }
                                        .getOrDefault(ByteArray(0))
                                    if (bytes.isNotEmpty()) turn.audio.trySend(bytes)
                                }
                                "response.done" ->
                                    complete(turn, if (turn.cancelled.get()) Outcome.Cancelled
                                    else Outcome.Completed(true))
                                "response.canceled" -> complete(turn, Outcome.Cancelled)
                                "error", "session.failed", "response.failed" -> {
                                    completeActive(Outcome.Failed("豆包朗读失败：${wire.errorMessage(message)}"))
                                    return
                                }
                            }
                        }
                    }
                }
            } catch (error: Throwable) {
                // Expiry is a connection failure with its reason, even after an interrupt was asked for.
                val turn = active
                if (turn != null) complete(turn, Outcome.Failed(wire.redact(error.message ?: "豆包朗读中断")))
            } finally {
                completeActive(Outcome.Closed)
                active = null
                wire.close()
                readerStopped.countDown()
            }
        }

        private fun completeActive(outcome: Outcome<Boolean>) {
            val turn = active ?: return
            complete(turn, if (turn.cancelled.get()) Outcome.Cancelled else outcome)
        }

        private fun complete(turn: Turn<Boolean>, outcome: Outcome<Boolean>) {
            turn.complete(outcome)
            if (active === turn) active = null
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

    /**
     * The one result of a listen/finish or one `say()`. [complete] can succeed once; only the reader
     * thread calls it (a closed connection and the reader exiting also complete it).
     */
    private class Turn<T> {
        val result = CompletableDeferred<Outcome<T>>()
        val audio = Channel<ByteArray>(Channel.UNLIMITED)
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val finishing = java.util.concurrent.atomic.AtomicBoolean(false)

        fun complete(outcome: Outcome<T>): Boolean {
            if (!result.complete(outcome)) return false
            audio.close()
            return true
        }

        fun awaitBlocking(): Outcome<T> = runBlocking { result.await() }
    }

    private sealed interface Outcome<out T> {
        data class Completed<T>(val value: T) : Outcome<T>
        object Cancelled : Outcome<Nothing>
        data class Failed(val message: String) : Outcome<Nothing>
        object Closed : Outcome<Nothing>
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
        /** A prepared connection older than this is not trusted; the next press opens its own. */
        const val SPARE_MAX_AGE_MILLIS = 20_000L
        /** Half a minute of 16 kHz speech: more than any connection wait that still succeeds. */
        const val MAX_WAITING_BYTES = 960_000
        const val DEFAULT_TIMEOUT_MILLIS = 30_000L
        /** Service events that end a listen session; one already queued makes a spare unusable. */
        private val ENDING_EVENTS = setOf("error", "session.failed", "session.closed",
            "conversation.item.input_audio_transcription.failed")
    }
}
