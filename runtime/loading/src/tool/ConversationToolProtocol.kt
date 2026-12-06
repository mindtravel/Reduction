package com.mindtravel.reduction.runtime.loading.tool

/** Stable conversation tools carry user-facing semantics in their declared arguments. */
object ConversationToolProtocol {
    val names = setOf("send_request", "read_result", "ask_workspace", "search_cards", "read_card")
}
