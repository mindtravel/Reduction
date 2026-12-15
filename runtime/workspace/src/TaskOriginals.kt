package com.mindtravel.reduction.runtime.workspace

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
import com.mindtravel.reduction.runtime.api.workflow.OriginAttachment
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Base64

/** Stores the exact bytes referenced by a workspace ticket. The view is derived from host receipts. */
class TaskOriginals(private val projectObjects: File, private val ticketFolder: File) {
    data class Ref(val id: String, val path: String, val kind: String, val sha256: String, val size: Long,
                   val cardTitle: String? = null, val source: String = "workspace", private val declaredMediaType: String? = null,
                   private val originalName: String? = null) {
        val name get() = originalName ?: path.substringAfterLast('/')
        val mediaType get() = declaredMediaType ?: when (name.substringAfterLast('.', "").lowercase()) {
            "pdf" -> "application/pdf"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "txt", "md", "log", "csv", "tsv" -> "text/plain"
            else -> "application/octet-stream"
        }

        fun json(project: String, ticket: String) = JSONObject().put("id",id).put("name",name).put("kind",kind)
            .put("sha256",sha256).put("size",size).put("mediaType",mediaType)
            .put("href", href(project,ticket,id,sha256))
    }

    companion object {
        private val shaPattern = Regex("[0-9a-f]{64}")
        private const val PDF_CHARS = 48 * 1024
        const val INPUT_LIMIT = 32L * 1024 * 1024
        private const val PAGE_BYTES = 256 * 1024
        private val safeOpen = arrayOf(NOFOLLOW_LINKS)

        private fun outputFolder(ticketFolder: File) = File(ticketFolder,"originals")

        fun archiveOutput(ticketFolder: File, captured: File, revision: String, size: Long) =
            archive(outputFolder(ticketFolder),captured,revision,size)

        fun findOutput(ticketFolder: File, revision: String): File? =
            objectPath(outputFolder(ticketFolder).toPath(),revision).takeIf { Files.isRegularFile(it,NOFOLLOW_LINKS) }?.toFile()

        fun href(project: String, ticket: String, id: String, sha256: String): String =
            "#task-original=" + encode(id) + "&project=" + encode(project) + "&ticket=" + encode(ticket) +
                "&sha256=" + sha256

        private fun encode(value: String) = java.net.URLEncoder.encode(value,Charsets.UTF_8)

        private fun hash(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path,*safeOpen).use { input ->
                DigestInputStream(input,digest).transferTo(java.io.OutputStream.nullOutputStream())
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        fun captureInput(folder: File, path: String, captured: File): JSONObject {
            require(captured.length() <= INPUT_LIMIT) { "每份随单原件最大 32 MiB：" + path }
            val pdf = path.endsWith(".pdf",ignoreCase=true)
            val text = if (pdf) readPdf(captured) else {
                val bytes = captured.readBytes()
                require(0.toByte() !in bytes) { "当前支持 UTF-8 文本和 PDF 随单原件：" + path }
                bytes.decodeToString(throwOnInvalidSequence=true)
            }
            val revision = hash(captured.toPath())
            archive(folder,captured,revision,captured.length())
            return JSONObject().put("path",path).put("sha256",revision).put("text",text)
                .put("originalSize",captured.length()).apply {
                    if (pdf) put("textSha256",com.mindtravel.reduction.runtime.api.CanonicalJson.digest(text.toByteArray()))
                }
        }

        fun attachmentPath(messageId: String, attachment: OriginAttachment): String {
            var name = attachment.name.replace(Regex("[<>:\"|?*]"),"_").trimEnd('.', ' ').ifEmpty { "attachment" }
            if (name.substringBefore('.').matches(Regex("(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])"))) name = "_" + name
            if (name.toByteArray(Charsets.UTF_8).size > 96) {
                val extension = name.substringAfterLast('.',"").takeIf { it.length in 1..16 && it.toByteArray(Charsets.UTF_8).size <= 24 }
                    ?.let { ".$it" }.orEmpty()
                val stem = name.removeSuffix(extension)
                val budget = 96 - extension.toByteArray(Charsets.UTF_8).size
                val shortened = StringBuilder()
                var size = 0
                var offset = 0
                while (offset < stem.length) {
                    val code = stem.codePointAt(offset)
                    val part = String(Character.toChars(code))
                    val bytes = part.toByteArray(Charsets.UTF_8).size
                    if (size + bytes > budget) break
                    shortened.append(part); size += bytes; offset += Character.charCount(code)
                }
                name = shortened.toString().trimEnd('.', ' ').ifEmpty { "attachment" } + extension
            }
            return "attachments/" + com.mindtravel.reduction.runtime.api.CanonicalJson.digest(JSONArray(listOf(messageId,attachment.id)).toString().toByteArray(Charsets.UTF_8)).take(24) +
                "/" + name
        }

        /** Freeze opaque bytes; parsing a PDF or any other document belongs to the Agent's tools. */
        fun captureAttachment(folder: File, origin: DispatchOrigin, attachment: OriginAttachment, captured: File): JSONObject {
            require(captured.length() <= OriginAttachment.MAX_BYTES) { "消息原件合计最多 100 MiB" }
            require(hash(captured.toPath()) == attachment.sha256) { "消息原件摘要不匹配" }
            archive(folder,captured,attachment.sha256,captured.length())
            return attachment.toJson().put("messageId",origin.messageId).put("messageAt",origin.at)
                .put("path",attachmentPath(origin.messageId,attachment)).put("originalSize",captured.length())
        }

        fun attachmentIdentity(value: JSONObject) = OriginAttachment(value.getString("id"),value.getString("name"),
            value.getString("mediaType"),value.getString("sha256"))

        private fun readPdf(file: File): String = Loader.loadPDF(file).use { document ->
            val text = StringBuilder()
            val stripper = PDFTextStripper()
            val pages = document.numberOfPages
            var lastIncludedPage = 0
            for (page in 1..minOf(pages,64)) {
                stripper.startPage = page
                stripper.endPage = page
                val contents = stripper.getText(document).trim()
                val header = "第 " + page + " 页\n"
                val remaining = PDF_CHARS - text.length - header.length
                if (remaining <= 0) break
                val body = contents.ifEmpty { "此页没有可提取文字，请审阅 PDF 原件。" }
                var end = minOf(remaining,body.length)
                if (end < body.length && body[end].isLowSurrogate()) end--
                text.append(header).append(body,0,end).append("\n")
                if (end < body.length) break
                lastIncludedPage = page
            }
            if (lastIncludedPage < pages) text.append("\n文字预览未覆盖所有页面，请审阅 PDF 原件。")
            text.toString()
        }

        fun archive(folder: File, captured: File, revision: String, size: Long) {
            val home = Files.createDirectories(folder.toPath())
            require(Files.isDirectory(home,NOFOLLOW_LINKS))
            val dest = objectPath(home,revision)
            if (!Files.exists(dest,NOFOLLOW_LINKS)) {
                val temp = Files.createTempFile(home,".capture-",".tmp")
                try {
                    Files.copy(captured.toPath(),temp,StandardCopyOption.REPLACE_EXISTING)
                    verify(temp,revision,size)
                    try { Files.createLink(dest,temp) }
                    catch (_: FileAlreadyExistsException) { /* An identical object may have been submitted concurrently. */ }
                } finally { Files.deleteIfExists(temp) }
            }
            verify(dest,revision,size)
        }

        private fun objectPath(folder: Path, revision: String): Path {
            require(shaPattern.matches(revision)) { "原件版本无效" }
            return folder.resolve(revision)
        }

        private fun verify(path: Path, revision: String, size: Long) {
            require(Files.isRegularFile(path,NOFOLLOW_LINKS) && Files.size(path) == size && hash(path) == revision) {
                "原件不存在或版本校验失败"
            }
        }
    }

    private val outputs get() = outputFolder(ticketFolder)

    fun inputReferences(ticket: JSONObject): List<Ref> = buildList {
        if (ticket.has("sources")) ticket.getJSONArray("sources").objects().forEachIndexed { index, source ->
            if (source.has("reportProject")) return@forEachIndexed
            require(source.has("originalSize")) { "随单原件缺少归档信息" }
            add(Ref("input-" + index, source.getString("path"), "input",
                source.getString("sha256"), source.getLong("originalSize")))
        }
        if (ticket.has("chatAttachments")) ticket.getJSONArray("chatAttachments").objects().forEach { attachment ->
            val identity = attachmentIdentity(attachment)
            val path = attachmentPath(attachment.getString("messageId"),identity)
            require(attachment.getString("path") == path) { "随单附件路径无效" }
            add(Ref("attachment-" + path.split('/')[1],path,"input",identity.sha256,
                attachment.getLong("originalSize"),source="chat_attachment",declaredMediaType=identity.mediaType,originalName=identity.name))
        }
    }

    fun references(ticket: JSONObject): List<Ref> = buildList {
        addAll(inputReferences(ticket))
        ticket.optJSONObject("deliveryProgress")?.optJSONArray("fulfilled")?.objects().orEmpty().forEach { row ->
            val receipt = row.optJSONObject("receipt") ?: return@forEach
            if (receipt.optString("kind") !in setOf("file","zip")) return@forEach
            val revision = receipt.getString("revision")
            val path = objectPath(outputs.toPath(),revision)
            if (!Files.isRegularFile(path,NOFOLLOW_LINKS)) return@forEach
            val card = if (receipt.optString("source") == "card") {
                val cards = ticket.optJSONObject("deliveredCards") ?: return@forEach
                cards.keys().asSequence().mapNotNull(cards::optJSONObject).lastOrNull {
                    it.optString("id") == receipt.optString("cardId") &&
                        it.optString("packageRevision") == receipt.optString("packageRevision") &&
                        !it.optBoolean("pendingRelease")
                }?.getString("title") ?: return@forEach
            } else null
            add(Ref("output-" + row.getString("node") + "-" + row.getString("id"),
                receipt.getString("ref"),"output",revision,receipt.getLong("size"),card,receipt.optString("source","workspace")))
        }
    }

    private fun path(ref: Ref): Path {
        val folder = if (ref.kind == "input") projectObjects else outputs
        return objectPath(folder.toPath(),ref.sha256)
    }

    fun verify(ref: Ref) { verify(path(ref),ref.sha256,ref.size) }

    fun <T> inspectInput(ref: Ref, inspect: (File) -> T): T {
        require(ref.kind == "input")
        verify(ref)
        return inspect(path(ref).toFile()).also { verify(ref) }
    }

    fun copyInput(ref: Ref, destination: Path) {
        require(ref.kind == "input")
        val source = path(ref)
        require(Files.isRegularFile(source,NOFOLLOW_LINKS)) { "随单原件不存在" }
        verify(source, ref.sha256, ref.size)
        if (Files.exists(destination, NOFOLLOW_LINKS)) {
            require(Files.isRegularFile(destination, NOFOLLOW_LINKS)) { "随单附件与项目输入路径冲突" }
            if (Files.size(destination) == ref.size && hash(destination) == ref.sha256) return
        }
        val parent = requireNotNull(destination.parent)
        Files.createDirectories(parent)
        val temporary = Files.createTempFile(parent, ".input-", ".tmp")
        try {
            Files.copy(source, temporary, java.nio.file.StandardCopyOption.REPLACE_EXISTING, NOFOLLOW_LINKS)
            verify(temporary, ref.sha256, ref.size)
            Files.move(temporary, destination, java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } finally { Files.deleteIfExists(temporary) }
        verify(destination, ref.sha256, ref.size)
    }

    fun page(ref: Ref, offset: Long): JSONObject {
        require(offset in 0..ref.size) { "原件读取位置无效" }
        verify(ref)
        val path = path(ref)
        val bytes = ByteArray(minOf(ref.size - offset,PAGE_BYTES.toLong()).toInt())
        RandomAccessFile(path.toFile(),"r").use { input -> input.seek(offset); input.readFully(bytes) }
        return JSONObject().put("base64",Base64.getEncoder().encodeToString(bytes))
            .put("name",ref.name).put("kind",ref.kind).put("mediaType",ref.mediaType)
            .put("size",ref.size).put("sha256",ref.sha256).apply {
                if (offset + bytes.size < ref.size) put("nextOffset",offset + bytes.size)
            }
    }
}
