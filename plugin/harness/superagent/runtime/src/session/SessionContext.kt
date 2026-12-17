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
    /** Replaces older screenshots with text in outgoing requests; a measurement context keeps the history as it is. */
    val trimsPictures: Boolean get() = true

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
        var remaining = 0L
        for (index in start until history.size) remaining += bytes(history[index])
        if (remaining <= highBytes / divisor) return start
        val low = lowBytes / divisor
        var latestTurn = start
        for (index in start until history.size) {
            if (index > start && history[index].role == Role.USER) {
                latestTurn = index
                if (remaining <= low) break
            }
            remaining -= bytes(history[index])
        }
        start = latestTurn
        return start
    }

    @Synchronized override fun tighten(): Boolean {
        if (divisor >= MAX_DIVISOR) return false
        divisor *= 2
        return true
    }

    companion object {
        /** About 200 000 and 120 000 tokens: measured requests carry at least three bytes per token. */
        const val HIGH_BYTES = 600_000L
        const val LOW_BYTES = 360_000L
        private const val MAX_DIVISOR = 16

        fun bytes(message: ChatMessage): Long {
            var total = (message.content?.toByteArray(Charsets.UTF_8)?.size ?: 0).toLong()
            for (call in message.toolCalls) total += call.name.length + call.arguments.toByteArray(Charsets.UTF_8).size
            for (image in message.images) total += image.base64.length.toLong()
            return total + 16
        }
    }
}
