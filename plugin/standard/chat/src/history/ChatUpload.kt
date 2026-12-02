package com.mindtravel.reduction.standard.chat.history

import com.mindtravel.reduction.model.chat.ChatImage
import com.mindtravel.reduction.core.workflow.ChiefAttachment
import org.json.JSONObject
import org.json.JSONTokener
import java.util.Base64

/** A file selected by the user for this message. Wire order is also its history order. */
internal class ChatUpload private constructor(
    val name: String, val mime: String, val bytes: ByteArray, val image: ChatImage?
) {
    companion object {
        const val MARKDOWN = "text/markdown"
        const val MAX_MARKDOWN_BYTES = 1024 * 1024
        private val mimePattern = Regex("[a-zA-Z0-9!#$&^_.+-]+/[a-zA-Z0-9!#$&^_.+-]+")

        /** Canonical request identity uses decoded bytes and attachment order, never base64/JSON spelling. */
        fun voiceSignature(text: String, files: List<ChatUpload>): String {
            val digest = java.security.MessageDigest.getInstance("SHA-256")
            fun field(bytes: ByteArray) {
                digest.update(java.nio.ByteBuffer.allocate(8).putLong(bytes.size.toLong()).array())
                digest.update(bytes)
            }
            field("voice-submission-v1".toByteArray(Charsets.UTF_8))
            field(text.trim().encodeToByteArray(throwOnInvalidSequence = true))
            field(files.size.toString().toByteArray(Charsets.UTF_8))
            for (file in files) {
                field(file.name.encodeToByteArray(throwOnInvalidSequence = true))
                field(file.mime.encodeToByteArray(throwOnInvalidSequence = true))
                field(file.bytes)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun labels(names: List<String>) = names.joinToString("\n") { "［附件：" + it + "］" }

        /** Attachment names appear in the transcript. Only the user's own words can grant card access. */
        fun authoredText(visible: String, names: List<String>): String {
            val suffix = labels(names)
            return if (visible == suffix) "" else visible.removeSuffix("\n$suffix")
        }

        fun parse(payload: String): List<ChatUpload> {
            val parser = JSONTokener(payload)
            require(parser.nextClean() == '[') { "附件列表格式无效" }
            val files = ArrayList<ChatUpload>()
            var totalBytes = 0L
            if (parser.nextClean() != ']') {
                parser.back()
                while (true) {
                    require(files.size < ChiefAttachment.MAX_FILES) { "每条消息最多发送 4 个附件" }
                    // Release each encoded JSON object after decoding instead of retaining a whole batch.
                    val file = decode(parser.nextValue(), ChiefAttachment.MAX_BYTES - totalBytes)
                    totalBytes += file.bytes.size
                    files += file
                    val next = parser.nextClean()
                    if (next == ']') break
                    require(next == ',') { "附件列表格式无效" }
                }
            }
            require(parser.nextClean() == 0.toChar()) { "附件列表格式无效" }
            return files
        }

        private fun decode(value: Any?, remainingBytes: Long): ChatUpload {
            val row = requireNotNull(value as? JSONObject) { "附件格式无效" }
            val mime = row.opt("mediaType") as? String
            val name = row.opt("name") as? String
            require(!name.isNullOrBlank() && name.length <= 255 && name != "." && name != ".." &&
                name.none { it == '/' || it == '\\' || it.isISOControl() }) { "附件文件名无效" }
            require(mime != null && mime.length <= 255 && mimePattern.matches(mime)) { "附件类型无效" }
            val file = if (mime == MARKDOWN && row.has("text")) {
                require(row.length() == 3 && row.opt("text") is String) { "Markdown 附件须包含 UTF-8 文本" }
                val body = row.getString("text")
                require(body.length <= MAX_MARKDOWN_BYTES) { "每个 Markdown 附件最多 1 MiB" }
                val bytes = body.encodeToByteArray(throwOnInvalidSequence = true)
                require(bytes.size <= MAX_MARKDOWN_BYTES) { "每个 Markdown 附件最多 1 MiB" }
                ChatUpload(name, mime, bytes, null)
            } else {
                require(row.length() == 3) { "附件格式无效" }
                val encoded = row.opt("base64") as? String
                require(encoded != null && encoded.length <= ((remainingBytes + 2) / 3) * 4) { "附件超过大小限制" }
                val bytes = Base64.getDecoder().decode(encoded)
                val image = if (mime in ChatImage.KINDS && encoded.isNotEmpty() && encoded.length <= ChatImage.MAX_BASE64_CHARS)
                    ChatImage(name, mime, encoded) else null
                ChatUpload(name, mime, bytes, image)
            }
            require(file.bytes.size <= remainingBytes) { "每条消息的附件原件合计最多 100 MiB" }
            return file
        }
    }
}
