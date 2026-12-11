package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol

/** Stable conversation tools carry user-facing semantics in their declared arguments. */
object ConversationToolProtocol {
    val names = setOf(
        WorkspaceAssistantProtocol.SEND_REQUEST,
        WorkspaceAssistantProtocol.READ_RESULT,
        WorkspaceAssistantProtocol.ASK_WORKSPACE,
        "search_cards",
        "read_card",
    )
}
