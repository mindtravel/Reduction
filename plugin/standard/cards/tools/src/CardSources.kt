package com.mindtravel.reduction.plugin.standard.cards.tools

import com.mindtravel.reduction.runtime.api.io.EntryFile
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import com.mindtravel.reduction.runtime.api.io.installFrom
import com.mindtravel.reduction.runtime.permissions.WorkspaceDirectoryGrants
import com.mindtravel.reduction.runtime.permissions.WorkspaceSourceMounts
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom

class CardSources(private val config: File) : WorkspaceSourceMounts {
    enum class SaveResult(val wire: String) {
        SAVED("saved"), CONFLICT("conflict"), READ_ONLY("read-only"), LIMIT("limit"), FAILED("failed")
    }

    private enum class Format(val wire: String) { MARKDOWN("markdown"), TEXT("text"), PDF("pdf"), HTML("html") }

    private fun format(file: File) = when (file.extension.lowercase()) {
        "md", "markdown", "mdown", "mkd" -> Format.MARKDOWN
        "pdf" -> Format.PDF
        "html", "htm" -> Format.HTML
        else -> Format.TEXT
    }

    // Tickets name pages opened in this run; only the most recent few stay valid.
    private val htmlTickets = object : LinkedHashMap<String, Pair<String, String>>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Pair<String, String>>) = size > 16
    }

    private fun mounts(): Map<String, String> = sources.readEntries(config)
    override fun folderNames(): List<String> = mounts().keys.sorted()
    fun folders(): String = JSONArray(folderNames()).toString()

    fun shortcuts(): String {
        val bindings = mounts()
        val entries = bindings.keys.map { folder ->
            val drive = Regex("^/mnt/([a-z])(?:/|$)").find(bindings.getValue(folder))?.groupValues?.get(1)
            val leaf = folder.substringAfterLast('/')
            JSONObject().put("folder", folder).put("label", if (drive == null) leaf else drive.uppercase() + " 盘 · " + leaf)
        }
        return JSONArray(entries.sortedBy { it.getString("label") }).toString()
    }

    private fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants, write: Boolean): File {
        val raw = File(mounts()[folder] ?: error("未知来源文件夹"))
        require(raw.isAbsolute)
        val root = raw.toPath().toRealPath()
        val grants = settings.agentDirectories.map { File(it.path).canonicalFile.toPath() to it }
        require(grants.any { (path, _) -> root.startsWith(path) }) { "目录未获读取权限" }
        val path = Path.of(relative)
        require(!path.isAbsolute && path.none { it.toString().startsWith(".") } && !relative.contains('\\')) { "需要挂载目录内的相对路径" }
        val candidate = root.resolve(path)
        val real = candidate.toRealPath()
        require(real.startsWith(root) && root.relativize(real).none { it.toString().startsWith(".") }) { "路径越界" }
        if (write) {
            require(real == candidate) { "链接文件只读" }
            val applicable = grants.filter { (path, _) -> real.startsWith(path) }
            val depth = applicable.maxOf { (path, _) -> path.nameCount }
            require(applicable.filter { (path, _) -> path.nameCount == depth }.all { (_, grant) ->
                grant.writable
            }) { "目录未获写入权限" }
        }
        return real.toFile()
    }

    override fun resolve(folder: String, relative: String, settings: WorkspaceDirectoryGrants): File = resolve(folder, relative, settings, write = false)

    fun list(folder: String, relative: String, settings: WorkspaceDirectoryGrants): String {
        val dir = resolve(folder, relative, settings)
        val entries = requireNotNull(dir.listFiles()) { "目录不可读" }
        val visible = entries.filter { !it.name.startsWith(".") && !java.nio.file.Files.isSymbolicLink(it.toPath()) }
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name })
        return JSONArray(visible.map { JSONObject().put("name", it.name).put("directory", it.isDirectory) }).toString()
    }

    fun read(folder: String, relative: String, settings: WorkspaceDirectoryGrants): String {
        val file = resolve(folder, relative, settings)
        require(file.isFile) { "只能查看文件" }
        val format = format(file)
        val view = JSONObject()
            .put("folder", folder)
            .put("relative", relative)
            .put("name", file.name)
            .put("language", file.extension.lowercase())
            .put("format", format.wire)
        if (format == Format.PDF) {
            require(file.length() <= MAX_PDF_BYTES) { "PDF 超过 ${MAX_PDF_BYTES / 1024 / 1024} MB，请在文件管理器中打开" }
            return view.put("size", file.length()).toString()
        }
        if (format == Format.HTML) {
            require(file.length() <= MAX_HTML_BYTES) { "网页超过 ${MAX_HTML_BYTES / 1024 / 1024} MB，请在文件管理器中打开" }
            // A page can be tens of megabytes: the bridge carries a ticket, the bytes go over HTTP.
            return view.put("size", file.length()).put("ticket", htmlTicket(folder, relative)).toString()
        }
        val bytes = readBounded(file, MAX_SOURCE_BYTES)
        val content = decodeText(bytes)
        view.put("size", bytes.size).put("text", content)
        if (format == Format.MARKDOWN && editableText(content, bytes) &&
            writableFile(folder, relative, settings) == file) {
            view.put("revision", revision(bytes))
        }
        return view.toString()
    }

    fun readPdf(folder: String, relative: String, settings: WorkspaceDirectoryGrants): ByteArray {
        val file = resolve(folder, relative, settings)
        require(file.isFile && format(file) == Format.PDF) { "无法打开此 PDF" }
        return readBounded(file, MAX_PDF_BYTES)
    }

    private fun htmlTicket(folder: String, relative: String): String = synchronized(htmlTickets) {
        val ticket = ByteArray(16).also(SecureRandom()::nextBytes).joinToString("") { "%02x".format(it) }
        htmlTickets[ticket] = folder to relative
        ticket
    }

    /** The page behind a ticket from [read]; the folder grant is checked again on every use. */
    fun html(ticket: String, settings: WorkspaceDirectoryGrants): File {
        val (folder, relative) = synchronized(htmlTickets) { htmlTickets[ticket] } ?: error("网页未打开")
        val file = resolve(folder, relative, settings)
        require(file.isFile && format(file) == Format.HTML && file.length() <= MAX_HTML_BYTES) { "无法打开此网页" }
        return file
    }

    @Synchronized
    fun save(folder: String, relative: String, expected: String, text: String, settings: WorkspaceDirectoryGrants): SaveResult {
        val file = writableFile(folder, relative, settings) ?: return SaveResult.READ_ONLY
        if (format(file) != Format.MARKDOWN) return SaveResult.READ_ONLY
        if (file.length() > MAX_SOURCE_BYTES) return SaveResult.CONFLICT
        val bytes = readBounded(file, MAX_SOURCE_BYTES)
        if (revision(bytes) != expected) return SaveResult.CONFLICT
        val original = decodeText(bytes)
        if (!editableText(original, bytes) || '\u0000' in text) return SaveResult.READ_ONLY
        val lines = text.replace("\r\n", "\n").replace('\r', '\n')
        val output = (if (original.startsWith('\uFEFF')) "\uFEFF" else "") +
            (if ("\r\n" in original) lines.replace("\n", "\r\n") else lines)
        val updated = output.toByteArray(Charsets.UTF_8)
        if (updated.size > MAX_SOURCE_BYTES) return SaveResult.LIMIT
        if (bytes.contentEquals(updated)) return SaveResult.SAVED

        val path = file.toPath()
        val staged = Files.createTempFile(path.parent, ".reduction-source-", ".tmp")
        try {
            Files.copy(path, staged, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            staged.toFile().outputStream().use {
                it.write(updated)
                it.fd.sync()
            }
            if (writableFile(folder, relative, settings) != file ||
                revision(readBounded(file, MAX_SOURCE_BYTES)) != expected) return SaveResult.CONFLICT
            file.installFrom(staged.toFile())
            return SaveResult.SAVED
        } finally {
            runCatching { Files.deleteIfExists(staged) }
        }
    }

    private fun writableFile(folder: String, relative: String, settings: WorkspaceDirectoryGrants): File? =
        runCatching { resolve(folder, relative, settings, write = true) }.getOrNull()?.takeIf {
            it.isFile && Files.isWritable(it.toPath()) && Files.isWritable(it.toPath().parent)
        }

    private fun readBounded(file: File, limit: Int): ByteArray {
        require(file.length() <= limit) { "文件超过 ${limit / 1024} KB，未在页内打开" }
        return Files.newInputStream(file.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS).use {
            it.readNBytes(limit + 1).also { bytes -> require(bytes.size <= limit) { "文件在读取时超过大小上限" } }
        }
    }

    private fun revision(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes).joinToString("") { "%02x".format(it) }

    private fun editableText(text: String, bytes: ByteArray): Boolean {
        val withoutCrLf = text.replace("\r\n", "")
        return text.toByteArray(Charsets.UTF_8).contentEquals(bytes) &&
            '\r' !in withoutCrLf && !("\r\n" in text && '\n' in withoutCrLf)
    }

    /** UTF-16 with a BOM, else UTF-8, else GB18030; tabs and newlines are kept as they are. */
    private fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 2) {
            val head = ((bytes[0].toInt() and 0xff) shl 8) or (bytes[1].toInt() and 0xff)
            if (head == 0xfeff || head == 0xfffe) return String(bytes, Charset.forName("UTF-16"))
        }
        require(bytes.none { it == 0.toByte() }) { "不是文本文件，未在页内打开" }
        return runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes)).toString()
        }.getOrElse { String(bytes, Charset.forName("GB18030")) }
    }

    private companion object {
        const val MAX_SOURCE_BYTES = 1_048_576
        const val MAX_PDF_BYTES = 32 * 1_048_576
        const val MAX_HTML_BYTES = 128L * 1_048_576

        val sources = EntryFile<String>(
            name = "card-sources.json",
            writes = 1,
            reads = 1..1,
            parse = { _, value -> value as? String ?: throw IllegalArgumentException("不是路径文本") },
            render = { it },
            onUnreadableSave = SavePolicy.Refuse,
            report = { System.err.println(it) }
        )
    }
}
