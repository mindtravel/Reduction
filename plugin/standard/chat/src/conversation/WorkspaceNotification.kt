package com.mindtravel.reduction.plugin.standard.chat.conversation

import org.json.JSONObject

/** Desktop publication and paired-device sync use the same message identity and conversation anchor. */
fun Conversation.acceptWorkspaceNotification(event: JSONObject): Boolean =
    deliverWorkspaceReply(event)
