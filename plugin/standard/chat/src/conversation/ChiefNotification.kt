package com.mindtravel.reduction.standard.chat.conversation

import org.json.JSONObject

/** Desktop publication and paired-device sync use the same message identity and conversation anchor. */
fun Conversation.acceptChiefNotification(event: JSONObject): Boolean =
    deliverChiefReply(event)
