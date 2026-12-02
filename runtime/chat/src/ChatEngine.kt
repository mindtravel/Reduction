package com.mindtravel.reduction.runtime.chat

import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.chat.model.ChatRequest

interface ChatEngine {
    fun run(
        request: ChatRequest,
        tools: ToolRegistry,
        callbacks: ChatCallbacks
    )
}
