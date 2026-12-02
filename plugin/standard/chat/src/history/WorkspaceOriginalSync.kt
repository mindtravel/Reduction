package com.mindtravel.reduction.plugin.standard.chat.history

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.ChiefAttachment
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalStore
import java.security.MessageDigest

/** Native sync can adopt a library identity; a model never supplies the replacement identity. */
fun synchronizeWorkspaceOriginal(store: PersonalStore, origin: ChiefDispatchOrigin, signal: CancelSignal,
                                 synchronize: () -> Unit): ChiefDispatchOrigin {
    fun attachments(message: PersonalMessage) = message.attachments.map {
        ChiefAttachment(it.id.value, it.filename, it.mediaType, it.content.value)
    }
    fun verifyBytes(message: PersonalMessage) {
        var total = 0L
        for (attachment in message.attachments) {
            signal.ensureActive()
            val digest = MessageDigest.getInstance("SHA-256")
            store.openOriginal(attachment.id).use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    signal.ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    total += count
                    check(total <= ChiefAttachment.MAX_BYTES) { "聊天附件原件合计不能超过 100 MiB" }
                    digest.update(buffer, 0, count)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == attachment.content.value) { "聊天附件原件损坏，请重新添加" }
        }
    }
    signal.ensureActive()
    require(origin.libraryId != null && origin.conversationId == ASSISTANT_MAIN_CONVERSATION) { "缺少原对话的库身份" }
    val before = store.transaction {
        check(libraryId.value == origin.libraryId) { "原消息所属个人库已变化" }
        requireNotNull(message(MessageId(origin.messageId))) { "原消息不存在，请重新发送" }.also {
            check(it.role == "user" && it.at == origin.at && attachments(it) == origin.attachments) { "原消息身份或附件已变化" }
        }
    }
    verifyBytes(before)
    signal.ensureActive()
    synchronize()
    signal.ensureActive()
    val afterLibrary = store.transaction {
        check(message(before.id) == before) { "同步期间原消息已变化，请重新发送" }
        libraryId.value
    }
    verifyBytes(before)
    signal.ensureActive()
    return store.transaction {
        check(libraryId.value == afterLibrary && message(before.id) == before) { "同步后原消息或个人库已变化" }
        ChiefDispatchOrigin(before.id.value, before.at, attachments(before), libraryId.value, ASSISTANT_MAIN_CONVERSATION)
    }
}
