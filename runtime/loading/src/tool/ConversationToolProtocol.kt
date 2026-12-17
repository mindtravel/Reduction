package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol

/** Stable conversation tools carry user-facing semantics in their declared arguments. */
object ConversationToolProtocol {
    const val SEARCH_CARDS = "search_cards"
    const val READ_CARD = "read_card"
    val cardReadNames = setOf(SEARCH_CARDS, READ_CARD)
    val names = setOf(
        WorkspaceAssistantProtocol.SEND_REQUEST,
        WorkspaceAssistantProtocol.READ_RESULT,
        WorkspaceAssistantProtocol.ASK_WORKSPACE,
    ) + cardReadNames

    /**
     * Cards one successful tool receipt moved, renamed or wrote and left openable. Looking a
     * card up or reading it is not card output, so search and read receipts never link.
     */
    fun receiptCardLinks(toolName: String, result: String): List<com.mindtravel.reduction.runtime.api.card.CardLinks.Link> {
        if (toolName in cardReadNames) return emptyList()
        val value = runCatching { org.json.JSONObject(result) }.getOrNull() ?: return emptyList()
        // The declared card actions say which receipts change a card; no tool name is matched here.
        val action = com.mindtravel.reduction.runtime.api.card.CardAction.lifecycle[value.optString("action")]
            ?: return emptyList()
        val id = value.optString("cardId")
        val path = value.optString("toPath")
        if (action.effect != com.mindtravel.reduction.runtime.api.card.CardEffect.EDIT || id.isBlank() || path.isBlank())
            return emptyList()
        return listOf(com.mindtravel.reduction.runtime.api.card.CardLinks.link(id, path))
    }
}
