package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.ChiefAttachment
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.MessageId

internal fun legacySourceMessage(store: PersonalStore, origin: ChiefDispatchOrigin): String =
    store.transaction {
        require(origin.libraryId == libraryId.value && origin.conversationId == ASSISTANT_MAIN_CONVERSATION)
        val saved = requireNotNull(message(MessageId(origin.messageId))) { "原消息不存在" }
        require(saved.role == "user" && saved.at == origin.at && saved.attachments.map {
            ChiefAttachment(it.id.value, it.filename, it.mediaType, it.content.value)
        } == origin.attachments) { "原消息身份已变化" }
        saved.content
    }
