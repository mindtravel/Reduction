package com.mindtravel.reduction.runtime.api.workflow

/**
 * The conversation delivery wire name spoken by the desktop host, the paired phone and chat.
 *
 * Stored delivery identifiers digest this exact string, so changing it changes saved ids.
 */
object ConversationDeliveryProtocol {
    const val PROTOCOL = "superagent-conversation-v1"
}
