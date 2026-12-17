package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role

/**
 * Decides which part of a session's stored history is sent to the model. The stored history is
 * never changed; a memory system replaces this one interface.
 */
interface SessionContext {
    /** Index of the first history message to send. It never moves backwards within one session. */
    fun start(history: List<ChatMessage>): Int
    /** The provider refused the request as too long: send less from now on. False when nothing is left to give up. */
    fun tighten(): Boolean
    /** Messages actually sent after [start]. Stored history is never changed; a memory system may rewrite them. */
    fun outgoing(history: List<ChatMessage>, start: Int): List<ChatMessage> = history.subList(start, history.size)
    /** Replaces older pictures with text in outgoing requests; a measurement context keeps the history as it is. */
    val trimsPictures: Boolean get() = true
    /** Called on the turn thread before a request is built. May start background work; must not block. */
    fun prepare(history: List<ChatMessage>) {}
    /** One message placed before the kept history (for example an earlier-conversation summary), or null. */
    fun preface(history: List<ChatMessage>): ChatMessage? = null
    /** Releases background resources owned by this context. */
    fun close() {}

    /** Sends the stored history as it is. For measurements of request building only. */
    object Whole : SessionContext {
        override fun start(history: List<ChatMessage>) = 0
        override fun tighten() = false
        override val trimsPictures = false
    }
}

/**
 * Sends the most recent turns. Once the sent part passes [highBytes] it is cut back to [lowBytes] in
 * one step, so the request keeps the same beginning between two cuts. A cut lands on a user message:
 * a tool call and its result always stay together, and the latest turn is always sent whole.
 */
class RecentTurns(private val highBytes: Long = HIGH_BYTES, private val lowBytes: Long = LOW_BYTES) : SessionContext {
    private var start = 0
    private var divisor = 1

    init { require(lowBytes in 1..highBytes) }

    @Synchronized override fun start(history: List<ChatMessage>): Int {
        if (start > history.size) start = 0
        val remaining = remainingLocked(history)
        if (remaining <= highBytes / divisor) return start
        start = boundaryLocked(history, start, lowBytes / divisor)
        return start
    }

    @Synchronized override fun tighten(): Boolean {
        if (divisor >= MAX_DIVISOR) return false
        divisor *= 2
        return true
    }

    internal fun currentStart(): Int = synchronized(this) { start }
    internal fun restoreStart(value: Int) { synchronized(this) { start = value.coerceAtLeast(0) } }
    internal fun divisor(): Int = synchronized(this) { divisor }
    internal fun restoreTightening(value: Int) { synchronized(this) {
        divisor = if (value in 1..MAX_DIVISOR && value and (value - 1) == 0) value else 1
    } }
    internal fun cutTo(value: Int) { synchronized(this) { start = value.coerceAtLeast(0) } }
    internal fun highBudget(): Long = synchronized(this) { highBytes / divisor }
    internal fun lowBudget(): Long = synchronized(this) { lowBytes / divisor }
    internal fun remaining(history: List<ChatMessage>): Long = synchronized(this) {
        if (start > history.size) 0L else remainingLocked(history)
    }
    /** Boundary a cut to the low mark would use on this history right now. */
    internal fun cutBoundary(history: List<ChatMessage>): Int = synchronized(this) {
        if (start > history.size) start = 0
        boundaryLocked(history, start, lowBytes / divisor)
    }
    private fun remainingLocked(history: List<ChatMessage>): Long {
        var total = 0L
        for (index in start until history.size) total += bytes(history[index])
        return total
    }
    private fun boundaryLocked(history: List<ChatMessage>, from: Int, low: Long): Int {
        var remaining = 0L
        for (index in from until history.size) remaining += bytes(history[index])
        var latestTurn = from
        for (index in from until history.size) {
            if (index > from && history[index].role == Role.USER) {
                latestTurn = index
                if (remaining <= low) break
            }
            remaining -= bytes(history[index])
        }
        return latestTurn
    }

    companion object {
        /** About 200 000 and 120 000 tokens: measured requests carry at least three bytes per token. */
        const val HIGH_BYTES = 600_000L
        const val LOW_BYTES = 360_000L
        private const val MAX_DIVISOR = 16
        private const val PICTURE_BYTES = 6_000L

        fun bytes(message: ChatMessage): Long {
            var total = (message.content?.toByteArray(Charsets.UTF_8)?.size ?: 0).toLong()
            for (call in message.toolCalls) total += call.name.length + call.arguments.toByteArray(Charsets.UTF_8).size
            // A picture costs the model about as much as this much text, whatever its file size.
            return total + message.images.size * PICTURE_BYTES + 16
        }

        internal fun bytesBetween(history: List<ChatMessage>, from: Int, to: Int): Long {
            var total = 0L
            for (index in from until minOf(to, history.size)) total += bytes(history[index])
            return total
        }
    }
}
