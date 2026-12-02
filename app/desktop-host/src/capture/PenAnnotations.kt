package com.mindtravel.reduction.app.desktophost.capture

import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import javax.imageio.ImageIO

internal data class PenAnnotationAccess(val enabled: Boolean, val autoStart: Boolean)

/** Only an explicit submit enters this handler. Pointer and microphone events stay local to the overlay. */
internal class PenAnnotations(
    private val access: () -> PenAnnotationAccess,
    private val instructions: () -> String,
    private val launch: (() -> Unit) -> Unit,
    private val transcribe: (ByteArray) -> String,
    private val submit: (String, String, String, String, () -> Boolean) -> Boolean,
    private val saved: (String, ByteArray?) -> JSONObject?
) {
    private class Draft(val id: String, val imageHash: ByteArray) {
        var state = "processing"
        var text = ""
        var message = ""
        var attempt = ""
        var revoked = false
        fun receipt() = JSONObject().put("id",id).put("state",state).apply {
            if (text.isNotEmpty()) put("text",text)
            if (message.isNotEmpty()) put("message",message)
        }
    }

    private val drafts = linkedMapOf<String, Draft>()
    internal class Rejected(val status: Int, message: String) : RuntimeException(message)

    fun handle(request: JSONObject): JSONObject {
        val action = request.getString("action")
        if (action == "available") {
            require(request.length() == 1)
            val current = access()
            return JSONObject().put("enabled", current.enabled).put("autoStart", current.autoStart)
        }
        checkEnabled()
        val id = request.getString("id")
        require(id.length == 36 && UUID.fromString(id).toString() == id)
        if (action == "status") {
            require(request.length() == 2)
            return synchronized(this) { drafts[id]?.receipt() } ?: saved(id,null) ?: throw Rejected(404,"没有这次圈画")
        }
        require(action == "submit" && request.keySet().all { it in setOf("action","id","png","text","wav") })
        require(request.has("text") xor request.has("wav"))
        val text = if (request.has("text")) request.getString("text").trim().also { require(it.isNotEmpty() && it.length <= MAX_TEXT) } else ""
        val png = request.getString("png")
        val image = decode(png, MAX_PNG)
        val wav = if (request.has("wav")) decode(request.getString("wav"), MAX_WAV).also { CaptureCoordinator.validateWav(it) } else null
        val imageHash = digest(image)
        val attempt = (if (wav == null) "text:" else "wav:") +
            Base64.getEncoder().encodeToString(digest(wav ?: text.toByteArray(Charsets.UTF_8)))
        // Never call Conversation or the plugin manager under the receipt lock: model events return through it.
        val existing = synchronized(this) { drafts[id] }
        if (existing == null) {
            saved(id,imageHash)?.let { receipt ->
                // A racing confirmation can commit while this request is consulting the durable receipt.
                return synchronized(this) { drafts[id]?.receipt() ?: receipt }
            }
            validateImage(image)
        }
        val draft = synchronized(this) {
            val previous = drafts[id]
            if (previous != null) {
                if (!previous.imageHash.contentEquals(imageHash)) throw Rejected(409,"草稿图像已变化")
                if (previous.revoked || previous.state != "needs-text" || (wav != null && previous.attempt == attempt))
                    return previous.receipt()
            }
            if (drafts.values.count { it.state == "processing" || it.state == "sent" } >= MAX_ACTIVE)
                throw Rejected(429,"仍有圈画正在处理")
            if (previous == null && drafts.size >= MAX_RECEIPTS) {
                val oldest = drafts.values.first { it.state != "processing" && it.state != "sent" }
                drafts.remove(oldest.id)
            }
            (previous ?: Draft(id,imageHash).also { drafts[id] = it }).apply {
                state = "processing"; message = ""; this.text = ""; this.attempt = attempt
            }
        }
        try {
            launch {
                try {
                    val skill = instructions().also { require(it.isNotBlank()) }
                    if (!authorized(draft)) throw Rejected(403,"圈画插件已停用")
                    val question = if (wav == null) text else transcribe(wav).trim()
                    if (question.isEmpty() || question.length > MAX_TEXT) throw IllegalArgumentException("请补充圈画问题")
                    if (!authorized(draft)) throw Rejected(403,"圈画插件已停用")
                    val accepted = submit(id,question,png,skill) { authorized(draft) }
                    synchronized(this) {
                        // A fast model can finish before submit returns.
                        if (draft.state == "processing") {
                            draft.state = if (accepted) "sent" else "needs-text"
                            draft.text = question
                            if (!accepted) draft.message = "对话未接受问题，请检查模型设置后重试"
                        }
                    }
                } catch (e: Exception) {
                    synchronized(this) {
                        if (draft.state == "processing") {
                            draft.state = if (e is Rejected) "error" else "needs-text"
                            draft.message = if (e is Rejected) "圈画插件已停用" else "圈画未能送出，请补字或重试"
                        }
                    }
                }
            }
        } catch (e: Exception) {
            synchronized(this) { if (drafts[id] === draft) drafts.remove(id) }
            throw e
        }
        return synchronized(this) { draft.receipt() }
    }

    fun revokeIfDisabled() {
        if (access().enabled) return
        synchronized(this) {
            for (draft in drafts.values) {
                draft.revoked = true
                draft.state = "error"
                draft.text = ""
                draft.message = "圈画插件已停用"
            }
        }
    }

    @Synchronized fun finished(id: String, ok: Boolean, message: String) {
        if (!id.startsWith(TRACE_PREFIX)) return
        val draft = drafts[id.removePrefix(TRACE_PREFIX)] ?: return
        if (draft.revoked || draft.state !in setOf("processing","sent")) return
        draft.state = if (ok) "done" else "error"
        val result = message.take(MAX_REPLY)
        if (ok) draft.text = result else draft.message = result
    }

    private fun authorized(draft: Draft) = access().enabled && synchronized(this) { !draft.revoked && drafts[draft.id] === draft }
    private fun checkEnabled() { if (!access().enabled) throw Rejected(403,"圈画插件已停用") }

    companion object {
        const val TRACE_PREFIX = "annotation-"
        const val MAX_BODY = 12 * 1024 * 1024
        const val MAX_REPLY = 32768
        private const val MAX_PNG = 4 * 1024 * 1024
        private const val MAX_WAV = 44 + 120 * 32_000
        private const val MAX_TEXT = 8192
        private const val MAX_RECEIPTS = 64
        private const val MAX_ACTIVE = 4
        private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        private fun decode(value: String, limit: Int): ByteArray {
            require(value.isNotEmpty() && value.length <= (limit + 2) / 3 * 4)
            return Base64.getDecoder().decode(value).also { require(it.size <= limit) }
        }

        private fun validateImage(bytes: ByteArray) {
            val signature = byteArrayOf(-119,80,78,71,13,10,26,10)
            require(bytes.size >= 33 && signature.indices.all { bytes[it] == signature[it] })
            val header = java.nio.ByteBuffer.wrap(bytes)
            require(header.getInt(8) == 13 && header.getInt(12) == 0x49484452)
            val width = header.getInt(16)
            val height = header.getInt(20)
            require(width in 1..8192 && height in 1..8192 && width.toLong() * height <= 12_000_000)
            val decoder = ImageIO.getImageReadersByFormatName("PNG").next()
            try {
                javax.imageio.stream.MemoryCacheImageInputStream(ByteArrayInputStream(bytes)).use { input ->
                    decoder.setInput(input,true,true)
                    decoder.read(0).flush()
                }
            } catch (error: java.io.IOException) {
                throw IllegalArgumentException("圈画 PNG 无效",error)
            } finally {
                decoder.dispose()
            }
        }
    }
}
