package com.mindtravel.reduction.feature.chat.data

import com.mindtravel.reduction.model.chat.ChatImage
import org.json.JSONArray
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
            val items = parser.nextValue()
            require(items is JSONArray && parser.nextClean() == 0.toChar()) { "附件列表格式无效" }
            require(items.length() <= ChatImage.MAX_PER_MESSAGE) { "每条消息最多发送 4 个附件" }
            return (0 until items.length()).map { index ->
                val row = requireNotNull(items.optJSONObject(index)) { "附件格式无效" }
                val mime = row.opt("mediaType") as? String
                val name = row.opt("name") as? String
                require(!name.isNullOrBlank() && name != "." && name != ".." &&
                    name.none { it == '/' || it == '\\' || it.isISOControl() }) { "附件文件名无效" }
                if (mime == MARKDOWN) {
                    require(row.length() == 3 && row.opt("text") is String) { "Markdown 附件须包含 UTF-8 文本" }
                    val body = row.getString("text")
                    require(body.length <= MAX_MARKDOWN_BYTES) { "每个 Markdown 附件最多 1 MiB" }
                    val bytes = body.encodeToByteArray(throwOnInvalidSequence = true)
                    require(bytes.size <= MAX_MARKDOWN_BYTES) { "每个 Markdown 附件最多 1 MiB" }
                    ChatUpload(name, mime, bytes, null)
                } else {
                    require(mime in ChatImage.KINDS && row.length() == 3) { "不支持的附件类型或格式" }
                    val encoded = row.opt("base64") as? String
                    require(!encoded.isNullOrEmpty() && encoded.length <= ChatImage.MAX_BASE64_CHARS) { "图片为空或超过大小限制" }
                    ChatUpload(name, mime!!, Base64.getDecoder().decode(encoded), ChatImage(name, mime, encoded))
                }
            }
        }
    }
}
