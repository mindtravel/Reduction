package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role

/**
 * Keeps only the most recent screenshots as images and replaces older ones with one text line.
 * Like [RecentTurns], it cuts from a high mark to a low mark in one step; between two cuts the
 * earlier request messages stay byte-for-byte the same, even if a summary becomes ready later.
 * The stored history is never changed.
 */
class PictureText(
    private val high: Int = HIGH_PICTURES,
    private val low: Int = LOW_PICTURES,
    private val summary: (ChatImage) -> String? = { null }
) {
    private var boundary = 0
    private var omitted = emptyMap<Int, String>()

    init { require(low in 1..high) }

    @Synchronized fun shorten(history: List<ChatMessage>): List<ChatMessage> {
        if (boundary > history.size) { boundary = 0; omitted = emptyMap() }
        val active = history.indices.filter { it >= boundary && counts(history[it]) }
            .sumOf { history[it].images.size }
        if (active > high) {
            val next = cut(history)
            if (next > boundary) {
                boundary = next
                omitted = omittedTexts(history)
            }
        }
        if (omitted.isEmpty()) return history
        return history.mapIndexed { index, message ->
            val text = omitted[index] ?: return@mapIndexed message
            // The words of the message stay; only its pictures become text. A tool result's pictures
            // are repeated in the message that follows it, so there they are simply left out.
            if (message.role != Role.USER) message.copy(images = emptyList())
            else message.copy(content = listOfNotNull(message.content?.takeIf(String::isNotBlank), text).joinToString("\n"), images = emptyList())
        }
    }

    private fun cut(history: List<ChatMessage>): Int {
        var kept = 0
        var first = history.size
        for (index in history.indices.reversed()) {
            val message = history[index]
            if (!counts(message)) continue
            val count = message.images.size
            if (kept > 0 && kept + count > low) return first
            kept += count
            first = index
            if (kept >= low) return first
        }
        return first
    }

    private fun omittedTexts(history: List<ChatMessage>): Map<Int, String> = buildMap {
        for (index in 0 until minOf(boundary, history.size)) {
            val message = history[index]
            if (!isPicture(message)) continue
            put(index, message.images.joinToString("\n") { caption(it) })
        }
    }

    private fun caption(image: ChatImage): String {
        val text = summary(image)?.let { PictureSummary.limit(it) }?.takeIf(String::isNotBlank)
        return if (text == null) OMITTED else "$OMITTED：$text"
    }

    private fun isPicture(message: ChatMessage) = message.images.isNotEmpty()
    /** A tool result's pictures are sent once, with the user-role message that follows it. */
    private fun counts(message: ChatMessage) = message.role == Role.USER && message.images.isNotEmpty()

    companion object {
        const val HIGH_PICTURES = 6
        const val LOW_PICTURES = 3
        const val OMITTED = "较早的画面（已省略图片）"
    }
}
