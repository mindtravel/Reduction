package com.mindtravel.reduction.core.tool

data class AssistantToolsBinding(val tools: List<ChatTool>, val completeReply: (String) -> String)
