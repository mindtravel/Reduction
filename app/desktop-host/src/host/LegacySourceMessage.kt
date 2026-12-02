package com.mindtravel.reduction.app.desktop

import com.mindtravel.reduction.core.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.core.workflow.ChiefAttachment
import com.mindtravel.reduction.personal.PersonalStore
import com.mindtravel.reduction.personal.MessageId

internal fun legacySourceMessage(store: PersonalStore, origin: ChiefDispatchOrigin): String =
    store.transaction {
        require(origin.libraryId == libraryId.value && origin.conversationId == ASSISTANT_MAIN_CONVERSATION)
        val saved = requireNotNull(message(MessageId(origin.messageId))) { "原消息不存在" }
        require(saved.role == "user" && saved.at == origin.at && saved.attachments.map {
            ChiefAttachment(it.id.value, it.filename, it.mediaType, it.content.value)
        } == origin.attachments) { "原消息身份已变化" }
        saved.content
    }
