package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.runtime.api.events.NativeEvent
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.sun.net.httpserver.HttpExchange
import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStream
import java.util.Base64
import java.util.concurrent.Executors
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog

class PageLink(initialHistoryReader: () -> String = { "[]" }, private val queueCapacity: Int = 128,
               playingId: () -> String? = { null }) : EventSink {
    private val lock = Any()
    private val chat = ChatStreamState(playingId)
    private val pages = linkedSetOf<Subscription>()
    @Volatile var historyReader: () -> String = initialHistoryReader
    fun hasSubscribers(): Boolean = synchronized(lock) { pages.any { !it.closed } }

    internal class Subscription(capacity: Int, private val onDrop: () -> Unit) : AutoCloseable {
        private val queue = java.util.concurrent.ArrayBlockingQueue<ByteArray>(capacity)
        private val ended = java.util.concurrent.atomic.AtomicBoolean()
        val closed get() = ended.get()
        fun offer(bytes: ByteArray): Boolean {
            if (closed) return false
            if (queue.offer(bytes)) return true
            close(); return false
        }
        fun poll(milliseconds: Long): ByteArray? = queue.poll(milliseconds, java.util.concurrent.TimeUnit.MILLISECONDS)
        override fun close() {
            if (!ended.compareAndSet(false, true)) return
            queue.clear(); queue.offer(byteArrayOf())
            closers.execute { runCatching(onDrop) }
        }
    }

    /** Told of every event as well: there is more to the application than its page. */
    @Volatile
    var onEvent: (NativeEvent) -> Unit = {}

    override fun emit(event: NativeEvent) {
        synchronized(lock) {
            val epoch = chat.epoch
            val message = chat.accept(event)
            if (epoch != chat.epoch) { pages.forEach { it.close() }; pages.clear() }
            enqueue(message)
        }
        runCatching { onEvent(event) }
    }

    /** Something for the page's own machinery rather than for the app's page code. */
    fun audio(session: Long, pcm: ByteArray, playbackGeneration: String? = null) =
        send(JSONObject().put("signal","audio").put("session",session).put("pcm",Base64.getEncoder().encodeToString(pcm)).putOpt("playbackGeneration", playbackGeneration))
    fun audioEnd(session: Long, playbackGeneration: String? = null) = send(JSONObject().put("signal","audioEnd").put("session",session).putOpt("playbackGeneration", playbackGeneration))
    fun audioStop(session: Long, playbackGeneration: String) = send(JSONObject().put("signal","audioStop").put("session", session).put("playbackGeneration", playbackGeneration))
    fun gazeSelection(binding: Pair<String,String>) = send(JSONObject().put("signal","gazeSelection")
        .put("id",binding.first).put("epoch",binding.second))
    fun askApproval(id: String, title: String, message: String) =
        send(JSONObject().put("signal","approval").put("id",id).put("title",title).put("message",message))
    fun approvalResolved(id: String, outcome: String) =
        send(JSONObject().put("signal","approvalResolved").put("id",id).put("outcome",outcome))

    private fun send(message: JSONObject) = synchronized(lock) { enqueue(message) }

    private fun enqueue(message: JSONObject) {
        val line = "data: $message\n\n".toByteArray(Charsets.UTF_8)
        pages.removeAll { !it.offer(line) }
    }

    /** Storage is read before taking the stream lock; a changed turn retries the read. */
    internal fun subscribe(onDrop: () -> Unit = {}): Subscription {
        while (true) {
            val revision = synchronized(lock) { chat.historyRevision }
            val history = JSONArray(historyReader())
            val subscription = synchronized(lock) {
                if (revision != chat.historyRevision) null
                else {
                    val snapshot = chat.snapshot(history)
                    Subscription(queueCapacity, onDrop).also {
                        check(it.offer("data: $snapshot\n\n".toByteArray(Charsets.UTF_8)))
                        pages += it
                    }
                }
            }
            if (subscription != null) return subscription
        }
    }

    internal fun writeTo(subscription: Subscription, out: OutputStream) {
        try {
            while (!subscription.closed) {
                // A page that navigated away leaves a dead socket: notice within a beat so the
                // subscriber cannot hold a request thread for a quarter minute.
                val bytes = subscription.poll(2_000)
                if (subscription.closed) break
                out.write(bytes ?: ": still here\n\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
        } finally {
            synchronized(lock) { pages.remove(subscription) }
            subscription.close()
        }
    }

    /** Keeps [exchange] open as a page's event stream until the page goes away. */
    fun serve(exchange: HttpExchange) {
        val subscription = try { subscribe { exchange.close() } } catch (_: Exception) {
            // A failed read must not manufacture empty history or escape into the model thread.
            exchange.responseHeaders.add("Retry-After", "1")
            exchange.sendResponseHeaders(503, -1); exchange.close(); return
        }
        try {
            exchange.responseHeaders.add("Content-Type", "text/event-stream; charset=utf-8")
            exchange.responseHeaders.add("Cache-Control", "no-store")
            exchange.sendResponseHeaders(200, 0)
            runCatching { com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current?.status()?.optJSONArray("warnings") }
                .getOrNull()?.let { warnings ->
                    for (index in 0 until warnings.length()) onError("diagnostic-storage", warnings.getJSONObject(index).getString("message"))
                }
            writeTo(subscription, exchange.responseBody)
        } catch (_: Exception) {
            // The failed connection is isolated from every other page and the task producer.
        } finally {
            synchronized(lock) { pages.remove(subscription) }
            subscription.close(); exchange.close()
        }
    }

    private companion object {
        val closers = Executors.newCachedThreadPool { runnable -> Thread(runnable, "reduction-page-close").apply { isDaemon = true } }
    }
}
