package com.mindtravel.reduction.runtime.model

import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent

/** The one model double: it says nothing unless the test supplies a handler. */
open class TestChatGateway(
    private val handler: (ChatRequest, (ChatStreamEvent) -> Unit) -> Unit = { _, _ -> },
) : ChatGateway {
    override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = handler(request, onEvent)
}
