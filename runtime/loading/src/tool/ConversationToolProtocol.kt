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

    /** Cards actually returned by one successful card read/search receipt, in receipt order. */
    fun receiptCardLinks(toolName: String, result: String): List<com.mindtravel.reduction.runtime.api.card.CardLinks.Link> {
        if (toolName !in cardReadNames) return emptyList()
        val value = runCatching { org.json.JSONObject(result) }.getOrNull() ?: return emptyList()
        val found = ArrayList<com.mindtravel.reduction.runtime.api.card.CardLinks.Link>()
        fun add(card: org.json.JSONObject?) {
            val id = card?.optString("id").orEmpty()
            val name = card?.optString("name").orEmpty()
            if (id.isNotBlank() && name.isNotBlank())
                found += com.mindtravel.reduction.runtime.api.card.CardLinks.link(id, name)
        }
        add(value.optJSONObject("card"))
        value.optJSONArray("cards")?.let { cards ->
            for (index in 0 until cards.length()) add(cards.optJSONObject(index))
        }
        return com.mindtravel.reduction.runtime.api.card.CardLinks.distinct(found)
    }
}
