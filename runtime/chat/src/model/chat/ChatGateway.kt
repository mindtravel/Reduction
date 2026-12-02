package com.mindtravel.reduction.runtime.chat.model

import com.mindtravel.reduction.model.chat.ChatStreamEvent

interface ChatGateway {
    fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit)
}
