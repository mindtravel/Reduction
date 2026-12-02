package com.mindtravel.reduction.runtime.api.materials

import java.security.MessageDigest
import java.util.UUID

internal fun newCardRecordId(): String = UUID.randomUUID().toString()
fun validatePersonalId(value: String) {
    require(value.isNotBlank() && value.length <= 256 && value.none(Char::isISOControl)) { "Invalid personal record ID" }
}

@JvmInline value class CardId(val value: String) {
    init { validatePersonalId(value) }
    companion object { fun new() = CardId(newCardRecordId()) }
}
@JvmInline value class AttachmentId(val value: String) {
    init { validatePersonalId(value) }
    companion object { fun new() = AttachmentId(newCardRecordId().replace("-", "")) }
}
@JvmInline value class BlobHash(val value: String) {
    init { require(value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }) { "Invalid SHA-256 digest" } }
    companion object {
        fun of(bytes: ByteArray): BlobHash = fromDigest(MessageDigest.getInstance("SHA-256").digest(bytes))
        fun fromDigest(digest: ByteArray): BlobHash {
            val digits = "0123456789abcdef"
            return BlobHash(buildString(64) {
                for (byte in digest) {
                    append(digits[(byte.toInt() and 255) ushr 4])
                    append(digits[byte.toInt() and 15])
                }
            })
        }
    }
}

data class AttachmentRef(val id: AttachmentId, val filename: String, val mediaType: String, val content: BlobHash) {
    init {
        require(filename.isNotBlank() && filename !in setOf(".", "..") && filename.none {
            it == '/' || it == '\\' || it.isISOControl()
        }) { "An attachment needs a filename without directory components" }
        require(mediaType.isNotBlank() && mediaType.none(Char::isISOControl))
    }
}

data class Card(val id: CardId, val title: String, val folder: String = "", val document: String = "",
                val purpose: String = "", val attachments: List<AttachmentRef> = emptyList(), val updatedAt: Long = 0) {
    init {
        require(title.isNotBlank() && title.none { it == '/' || it == '\\' || it.isISOControl() })
        require(folder.isEmpty() || folder.split('/').all { part ->
            part.isNotBlank() && part != "." && part != ".." && part.none { it == '\\' || it.isISOControl() }
        })
        require(attachments.map { it.id }.distinct().size == attachments.size)
    }
}

