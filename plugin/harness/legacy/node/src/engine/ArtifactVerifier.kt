package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

/** Verifies an immutable copy supplied by an authorized host. Archive names never become extraction paths. */
object ArtifactVerifier {
    data class Result(val revision: String, val size: Long, val missing: List<String>, val memberRevisions: Map<String,String>)

    fun verify(file: File, subject: String, rule: JSONObject): Result {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        val revision = digest.digest().joinToString("") { "%02x".format(it) }
        val issues = mutableListOf<String>()
        val memberRevisions = linkedMapOf<String,String>()
        val type = rule.optString("kind")
        if (file.length() == 0L) issues += "$subject：文件为空"
        else if (type == "zip" || subject.endsWith(".xlsx", true) || subject.endsWith(".zip", true)) {
            inspect(file, subject, rule, subject.endsWith(".xlsx", true) && type != "zip", issues, ArchiveReadBudget(), memberRevisions)
        } else if (isText(subject)) {
            file.inputStream().use { if (!hasText(it)) issues += "$subject：文本文件没有可读内容" }
        }
        return Result(revision, file.length(), issues, memberRevisions)
    }

    private fun inspect(file: File, label: String, rule: JSONObject, workbook: Boolean, issues: MutableList<String>,
                        budget: ArchiveReadBudget, memberRevisions: MutableMap<String,String>? = null) {
        try {
            ZipFile(file).use { zip ->
                val contents = ArtifactArchive(zip, budget)
                if (workbook) {
                    WorkbookVerifier.verify(contents, rule).forEach { issues += "$label：$it" }
                    contents.verifyRemaining()
                    return
                }
                require(contents.files.values.any { it.size > 0 }) { "压缩包没有非空文件" }
                val entries = rule.optJSONArray("entries") ?: org.json.JSONArray()
                for (i in 0 until entries.length()) {
                    val item = entries.getJSONObject(i)
                    val name = item.getString("path")
                    val entryLabel = "$label / $name"
                    val kind = item.getString("type")
                    if (kind == "directory") {
                        val prefix = name.trimEnd('/') + "/"
                        val sample = contents.files.values.firstOrNull { it.name.startsWith(prefix) && it.size > 0 }
                        if (sample == null) issues += "$entryLabel：目录中没有非空文件"
                        continue
                    }
                    val entry = contents.files[name]
                    if (entry == null || entry.size <= 0) {
                        issues += if (entry == null) "$entryLabel：缺少文件" else "$entryLabel：文件为空"
                        continue
                    }
                    if (kind in setOf("xlsx", "zip") || name.endsWith(".xlsx", true) || name.endsWith(".zip", true)) {
                        val nested = Files.createTempFile("reduction-archive-member-", ".zip").toFile()
                        try {
                            contents.read(entry) { input -> nested.outputStream().use { out -> input.copyTo(out) } }
                            inspect(nested, entryLabel, item, kind == "xlsx" || name.endsWith(".xlsx", true), issues, budget)
                        } finally { Files.deleteIfExists(nested.toPath()) }
                    } else if (isText(name) && !contents.read(entry, ::hasText)) {
                        issues += "$entryLabel：文本文件没有可读内容"
                    }
                }
                contents.verifyRemaining()
                if (memberRevisions != null) for (i in 0 until entries.length()) {
                    val path = entries.getJSONObject(i).getString("path")
                    contents.revision(path)?.let { memberRevisions[path] = it }
                }
            }
        } catch (e: IllegalArgumentException) {
            issues += "$label：" + (e.message ?: "结构无效")
        } catch (_: java.io.IOException) {
            issues += "$label：压缩包无法完整读取"
        }
    }

    private fun isText(name: String) = name.substringAfterLast('.', "").lowercase() in
        setOf("md", "txt", "csv", "tsv", "json", "jsonl", "yaml", "yml")

    private fun hasText(input: InputStream): Boolean {
        val buffered = input.buffered()
        buffered.mark(2)
        val bom = (buffered.read() shl 8) or buffered.read()
        buffered.reset()
        val charset = when (bom) {
            0xfffe -> Charsets.UTF_16LE
            0xfeff -> Charsets.UTF_16BE
            else -> Charsets.UTF_8
        }
        val reader = buffered.reader(charset)
        val chars = CharArray(DEFAULT_BUFFER_SIZE)
        var found = false
        while (true) {
            val n = reader.read(chars)
            if (n < 0) return found
            for (i in 0 until n) {
                if (chars[i] == '\u0000') return false
                if (chars[i] != '\uFEFF' && !chars[i].isWhitespace()) found = true
            }
        }
    }
}

/** Reading a required entry checks its ZIP CRC and expanded length even when the parser stops early. */
internal class ArchiveReadBudget(var remaining: Long = 512L * 1024 * 1024)

internal class ArtifactArchive(private val archive: ZipFile, private val budget: ArchiveReadBudget) {
    private val discard = object : OutputStream() {
        override fun write(value: Int) = Unit
        override fun write(data: ByteArray, offset: Int, length: Int) = Unit
    }
    private val verified = mutableMapOf<String,String>()
    fun revision(path: String): String? = verified[path]
    val files = linkedMapOf<String, ZipEntry>()
    init {
        require(archive.size() <= 32_768) { "压缩包成员过多，无法核验" }
        val names = hashSetOf<String>()
        for (entry in archive.entries()) {
            val name = entry.name.removeSuffix("/")
            require(name.isNotEmpty() && name.split('/').none { it.isEmpty() || it == "." || it == ".." } &&
                name.none { it == '\\' || it == ':' || it.code < 32 } && names.add(name)) { "压缩包成员名无效或重复" }
            if (!entry.isDirectory) files[name] = entry
        }
    }

    fun <T> read(entry: ZipEntry, reader: (InputStream) -> T): T {
        require(entry.size >= 0 && entry.size <= budget.remaining) { "压缩包展开量超过核验上限" }
        val crc = CRC32()
        val digest = MessageDigest.getInstance("SHA-256")
        var size = 0L
        archive.getInputStream(entry).buffered().use { raw ->
            val checked = object : InputStream() {
                override fun read(): Int {
                    val value = raw.read()
                    if (value >= 0) { checkCount(1); crc.update(value); digest.update(value.toByte()) }
                    return value
                }
                override fun read(buffer: ByteArray, off: Int, len: Int): Int {
                    val n = raw.read(buffer, off, len)
                    if (n > 0) { checkCount(n); crc.update(buffer, off, n); digest.update(buffer, off, n) }
                    return n
                }
                private fun checkCount(count: Int) {
                    size += count
                    require(size <= entry.size && size <= budget.remaining) { "压缩包成员长度无效" }
                }
            }
            val result = reader(checked)
            checked.copyTo(discard)
            require(size == entry.size && crc.value == entry.crc) { "压缩包成员校验失败：${entry.name}" }
            budget.remaining -= size
            verified[entry.name] = digest.digest().joinToString("") { "%02x".format(it) }
            return result
        }
    }

    fun verifyRemaining() {
        for (entry in files.values) if (entry.name !in verified) read(entry) { it.copyTo(discard) }
    }
}
