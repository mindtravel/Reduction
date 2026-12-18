package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role

/**
 * How a ticket's earlier work reaches a program that keeps its own conversation and so does not
 * read the ticket's history: the first message of its new session. Any such program uses this one
 * form, whether the ticket was handed over by the person or its earlier session ended.
 */
object TaskHandover {
    private const val EARLIER = "[Earlier reply]"
    private const val HANDOVER = "Earlier sessions already worked on this task. Their replies are marked $EARLIER; " +
        "check the workspace for what they changed before you continue.\n\n"
    // Earlier replies are a summary for the next assistant, not the whole record.
    private const val EARLIER_KEPT = 4
    private const val EARLIER_CHARS = 1_500

    /**
     * The person-side messages as [render] gives them, with the last few earlier replies, shortened,
     * in their places. Without earlier replies it is [render].
     */
    fun text(messages: List<ChatMessage>): String {
        val kept = messages.filter { it.role != Role.SYSTEM && (it.role != Role.ASSISTANT || !it.content.isNullOrBlank()) }
        val replies = kept.count { it.role == Role.ASSISTANT }
        if (replies == 0) return render(kept)
        var skipped = replies - EARLIER_KEPT
        val parts = mutableListOf<String>()
        if (skipped > 0) parts += "$EARLIER ($skipped older replies left out)"
        for (message in kept) {
            if (message.role != Role.ASSISTANT) { parts += render(listOf(message)); continue }
            if (skipped-- > 0) continue
            val text = message.content.orEmpty().trim()
            parts += EARLIER + "\n" + if (text.length <= EARLIER_CHARS) text else text.take(EARLIER_CHARS) + "…"
        }
        return HANDOVER + parts.joinToString("\n\n")
    }

    fun render(messages: List<ChatMessage>): String = messages.joinToString("\n\n") { message ->
        val text = message.content.orEmpty()
        val pictures = if (message.images.isEmpty()) "" else "\n(${message.images.size} picture(s) were not passed on)"
        if (message.role == Role.TOOL) "Tool result:\n$text$pictures" else text + pictures
    }
}
