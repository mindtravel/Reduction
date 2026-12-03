package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopsuperagent.superagent.ConversationDeliveryReceiver

import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.chat.conversation.acceptWorkspaceNotification
import org.json.JSONObject

class ConversationDeliveryDesktop(
    private val conversation: Conversation,
    private val history: HistoryRepository
) : ConversationDeliveryReceiver {
    override fun accept(event: JSONObject) = conversation.acceptWorkspaceNotification(event)

    override fun receipt(event: JSONObject): JSONObject? = history.workspaceDeliveryReceipt(
        event.getString("id"), event.getString("originMessageId"), event.getLong("originAt"),
        event.getString("targetSource"), event.getString("recipientSource"), expectedLibraryId = event.getString("libraryId")
    )
}
