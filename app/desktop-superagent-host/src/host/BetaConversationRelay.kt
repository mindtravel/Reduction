package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionListener
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol
import org.json.JSONObject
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
    private val deliver: (String, String, String?, Long, String?, List<CardLinks.Link>, List<CardLinks.Undo>) -> Boolean =
        { id, summary, spoken, at, full, cards, undos ->
            conversation().acceptStandingReply(id, summary, spoken, at, full, cards, undos)
        },
) : AutoCloseable {
    /** One chat turn waiting for the master's terminal output, and the steps it shows meanwhile. */
    internal class Turn(val sessionId: String, val callbacks: ChatCallbacks) {
        internal val answer = CompletableFuture<String>()
        internal val calls = LinkedHashMap<String, StartedStep>()
        @Volatile internal var reply: CardLinks.Reply = CardLinks.Reply()
        internal fun claim(text: String, reply: CardLinks.Reply) {
            this.reply = reply
            answer.complete(text)
        }
        internal fun fail(failure: Throwable) { answer.completeExceptionally(failure) }
    }

    internal class StartedStep(val name: String, val at: Long)

    private data class Standing(val id: String, val summary: String, val spoken: String?,
                                val fullReply: String?, val at: Long, val cards: List<CardLinks.Link>,
                                val undos: List<CardLinks.Undo>)

    private data class Cause(val sentence: String, val at: Long)

    private val lock = Any()
    private val closed = AtomicBoolean()
    private val flushing = AtomicBoolean()
    private var masterId: String? = null
    private var inbox: SessionInbox? = null
    private var reportReply: (String) -> CardLinks.Reply = { CardLinks.Reply() }
    private val inputs = linkedSetOf<String>()
    /** A follow-up waiting on the master; carried once a turn ended with it still unread in the inbox. */
    private class Join(val joined: () -> Unit, val notJoined: (String?) -> Unit) {
        var carried = false
    }
    private val joins = LinkedHashMap<String, Join>()
    private val changedCards = ArrayList<CardLinks.Link>()
    private val callNames = HashMap<String, String>()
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
        val item = Standing("host-cause:" + sentence.hashCode() + ":" + at, sentence, sentence, null, at, emptyList(), emptyList())
        synchronized(lock) { pending.putIfAbsent(item.id, item) }
        schedule()
    }

    private val listener = object : NativeSessionListener {
        override fun inputsRead(sessionId: String, messageIds: List<String>) {
            synchronized(lock) { if (sessionId == masterId) inputs.addAll(messageIds) }
        }

        override fun output(sessionId: String, text: String) {
            if (sessionId != masterId) return
            val turn = synchronized(lock) { turns.removeFirstOrNull() }
            val cause = takeCause()
            val taken = if (cause != null) {
                clearCards()
                emptySet<String>() to CardLinks.Reply()
            } else takeReply()
            // A carried follow-up answered by an output no chat turn claims is answered by that standing line.
            finishJoins(taken.first) {
                if (turn != null) "" else lastAssistantDelivery(sessionId)
                    ?.let { runCatching { conversation().standingReplyLineId(it) }.getOrNull() }.orEmpty()
            }
            // The host's sentence stands in for the master's words in the same reply shape, so a
            // live turn accepts it exactly as a standing reply does.
            val content = cause?.let { JSONObject().put("summary", it).put("spoken", it).toString() } ?: text
            if (turn != null) { turn.claim(content, taken.second); return }
            standing(sessionId, content, taken.second)
        }

        override fun error(sessionId: String, failure: Throwable) {
            if (sessionId != masterId) return
            synchronized(lock) { changedCards.clear(); callNames.clear() }
            dropJoins()
            val turn = synchronized(lock) { turns.removeFirstOrNull() } ?: return
            failPending(turn)
            turn.fail(failure)
        }

        override fun idle(sessionId: String, cancelled: Boolean) {
            if (sessionId != masterId) return
            synchronized(lock) {
                inputs.clear()
                changedCards.clear()
                callNames.clear()
            }
            // A cancelled master is suspended and reads nothing more; otherwise it starts again
            // for any message still in its inbox.
            if (cancelled) dropJoins() else carryOrDrop()
            val turn = synchronized(lock) { turns.removeFirstOrNull() } ?: return
            failPending(turn)
            turn.fail(
                if (cancelled) CancellationException("回复已取消")
                else IllegalStateException("主会话这一轮没有产生答复"))
        }
    }

    private fun takeReply(): Pair<Set<String>, CardLinks.Reply> {
        val (ids, resolve, changed) = synchronized(lock) {
            Triple(inputs.toList().also { inputs.clear() }, reportReply, changedCards.toList().also { changedCards.clear() })
        }
        val verified = ids.fold(CardLinks.Reply()) { acc, id ->
            runCatching { resolve(id) }.getOrNull()?.let { CardLinks.merge(acc, it) } ?: acc
        }
        return ids.toSet() to CardLinks.merge(verified, CardLinks.Reply(cards = changed))
    }

    /** Registers the follow-up that may be answered by the running master turn. */
    fun awaitJoin(deliveryId: String, onJoined: () -> Unit, onNotJoined: (String?) -> Unit = {}) {
        synchronized(lock) { joins[deliveryId] = Join(onJoined, onNotJoined) }
    }

    fun forgetJoin(deliveryId: String) {
        synchronized(lock) { joins.remove(deliveryId) }
    }

    /**
     * A join is confirmed only by the message id this answer actually read. A carried follow-up
     * read now was answered by a later turn of its own, which is not a merge.
     */
    private fun finishJoins(read: Set<String>, answerLine: () -> String) {
        val answered = synchronized(lock) {
            joins.filterKeys { it in read }.also { joins.keys.removeAll(it.keys) }.values.toList()
        }
        val line by lazy(answerLine)
        for (join in answered) runCatching { if (join.carried) join.notJoined(line) else join.joined() }
        carryOrDrop()
    }

    /**
     * An unread follow-up still in the master inbox is read by the master's next turn, which the
     * session starts by itself. Any other one will never be read: its sender must run it.
     */
    private fun carryOrDrop() {
        val (master, box) = synchronized(lock) { if (joins.isEmpty()) return; masterId to inbox }
        val waiting = runCatching {
            if (master == null || box == null) emptySet()
            else (box.messages(master, SessionBox.nextStep) + box.messages(master, SessionBox.nextTurn)).mapTo(HashSet()) { it.id }
        }.getOrDefault(emptySet())
        val missed = synchronized(lock) {
            joins.forEach { (id, join) -> if (id in waiting) join.carried = true }
            joins.filterKeys { it !in waiting }.also { joins.keys.removeAll(it.keys) }.values.toList()
        }
        for (join in missed) runCatching { join.notJoined(null) }
    }

    /** The master failed, was cancelled or lost its runtime: no waiting follow-up will be read. */
    private fun dropJoins() {
        val missed = synchronized(lock) { joins.values.toList().also { joins.clear() } }
        for (join in missed) runCatching { join.notJoined(null) }
    }

    private fun clearCards() = synchronized(lock) { changedCards.clear(); inputs.clear() }

    /** Idempotent, and rebinds when a restarted runtime brings a new session owner. */
    fun attach(masterId: String, sessions: WorkerSessions, inbox: SessionInbox?, lifetime: CancelSignal? = null,
               reportReply: (String) -> CardLinks.Reply = { CardLinks.Reply() }) {
        var previous: AutoCloseable? = null
        synchronized(lock) {
            if (this.masterId == masterId && this.sessions === sessions) return
            previous = subscription
            this.masterId = masterId
            this.inbox = inbox
            this.reportReply = reportReply
            inputs.clear()
            changedCards.clear()
            callNames.clear()
            this.sessions = sessions
            subscription = sessions.subscribe(listener)
        }
        dropJoins()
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
            reportReply = { CardLinks.Reply() }
            inputs.clear()
            changedCards.clear()
            callNames.clear()
            causes.clear()
            turns.toList().also { turns.clear() }
        }
        dropJoins()
        waiting.forEach { failPending(it); it.fail(CancellationException("工作区已停止")) }
    }

    /** Registers a chat turn before its prompt is delivered, so its output is claimed first. */
    fun beginTurn(sessionId: String, callbacks: ChatCallbacks): Turn =
        Turn(sessionId, callbacks).also { synchronized(lock) { turns.addLast(it) } }

    fun cancelTurn(turn: Turn) {
        synchronized(lock) { turns.remove(turn); changedCards.clear() }
        dropJoins()
        failPending(turn)
        turn.fail(CancellationException("回复已取消"))
    }

    /**
     * A master tool notification became a step. Only the orchestrator role reaches the
     * conversation; a missing turn means the step belongs to no visible turn and is dropped.
     */
    fun observe(info: SessionInfo, type: String, value: JSONObject) {
        if (info.role != SessionRole.orchestrator) return
        when (type) {
            "tool.started" -> started(info.id, value)
            "tool.completed" -> completed(info.id, value)
        }
    }

    private fun started(sessionId: String, value: JSONObject) {
        val call = value.optJSONObject("call") ?: return
        val function = call.optJSONObject("function") ?: return
        val name = function.optString("name")
        val arguments = function.optString("arguments")
        if (name.isEmpty()) return
        val callId = call.optString("id")
        if (callId.isNotEmpty()) synchronized(lock) { callNames[callId] = name }
        if (!showsStep(name, arguments)) return
        val turn = synchronized(lock) { turns.firstOrNull { it.sessionId == sessionId } } ?: return
        synchronized(lock) { turn.calls[callId] = StartedStep(name, System.nanoTime()) }
        val phrase = stepPhrase(name, arguments)
        turn.callbacks.onToolStarted(name, phrase ?: name, arguments)
        if (phrase != null) turn.callbacks.onToolStep(phrase)
    }

    private fun completed(sessionId: String, value: JSONObject) {
        val callId = value.optString("callId")
        if (callId.isEmpty()) return
        val turn = synchronized(lock) {
            turns.firstOrNull { it.sessionId == sessionId && it.calls.containsKey(callId) }
        }
        val step = turn?.let { synchronized(lock) { it.calls.remove(callId) } }
        val name = synchronized(lock) { callNames.remove(callId) } ?: step?.name
        if (name != null && value.optBoolean("succeeded")) {
            val found = ConversationToolProtocol.receiptCardLinks(name, value.optString("result"))
            if (found.isNotEmpty()) synchronized(lock) { changedCards.addAll(found) }
        }
        if (turn == null || step == null) return
        turn.callbacks.onToolFinished(step.name, (System.nanoTime() - step.at) / 1_000_000,
            value.optBoolean("succeeded"), value.optString("result"))
    }

    /** A tool that never returned ends with its turn instead of leaving a running line behind. */
    private fun failPending(turn: Turn) {
        val pending = synchronized(lock) { turn.calls.values.toList().also { turn.calls.clear() } }
        for (step in pending) turn.callbacks.onToolFinished(step.name,
            (System.nanoTime() - step.at) / 1_000_000, false, "")
    }

    /** submit_reply is the answer itself, and a route with nothing to do has no step. */
    private fun showsStep(name: String, arguments: String): Boolean = when (name) {
        "submit_reply" -> false
        "orchestrator_route" -> routeKind(arguments) in setOf("accept", "attach", "stop")
        else -> true
    }

    private fun stepPhrase(name: String, arguments: String): String? = when (name) {
        "search_cards" -> ModelText.text("harness/superagent-beta/step/search_cards")
        "read_card" -> ModelText.text("harness/superagent-beta/step/read_card")
        "orchestrator_read" -> ModelText.text("harness/superagent-beta/step/orchestrator_read")
        "orchestrator_route" -> when (routeKind(arguments)) {
            "accept", "attach" -> ModelText.text("harness/superagent-beta/step/orchestrator_route/accept")
            "stop" -> ModelText.text("harness/superagent-beta/step/orchestrator_route/stop")
            else -> null
        }
        "orchestrator_ticket_note" -> ModelText.text("harness/superagent-beta/step/orchestrator_ticket_note")
        else -> null
    }

    private fun routeKind(arguments: String): String? =
        runCatching { JSONObject(arguments).getJSONArray("decisions").getJSONObject(0).optString("kind") }
            .getOrNull()

    private fun standing(sessionId: String, text: String, facts: CardLinks.Reply) {
        val reply = StructuredReply.parse(text)
        val summary = reply?.summary ?: text.trim()
        if (summary.isEmpty()) return
        val deliveryId = lastAssistantDelivery(sessionId) ?: return
        synchronized(lock) {
            pending.putIfAbsent(deliveryId, Standing(deliveryId, summary, reply?.spoken ?: summary,
                reply?.fullReply, System.currentTimeMillis(), facts.cards, facts.undos))
        }
        schedule()
    }

    /** The master's last answer in its history: the delivery id its standing line is written under. */
    private fun lastAssistantDelivery(sessionId: String): String? = synchronized(lock) { inbox }
        ?.messages(sessionId, SessionBox.history)
        ?.lastOrNull { it.message().optString("role") == "assistant" }
        ?.id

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
            val saved = runCatching { deliver(item.id, item.summary, item.spoken, item.at, item.fullReply, item.cards, item.undos) }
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
            reportReply = { CardLinks.Reply() }
            inputs.clear()
            changedCards.clear()
            callNames.clear()
            causes.clear()
            turns.toList().also { turns.clear() }
        }
        dropJoins()
        waiting.forEach { failPending(it); it.fail(CancellationException("工作区已停止")) }
        scheduler.shutdownNow()
    }
}
