package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.runtime.api.CancelSignal
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

private const val CAUSE_WINDOW_MS = 120_000L

/**
 * The one place beta master outputs are turned into conversation lines. The master session is
 * shared by chat turns and by the engine's own relays; an output belongs to the oldest waiting
 * chat turn, and an output nobody waits for is written into the conversation as the master's
 * next message. That keeps a relayed worker result from being dropped and keeps a chat turn's
 * own answer from being written twice.
 */
internal class BetaConversationRelay(
    private val conversation: () -> Conversation,
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "superagent-beta-conversation").apply { isDaemon = true }
    },
    /** The one place a standing reply is persisted; a test can hold it to expose concurrent flushes. */
    private val deliver: (String, String, String?, Long, String?) -> Boolean =
        { id, summary, spoken, at, full -> conversation().acceptStandingReply(id, summary, spoken, at, full) },
) : AutoCloseable {
    /** One chat turn waiting for the master's terminal output. */
    internal class Turn {
        internal val answer = CompletableFuture<String>()
        internal fun claim(text: String) { answer.complete(text) }
        internal fun fail(failure: Throwable) { answer.completeExceptionally(failure) }
    }

    private data class Standing(val id: String, val summary: String, val spoken: String?,
                                val fullReply: String?, val at: Long)

    private data class Cause(val sentence: String, val at: Long)

    private val lock = Any()
    private val closed = AtomicBoolean()
    private val flushing = AtomicBoolean()
    private var masterId: String? = null
    private var inbox: SessionInbox? = null
    private var sessions: WorkerSessions? = null
    private var subscription: AutoCloseable? = null
    private val turns = ArrayDeque<Turn>()
    private val pending = LinkedHashMap<String, Standing>()
    private val causes = ArrayDeque<Cause>()

    /** The next master output states this host fact instead of the model's own guess at a cause. */
    fun expectHostCause(sentence: String) {
        if (sentence.isEmpty()) return
        synchronized(lock) { causes.addLast(Cause(sentence, System.currentTimeMillis())) }
    }

    private fun takeCause(): String? = synchronized(lock) {
        val now = System.currentTimeMillis()
        while (causes.isNotEmpty() && now - causes.first().at > CAUSE_WINDOW_MS) causes.removeFirst()
        causes.removeFirstOrNull()?.sentence
    }

    /** A host fact with no master turn behind it: written as the master's standing reply. */
    fun deliverHostCause(sentence: String) {
        if (sentence.isEmpty()) return
        val at = System.currentTimeMillis()
        val item = Standing("host-cause:" + sentence.hashCode() + ":" + at, sentence, sentence, null, at)
        synchronized(lock) { pending.putIfAbsent(item.id, item) }
        schedule()
    }

    private val listener = object : NativeSessionListener {
        override fun output(sessionId: String, text: String) {
            if (sessionId != masterId) return
            val turn = synchronized(lock) { turns.removeFirstOrNull() }
            val content = takeCause() ?: text
            if (turn != null) { turn.claim(content); return }
            standing(sessionId, content)
        }

        override fun error(sessionId: String, failure: Throwable) {
            if (sessionId != masterId) return
            synchronized(lock) { turns.removeFirstOrNull() }?.fail(failure)
        }

        override fun idle(sessionId: String, cancelled: Boolean) {
            if (sessionId != masterId) return
            synchronized(lock) { turns.removeFirstOrNull() }?.fail(
                if (cancelled) CancellationException("回复已取消")
                else IllegalStateException("主会话这一轮没有产生答复"))
        }
    }

    /** Idempotent, and rebinds when a restarted runtime brings a new session owner. */
    fun attach(masterId: String, sessions: WorkerSessions, inbox: SessionInbox?, lifetime: CancelSignal? = null) {
        var previous: AutoCloseable? = null
        synchronized(lock) {
            if (this.masterId == masterId && this.sessions === sessions) return
            previous = subscription
            this.masterId = masterId
            this.inbox = inbox
            this.sessions = sessions
            subscription = sessions.subscribe(listener)
        }
        previous?.close()
        lifetime?.onCancel { detach(sessions) }
    }

    /** The runtime went away; keep the scheduler and any undelivered result for its successor. */
    private fun detach(owner: WorkerSessions) {
        val waiting = synchronized(lock) {
            if (sessions !== owner) return
            subscription?.close()
            subscription = null
            sessions = null
            masterId = null
            inbox = null
            causes.clear()
            turns.toList().also { turns.clear() }
        }
        waiting.forEach { it.fail(CancellationException("工作区已停止")) }
    }

    /** Registers a chat turn before its prompt is delivered, so its output is claimed first. */
    fun beginTurn(): Turn = Turn().also { synchronized(lock) { turns.addLast(it) } }

    fun cancelTurn(turn: Turn) {
        synchronized(lock) { turns.remove(turn) }
        turn.fail(CancellationException("回复已取消"))
    }

    private fun standing(sessionId: String, text: String) {
        val reply = StructuredReply.parse(text)
        val summary = reply?.summary ?: text.trim()
        if (summary.isEmpty()) return
        val deliveryId = synchronized(lock) { inbox }
            ?.messages(sessionId, SessionBox.history)
            ?.lastOrNull { it.message().optString("role") == "assistant" }
            ?.id ?: return
        synchronized(lock) {
            pending.putIfAbsent(deliveryId, Standing(deliveryId, summary, reply?.spoken ?: summary,
                reply?.fullReply, System.currentTimeMillis()))
        }
        schedule()
    }

    private fun schedule() {
        if (closed.get() || scheduler.isShutdown) return
        if (!flushing.compareAndSet(false, true)) return
        scheduler.execute(::flush)
    }

    private fun flush() {
        val queued: List<Standing>
        synchronized(lock) { queued = pending.values.toList() }
        var retry = false
        for (item in queued) {
            val saved = runCatching { deliver(item.id, item.summary, item.spoken, item.at, item.fullReply) }
                .getOrDefault(false)
            if (saved) synchronized(lock) { pending.remove(item.id) } else retry = true
        }
        flushing.set(false)
        if (closed.get()) return
        // A relayed result can be queued while this flush is running. If the flush had no failed
        // item it must still look again: otherwise that newly queued result waits forever.
        if (!synchronized(lock) { pending.isNotEmpty() }) return
        if (retry) runCatching { scheduler.schedule(::flush, 1, TimeUnit.SECONDS) }
        else schedule()
    }

    /** Permanent shutdown of the relay itself, not of one runtime it follows. */
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val waiting = synchronized(lock) {
            pending.clear()
            subscription?.close()
            subscription = null
            sessions = null
            masterId = null
            inbox = null
            causes.clear()
            turns.toList().also { turns.clear() }
        }
        waiting.forEach { it.fail(CancellationException("工作区已停止")) }
        scheduler.shutdownNow()
    }
}
