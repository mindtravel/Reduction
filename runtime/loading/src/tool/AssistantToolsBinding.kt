package com.mindtravel.reduction.runtime.loading.tool

data class AssistantToolsBinding(val tools: List<ChatTool>, val completeReply: (String) -> String)
