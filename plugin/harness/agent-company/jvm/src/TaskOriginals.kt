package com.mindtravel.reduction.desktop

import org.apache.pdfbox.Loader
import org.apache.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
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
internal class TaskOriginals(private val projectObjects: File, private val ticketFolder: File) {
    data class Ref(val id: String, val path: String, val kind: String, val sha256: String, val size: Long,
                   val cardTitle: String? = null, val source: String = "workspace") {
        val name get() = path.substringAfterLast('/')
        val mediaType get() = when (name.substringAfterLast('.', "").lowercase()) {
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
        private const val TEXT_BYTES = 48 * 1024
        private const val PDF_CHARS = 48 * 1024
        private const val INPUT_LIMIT = 32L * 1024 * 1024
        private const val PAGE_BYTES = 256 * 1024
        private val safeOpen = arrayOf(NOFOLLOW_LINKS)

        private fun outputFolder(ticketFolder: File) = File(ticketFolder,"originals")

        fun archiveOutput(ticketFolder: File, captured: File, revision: String, size: Long) =
            archive(outputFolder(ticketFolder),captured,revision,size)

        fun findOutput(ticketFolder: File, revision: String): File? =
            objectPath(outputFolder(ticketFolder).toPath(),revision).takeIf { Files.isRegularFile(it,NOFOLLOW_LINKS) }?.toFile()

        fun inputLimit(path: String): Long =
            if (path.endsWith(".pdf",ignoreCase=true)) INPUT_LIMIT else TEXT_BYTES.toLong()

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
                require(captured.length() <= TEXT_BYTES) { "随单文本最大 48 KiB：" + path }
                val bytes = captured.readBytes()
                require(0.toByte() !in bytes) { "当前支持 UTF-8 文本和 PDF 随单原件：" + path }
                bytes.decodeToString(throwOnInvalidSequence=true)
            }
            val revision = hash(captured.toPath())
            archive(folder,captured,revision,captured.length())
            return JSONObject().put("path",path).put("sha256",revision).put("text",text)
                .put("originalSize",captured.length()).apply {
                    if (pdf) put("textSha256",StaffDeliveries.digest(text.toByteArray()))
                }
        }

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

    fun references(ticket: JSONObject): List<Ref> = buildList {
        (ticket.optJSONArray("sources") ?: JSONArray()).objects().forEachIndexed { index, source ->
            if (source.has("originalSize")) add(Ref("input-" + index,source.getString("path"),"input",
                source.getString("sha256"),source.getLong("originalSize")))
        }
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
                        CardDeliveries.released(it)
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
        Files.copy(source, destination, NOFOLLOW_LINKS)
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
