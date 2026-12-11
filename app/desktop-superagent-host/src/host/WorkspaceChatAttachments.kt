package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.workspace.TaskOriginals

import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAttachmentCapture
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.nio.file.Files

/** The host binds the whole saved message, never a model-selected attachment or library path. */
class WorkspaceChatAttachments(private val store: PersonalStore) : WorkspaceAttachmentCapture {
    override fun capture(origin: DispatchOrigin, objects: File, checkAccess: () -> Unit): JSONArray {
        fun current() = requireNotNull(store.transaction { message(MessageId(origin.messageId)) }) {
            "消息原件尚未同步或已经删除，请同步后重试"
        }.also { message ->
            require(message.role == "user" && message.at == origin.at) { "附件来源不是本次用户消息" }
            // The sender names a subset of this message's files; each named one must still match.
            require(origin.attachments.distinctBy { it.id }.size == origin.attachments.size) { "消息附件清单已变化" }
            require(origin.attachments.all { named ->
                message.attachments.any {
                    it.id.value == named.id && it.filename == named.name && it.mediaType == named.mediaType &&
                        it.content.value == named.sha256
                }
            }) { "消息附件清单已变化，请重新交办" }
        }
        checkAccess()
        val message = current()
        Files.createDirectories(objects.toPath())
        var total = 0L
        val frozen = JSONArray()
        for (descriptor in origin.attachments) {
            checkAccess()
            val ref = message.attachments.first { it.id.value == descriptor.id }
            val temp = Files.createTempFile(objects.toPath(),".chat-attachment-",".tmp")
            try {
                Files.newOutputStream(temp).use { file ->
                    val limited = object : OutputStream() {
                        override fun write(value: Int) { write(byteArrayOf(value.toByte()),0,1) }
                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            checkAccess()
                            require(length.toLong() <= OriginAttachment.MAX_BYTES - total) { "消息原件合计最多 100 MiB" }
                            file.write(bytes,offset,length)
                            total += length
                        }
                    }
                    store.copyOriginal(ref.content,limited)
                }
                checkAccess()
                frozen.put(TaskOriginals.captureAttachment(objects,origin,descriptor,temp.toFile()))
            } finally { Files.deleteIfExists(temp) }
        }
        current()
        checkAccess()
        return frozen
    }
}
