package com.mindtravel.reduction.app.desktop.superagent

import com.mindtravel.reduction.app.superagent.ConversationDeliveryReceiver

import com.mindtravel.reduction.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.standard.chat.conversation.Conversation
import com.mindtravel.reduction.standard.chat.conversation.acceptChiefNotification
import org.json.JSONObject

class ConversationDeliveryDesktop(
    private val conversation: Conversation,
    private val history: HistoryRepository
) : ConversationDeliveryReceiver {
    override fun accept(event: JSONObject) = conversation.acceptChiefNotification(event)

    override fun receipt(event: JSONObject): JSONObject? = history.workspaceDeliveryReceipt(
        event.getString("id"), event.getString("originMessageId"), event.getLong("originAt"),
        event.getString("targetSource"), event.getString("recipientSource"), expectedLibraryId = event.getString("libraryId")
    )
}
