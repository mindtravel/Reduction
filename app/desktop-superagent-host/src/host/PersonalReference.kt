package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.RequestReference
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import java.security.MessageDigest

/**
 * Reads one file the assistant named by an attachment id it already receives: a user file on the
 * current message, another message's file, or an attachment of a readable card. A file that is not
 * in the personal library (still inside a workspace) cannot be named.
 */
internal object PersonalReference {
    fun resolve(store: PersonalStore, libraryId: String, ref: String, current: List<OriginAttachment>): RequestReference {
        require(store.libraryId.value == libraryId) { "原库已切换，请重新发送" }
        val id = ref.trim().removePrefix("media:")
        require(id.isNotEmpty() && id.length <= 256 && id.none(Char::isISOControl)) { "附件引用无效" }
        val attachment = requireNotNull(store.attachment(AttachmentId(id))) {
            "助手读不到这个文件：它不在个人库里；还在工作区内部的文件要向那个工作区要"
        }
        val bytes = store.openOriginal(AttachmentId(id)).use { it.readBytes() }
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        require(digest == attachment.content.value) { "附件内容已变化，请重新发送" }
        return RequestReference(bytes, current.singleOrNull { it.id == id }?.id)
    }
}
