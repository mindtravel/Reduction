package com.mindtravel.reduction.core.tool

/** Stable conversation tools carry user-facing semantics in their declared arguments. */
object ConversationToolProtocol {
    val names = setOf("send_request", "read_result", "search_cards", "read_card")
}
