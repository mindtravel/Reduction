package com.mindtravel.reduction.runtime.chat.model

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent

interface ChatGateway {
    fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit)
}
