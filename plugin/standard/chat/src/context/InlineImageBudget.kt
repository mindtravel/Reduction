package com.mindtravel.reduction.plugin.standard.chat.context

import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage

/** Bounds model input only. Original attachments and their manifest remain untouched. */
internal object InlineImageBudget {
    const val MAX_BASE64_CHARS = 6 * 1024 * 1024

    /** Prefer recent messages and keep each message's attachment order. Never resize an original. */
    fun select(groups: List<List<ChatImage>>): List<List<ChatImage>> {
        var count = ChatImage.MAX_PER_MESSAGE
        var remainingChars = MAX_BASE64_CHARS
        val selected = MutableList(groups.size) { emptyList<ChatImage>() }
        for (index in groups.indices.reversed()) {
            // Preserve the existing count policy: an older message's group must fit as a whole.
            if (groups[index].size > count) continue
            selected[index] = groups[index].filter { image ->
                if (image.base64.length > remainingChars) false
                else { count--; remainingChars -= image.base64.length; true }
            }
        }
        return selected
    }

    fun messages(messages: List<ChatMessage>): List<ChatMessage> {
        val selected = select(messages.map { it.images })
        return messages.mapIndexed { index, message ->
            if (message.images == selected[index]) message else message.copy(images = selected[index])
        }
    }
}
