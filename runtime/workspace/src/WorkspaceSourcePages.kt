package com.mindtravel.reduction.runtime.workspace

import com.mindtravel.reduction.runtime.loading.tool.PdfSource

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.charset.CharacterCodingException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.security.DigestInputStream
import java.security.MessageDigest

/** Live, read-only project browsing for a bound ticket. References contain only workspace-relative paths. */
class WorkspaceSourcePages(
    root: File,
    private val authorize: (File) -> File,
    private val checkActive: () -> Unit,
    /** The workspace name a multi-workspace reader exposes; blank keeps the existing refs. */
    private val mount: String = ""
) {
    init {
        require(mount.isEmpty() || mount.none { it == '/' || it == '\\' || it.isISOControl() }) {
            "工作区名不能包含分隔符或控制字符：$mount"
        }
    }
    private val base = root.toPath().toRealPath()
    private data class Entry(val name: String, val directory: Boolean)
    private val sha = Regex("[0-9a-f]{64}")

    companion object {
        const val ROOT = "workspace/source"
        // Machine credentials and generated/private state have no place in a source listing. These cover
        // the release inputs and runtime exports excluded by Reduction's .gitignore, including copied profiles.
        private val privateFolders = setOf(".git",".ssh",".gnupg",".aws",".azure",".kube","keystore")
        private val excluded = setOf(".gradle",".kotlin","build","dist","backup","node_modules","__pycache__",".models",
            ".edge-chat-preview","personal-log","review-recordings","native-agent-runs","tts_cache","turn-replay",
            "chat_history.json","agent-runs.json","agent-runs.json.events","review-question.json","agent-workflow.json",
            "local.properties","keystore.properties",".git-credentials",".npmrc",".pypirc",".netrc",
            "id_rsa","id_dsa","id_ecdsa","id_ed25519")
        private val generatedFolders = setOf(".gradle",".kotlin","build","dist","node_modules","__pycache__",".models")
        private val privateExtensions = setOf("jks","keystore","p12","pfx","pem","key","sqlite3","sqlite3-wal","sqlite3-shm","log")
        private val sampleEnvironment = setOf(".env.example",".env.sample",".env.template","local.env.example")
        private const val DIRECTORY_PAGE = 40
        private const val TEXT_PAGE = 4000
        fun handles(ref: String) = ref == ROOT || ref.startsWith("$ROOT/")
    }

    fun rootReference(): JSONObject = JSONObject().put("tool","read").put("kind","directory").put("ref",ROOT)

    /** Keep source-listing performance exclusions out of the live workspace permission boundary. */
    fun shellExclusions(allowsPath: (Path) -> Boolean): JSONArray {
        checkActive()
        require(allowsPath(base) && inSourceRange(base) && base.toRealPath() == base) { "工作区挂载根不可用" }
        val excluded = JSONArray()
        val pending = ArrayDeque<Path>()
        pending.add(base)
        var nextCheck = System.nanoTime()
        while (pending.isNotEmpty()) {
            Files.newDirectoryStream(pending.removeFirst()).use { children ->
                for (child in children) {
                    if (System.nanoTime() >= nextCheck) {
                        checkActive()
                        nextCheck = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(250)
                    }
                    val attrs = Files.readAttributes(child, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
                    // Windows junctions are directories to Java and links to WSL. Their targets also
                    // resolve inside the namespace; mounting over a missing target would reject the whole command.
                    if (attrs.isSymbolicLink) continue
                    val actual = child.toRealPath()
                    if (actual != child) continue
                    val allowedName = safeName(child.fileName.toString()) ||
                        attrs.isDirectory && child.fileName.toString().lowercase() in generatedFolders
                    val allowed = allowedName && allowsPath(actual) && inSourceRange(actual)
                    if (!allowed) excluded.put(JSONObject().put("path",base.relativize(child).joinToString("/"))
                        .put("directory",attrs.isDirectory))
                    else if (attrs.isDirectory) pending.add(child)
                }
            }
        }
        checkActive()
        return excluded
    }

    /** Capture one explicitly named file, applying the same project and private-path checks as source paging. */
    fun <T> inspectArtifact(relative: String, inspect: (File) -> T): T =
        inspectFile(relative, true, Long.MAX_VALUE, inspect)

    fun <T> inspectSource(relative: String, limit: Long, inspect: (File) -> T): T =
        inspectFile(relative, false, limit, inspect)

    fun <T> inspectPdf(ref: String, inspect: (PdfSource) -> T): T {
        val (relative, expected) = sourceReference(ref)
        require(relative.endsWith(".pdf", ignoreCase = true)) { "请选择工作区 PDF" }
        return try {
            inspectSource(relative, TaskOriginals.inputLimit(relative)) { file ->
                val digest = MessageDigest.getInstance("SHA-256")
                DigestInputStream(file.inputStream(), digest).use { it.transferTo(java.io.OutputStream.nullOutputStream()) }
                val revision = digest.digest().joinToString("") { "%02x".format(it) }
                checkRevision(expected, revision)
                inspect(PdfSource(file, relative.substringAfterLast('/'), "$ROOT/version/$revision/$relative", revision))
            }
        } catch (_: IOException) {
            throw ToolProblem("not_found", "工作区 PDF 不可读或已移动")
        }
    }

    fun snapshotPath(relative: String, artifact: Boolean): Path {
        val parts = relative.split('/')
        if (parts.any { !safeName(it) && !(artifact && it.lowercase() in setOf("build", "dist")) }) {
            throw ToolProblem("permission", "原件必须是允许读取的工作区相对文件")
        }
        return parts.fold(base) { parent, part -> parent.resolve(part) }
    }

    private fun <T> inspectFile(relative: String, artifact: Boolean, limit: Long, inspect: (File) -> T): T {
        val candidate = snapshotPath(relative, artifact)
        checkActive()
        val path = verified(candidate)
        val before = Files.readAttributes(path, BasicFileAttributes::class.java, NOFOLLOW_LINKS)
        require(before.isRegularFile) { "原件路径必须是普通文件" }
        require(before.size() <= limit) { "原件超过本次任务支持的文件大小" }
        val copy = Files.createTempFile("reduction-workspace-artifact-", ".tmp")
        try {
            val captured = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path, NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(copy).use { out ->
                    val reader = DigestInputStream(input, captured)
                    if (limit == Long.MAX_VALUE) reader.copyTo(out)
                    else {
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var total = 0L
                        var read = reader.read(buffer)
                        while (read >= 0) {
                            total += read
                            require(total <= limit) { "原件超过本次任务支持的文件大小" }
                            out.write(buffer, 0, read)
                            read = reader.read(buffer)
                        }
                    }
                }
            }
            val result = inspect(copy.toFile())
            checkActive()
            val live = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(verified(candidate), NOFOLLOW_LINKS).use { input ->
                DigestInputStream(input,live).transferTo(java.io.OutputStream.nullOutputStream())
            }
            val after = Files.readAttributes(verified(candidate), BasicFileAttributes::class.java, NOFOLLOW_LINKS)
            require(after.isRegularFile && before.fileKey() == after.fileKey() &&
                before.size() == after.size() && before.lastModifiedTime() == after.lastModifiedTime() &&
                MessageDigest.isEqual(captured.digest(),live.digest())) {
                "产物在核验期间发生变化"
            }
            checkActive()
            return result
        } finally { Files.deleteIfExists(copy) }
    }

    private fun safeName(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == ".." || name.any { it == '/' || it == '\\' || it == ':' || it.code < 32 }) return false
        val lower = name.lowercase()
        if (lower in privateFolders || lower in excluded || lower.split('.').any { it in privateExtensions }) return false
        if (lower == ".env" || lower.startsWith(".env.") || lower == "local.env" || lower.startsWith("local.env."))
            return lower in sampleEnvironment
        return !lower.startsWith("keystore.properties.") && !lower.startsWith("local.properties.")
    }

    /**
     * Private folders and copied profiles are judged below the workspace root. Where the root itself
     * lives is the host's choice: a ticket's draft sits under the application's own data directory.
     */
    private fun inSourceRange(actual: Path): Boolean {
        if (!actual.startsWith(base)) return false
        val segments = base.relativize(actual).map { it.toString().lowercase() }
        val copiedProfile = segments.windowed(2).any { it == listOf(".config","reduction") } ||
            segments.windowed(3).any { it == listOf(".local","share","reduction") }
        return !copiedProfile && segments.none { it in privateFolders }
    }

    private fun verified(path: Path): Path {
        val actual = authorize(path.toFile()).toPath()
        if (actual != path || !inSourceRange(actual))
            throw ToolProblem("permission","项目源码引用不在授权目录中")
        return actual
    }

    fun originalOptions(ref: String, offset: Int): JSONObject {
        val directory = page(ref, offset, directoryOnly = true)
        val relative = directory.getString("path")
        val items = directory.getJSONArray("entries").objects().map { entry ->
            val name = entry.getString("name")
            val isDirectory = entry.getString("kind") == "directory"
            val target = if (isDirectory) entry.getString("ref") else
                listOf(mount, relative, name).filter(String::isNotEmpty).joinToString("/")
            JSONObject().put("name",name).put("ref",target).put("directory",isDirectory)
        }
        return JSONObject().put("items",JSONArray(items)).put("ref",directory.getString("ref")).put("path",relative).apply {
            if (directory.has("nextOffset")) put("nextOffset",directory.getInt("nextOffset"))
        }
    }

    fun page(ref: String, offset: Int, directoryOnly: Boolean = false): JSONObject {
        require(offset >= 0) { "源码读取位置无效" }
        val (relative, revision) = sourceReference(ref)
        require(offset == 0 || revision != null) { "续读请使用上一页返回的版本引用" }
        val components = if (relative.isEmpty()) emptyList() else relative.split('/')
        require(components.all(::safeName)) { "项目源码路径无效" }
        val candidate = components.fold(base) { path,name -> path.resolve(name) }
        try {
            checkActive()
            val path = verified(candidate)
            val before = Files.readAttributes(path,BasicFileAttributes::class.java,NOFOLLOW_LINKS)
            val result = when {
                before.isDirectory -> directoryPage(path,relative,offset,revision)
                before.isRegularFile && !directoryOnly -> filePage(path,offset,revision)
                else -> throw IllegalArgumentException("请选择项目目录或普通文本文件")
            }
            checkActive()
            val after = Files.readAttributes(verified(candidate),BasicFileAttributes::class.java,NOFOLLOW_LINKS)
            if (before.fileKey() != after.fileKey() || before.isRegularFile &&
                (before.size() != after.size() || before.lastModifiedTime() != after.lastModifiedTime()))
                throw ToolProblem("version_conflict","源码已变化，请从头读取")
            val current = result.getString("sha256")
            val suffix = listOf(mount, relative).filter(String::isNotEmpty).joinToString("/")
            return result.put("path",relative).put("ref","$ROOT/version/$current" + if (suffix.isEmpty()) "" else "/$suffix")
        } catch (_: CharacterCodingException) {
            throw IllegalArgumentException("请选择 UTF-8 文本文件")
        } catch (_: IOException) {
            throw ToolProblem("not_found","项目源码不可读或已移动")
        }
    }

    private fun sourceReference(ref: String): Pair<String, String?> {
        require(handles(ref)) { "未知项目源码引用" }
        val tail = ref.removePrefix(ROOT)
        fun withoutMount(rest: String): String = when {
            mount.isEmpty() -> rest
            rest == mount -> ""
            rest.startsWith("$mount/") -> rest.removePrefix("$mount/")
            else -> throw IllegalArgumentException("未知项目源码引用")
        }
        return when {
            tail.isEmpty() -> "" to null
            tail.startsWith("/path/") -> withoutMount(tail.removePrefix("/path/")).also {
                require(it.isNotEmpty() || mount.isNotEmpty()) { "未知项目源码引用" }
            } to null
            tail.startsWith("/version/") -> {
                val versioned = tail.removePrefix("/version/")
                val revision = versioned.substringBefore('/')
                require(sha.matches(revision)) { "源码版本引用无效" }
                withoutMount(versioned.substringAfter('/', "")) to revision
            }
            else -> throw IllegalArgumentException("未知项目源码引用")
        }
    }

    private fun checkRevision(expected: String?, current: String) {
        if (expected != null && expected != current) throw ToolProblem("version_conflict","源码已变化，请从头读取")
    }

    private fun directoryPage(directory: Path, relative: String, offset: Int, expected: String?): JSONObject {
        val entries = mutableListOf<Entry>()
        Files.newDirectoryStream(directory).use { paths ->
            for (child in paths) {
                val name = child.fileName.toString()
                if (!safeName(name)) continue
                val attrs = try {
                    Files.readAttributes(verified(child),BasicFileAttributes::class.java,NOFOLLOW_LINKS)
                } catch (e: ToolProblem) {
                    if (e.code != "permission") throw e
                    continue
                } catch (_: IOException) { continue }
                if (attrs.isDirectory || attrs.isRegularFile) entries += Entry(name,attrs.isDirectory)
            }
        }
        entries.sortWith(compareByDescending<Entry> { it.directory }.thenBy { it.name })
        val signature = JSONArray(entries.map { JSONArray(listOf(it.name,it.directory)) })
        val revision = com.mindtravel.reduction.runtime.api.CanonicalJson.digest(signature.toString().toByteArray())
        checkRevision(expected,revision)
        require(offset <= entries.size) { "目录读取位置无效" }
        val end = minOf(offset.toLong()+DIRECTORY_PAGE,entries.size.toLong()).toInt()
        val rows = entries.subList(offset,end).map { entry ->
            val inner = if (relative.isEmpty()) entry.name else "$relative/${entry.name}"
            val path = listOf(mount, inner).filter(String::isNotEmpty).joinToString("/")
            JSONObject().put("name",entry.name).put("kind",if (entry.directory) "directory" else "file").put("ref","$ROOT/path/$path")
        }
        return JSONObject().put("kind","directory").put("total",entries.size).put("entries",JSONArray(rows))
            .put("sha256",revision).apply {
                if (end < entries.size) put("nextOffset",end)
            }
    }

    private fun filePage(path: Path, offset: Int, expected: String?): JSONObject {
        val digest = MessageDigest.getInstance("SHA-256")
        val window = StringBuilder(TEXT_PAGE+2)
        val start = maxOf(0,offset-1).toLong()
        val limit = offset.toLong()+TEXT_PAGE+1
        var size = 0L
        var nextCheck = 1024L*1024
        java.io.InputStreamReader(DigestInputStream(Files.newInputStream(path,NOFOLLOW_LINKS),digest),Charsets.UTF_8.newDecoder()).use { reader ->
            val chars = CharArray(8192)
            while (true) {
                val n = reader.read(chars)
                if (n < 0) break
                require((0 until n).none { chars[it] == '\u0000' }) { "请选择 UTF-8 文本文件" }
                val from = maxOf(start,size)
                val to = minOf(limit,size+n)
                if (from < to) window.append(chars,(from-size).toInt(),(to-from).toInt())
                size += n
                if (size >= nextCheck) {
                    checkActive()
                    nextCheck = size+1024L*1024
                }
            }
        }
        val revision = digest.digest().joinToString("") { "%02x".format(it) }
        checkRevision(expected,revision)
        require(offset <= size) { "文件读取位置无效" }
        fun middle(i: Long): Boolean = i > 0 && i < size &&
            window[(i-start).toInt()].isLowSurrogate() && window[(i-start-1).toInt()].isHighSurrogate()
        val from = if (middle(offset.toLong())) offset.toLong()-1 else offset.toLong()
        var end = minOf(from+TEXT_PAGE,size)
        if (middle(end)) end++
        return JSONObject().put("kind","file").put("sha256",revision)
            .put("chars",size).put("offset",from).put("text",window.substring((from-start).toInt(),(end-start).toInt())).apply {
                if (end < size) put("nextOffset",end)
            }
    }
}
