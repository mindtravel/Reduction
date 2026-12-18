package com.mindtravel.reduction.runtime.api.io

import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** What a save does when the file on disk cannot be read. */
sealed interface SavePolicy {
    /** Credentials and grants: keep the original and refuse to overwrite it. */
    data object Refuse : SavePolicy

    /** Re-settable preferences: keep the original under a timestamped name, then write. */
    data object BackupThenOverwrite : SavePolicy
}

/** Raised by a [SavePolicy.Refuse] save when the existing file cannot be read. */
class UserFileUnreadable(val path: File, val reason: String) :
    IllegalStateException("无法保存 ${path.path}：$reason")

/** The result of [UserFile.inspect], for diagnostics and the release tool. */
sealed interface UserFileInspection {
    data object Absent : UserFileInspection
    data class Readable(val version: Int) : UserFileInspection
    data class Unusable(val reason: String) : UserFileInspection
}

/** The exact document a [UserFile] is about to install. */
class UserFileDocument(val json: JSONObject, val bytes: ByteArray)

/**
 * One declaration for how a user file is read, upgraded and written.
 *
 * [parse] and [render] work on the document without its `schema` field. [migrations] maps
 * version N to the step that produces N+1. [report] receives a sentence for the user log;
 * it never contains file content.
 */
class UserFile<T>(
    val name: String,
    val writes: Int,
    val reads: IntRange,
    val default: () -> T,
    val parse: (JSONObject) -> T,
    val render: (T) -> JSONObject,
    val migrations: Map<Int, (JSONObject) -> JSONObject> = emptyMap(),
    /** Turns a document that is not a JSON object (such as a version-1 array) into its version-1 object, or null. */
    val legacyDocument: ((String) -> JSONObject?)? = null,
    /** The inverse of [legacyDocument]: the text of a version-1 document that is not a JSON object. */
    val legacyText: ((JSONObject) -> String)? = null,
    val onUnreadableSave: SavePolicy = SavePolicy.Refuse,
    val maxBytes: Int = DEFAULT_MAX_BYTES,
    val report: (String) -> Unit = {},
    private val install: (File, File) -> Unit = { from, target -> target.installFrom(from) },
    private val tempFile: (File) -> File = { directory -> File.createTempFile(".user-file-", ".tmp", directory) }
) {
    init {
        require(writes >= 1) { "writes must be at least 1" }
        require(reads.first >= 1) { "the readable range starts at 1" }
        require(reads.last <= writes) { "a readable version cannot be newer than the written version" }
        require(legacyText == null || writes == 1) { "only version 1 can be a document that is not a JSON object" }
    }

    /**
     * Version 1 is the shape releases wrote before this declaration existed, so it carries no
     * `schema` field and those releases can still read what this one writes. A version above 1
     * names itself.
     */
    private fun document(body: JSONObject): UserFileDocument {
        if (writes > 1) body.put("schema", writes)
        val text = legacyText?.invoke(body) ?: body.toString(2)
        return UserFileDocument(body, text.toByteArray(Charsets.UTF_8))
    }

    private sealed interface Load {
        data object Absent : Load
        class Ready(val version: Int, val json: JSONObject) : Load
        class Bad(val reason: String) : Load
    }

    /** Read the current value. A missing or unusable file yields [default]; no file is changed. */
    fun read(file: File): T = when (val loaded = load(file)) {
        Load.Absent -> default()
        is Load.Ready -> try {
            parse(content(loaded.json))
        } catch (_: Exception) {
            fallback("内容格式无效")
        }
        is Load.Bad -> fallback(loaded.reason)
    }

    /** Inspect the file without changing it. */
    fun inspect(file: File): UserFileInspection = when (val loaded = load(file)) {
        Load.Absent -> UserFileInspection.Absent
        is Load.Ready -> UserFileInspection.Readable(loaded.version)
        is Load.Bad -> UserFileInspection.Unusable(loaded.reason)
    }

    /** Read the raw document without its schema, or null when the whole file is unusable. */
    fun readDocument(file: File): JSONObject? = when (val loaded = load(file)) {
        Load.Absent -> JSONObject()
        is Load.Ready -> content(loaded.json)
        is Load.Bad -> {
            report("$name：${loaded.reason}，已使用内置默认值")
            null
        }
    }

    /** Replace the current value. Top-level keys this declaration does not understand are kept. */
    fun save(file: File, value: T) = writeDocument(file, encode(file, value))

    /** Build the document [save] would install. */
    fun encode(file: File, value: T): UserFileDocument = encodeDocument(file, render(value))

    /**
     * Build a document from an already rendered body. A key on disk that [parse] and [render]
     * do not account for is carried over; a key they do account for and [body] omits is removed,
     * so deleting an entry or clearing a credential really deletes it.
     */
    fun encodeDocument(file: File, body: JSONObject): UserFileDocument {
        val base = loadForSave(file).also { it.remove("schema") }
        val understood = try {
            render(parse(JSONObject(base.toString()))).keys().asSequence().toSet()
        } catch (_: Exception) {
            emptySet()
        }
        val merged = JSONObject()
        for (key in base.keys()) if (key !in understood) merged.put(key, base.get(key))
        for (key in body.keys()) merged.put(key, body.get(key))
        return document(merged)
    }

    /** Install a document atomically. The previous file survives until the move. */
    fun writeDocument(file: File, document: UserFileDocument) {
        val directory = file.absoluteFile.parentFile
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IllegalStateException("无法创建目录 ${directory.path}")
        }
        val temporary = tempFile(directory)
        try {
            FileOutputStream(temporary).use { output ->
                output.write(document.bytes)
                output.fd.sync()
            }
            install(temporary, file)
        } finally {
            runCatching { temporary.delete() }
        }
    }

    // Entry-level files: every top-level key is independent of the others.

    fun <E> parseEntries(document: JSONObject, parseEntry: (String, Any?) -> E): Map<String, E> {
        val entries = linkedMapOf<String, E>()
        for (key in document.keys()) {
            val parsed = try {
                parseEntry(key, document.opt(key))
            } catch (error: Exception) {
                report("$name：条目 $key 无法读取（${error.javaClass.simpleName}），已跳过")
                continue
            }
            entries[key] = parsed
        }
        return entries
    }

    /** Parse each entry separately; an unreadable entry is reported and skipped. */
    fun <E> readEntries(file: File, parseEntry: (String, Any?) -> E): Map<String, E> =
        readDocument(file)?.let { parseEntries(it, parseEntry) } ?: emptyMap()

    /** Parse every entry strictly from one read of the file; any unusable document or entry fails. */
    fun <E> readEntriesStrict(file: File, parseEntry: (String, Any?) -> E): Map<String, E> = when (val loaded = load(file)) {
        Load.Absent -> emptyMap()
        is Load.Bad -> throw UserFileUnreadable(file, loaded.reason)
        is Load.Ready -> {
            val current = content(loaded.json)
            current.keys().asSequence().associateWith { key -> parseEntry(key, current.opt(key)) }
        }
    }

    /** Rewrite one entry and carry every other entry, including the ones that cannot be parsed. */
    fun <E> saveEntry(file: File, key: String, value: E, renderEntry: (E) -> Any?) {
        val base = loadForSave(file).also { it.remove("schema") }
        val merged = JSONObject(base.toString())
        merged.put(key, renderEntry(value) ?: JSONObject.NULL)
        writeDocument(file, document(merged))
    }

    private fun fallback(reason: String): T {
        report("$name：$reason，已使用内置默认值")
        return default()
    }

    private fun content(json: JSONObject): JSONObject = JSONObject(json.toString()).also { it.remove("schema") }

    private fun load(file: File): Load = WorkspaceStageProbe.measure("entry.load") {
        try {
            if (!file.exists()) Load.Absent
            else if (!file.isFile) Load.Bad("不是普通文件")
            else {
                val bytes = file.readBytes()
                when {
                    bytes.isEmpty() -> Load.Bad("文件为空")
                    bytes.size > maxBytes -> Load.Bad("大小超过 $maxBytes 字节上限")
                    else -> {
                        val text = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
                        if (text.isBlank()) Load.Bad("文件为空") else readVersion(text)
                    }
                }
            }
        } catch (_: Exception) {
            Load.Bad("无法读取")
        }
    }

    private fun readVersion(text: String): Load {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            val legacy = legacyDocument?.let { hook ->
                try {
                    hook(text)
                } catch (_: Exception) {
                    null
                }
            }
            legacy ?: return Load.Bad("不是合法 JSON")
        }
        val version = if (!json.has("schema")) 1 else when (val raw = json.opt("schema")) {
            is Int -> raw
            is Long -> if (raw in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) raw.toInt()
            else return Load.Bad("schema 字段不是整数")
            else -> return Load.Bad("schema 字段不是整数")
        }
        if (version > reads.last) return Load.Bad("版本 $version 高于可读版本 ${reads.last}")
        if (version < reads.first) return Load.Bad("版本 $version 低于可读版本 ${reads.first}")
        var current = json
        var step = version
        while (step < writes) {
            val migrate = migrations[step] ?: return Load.Bad("缺少版本 $step 到 ${step + 1} 的升级步骤")
            current = try {
                migrate(JSONObject(current.toString()))
            } catch (_: Exception) {
                return Load.Bad("版本 $step 升级失败")
            }
            step++
        }
        return Load.Ready(version, current)
    }

    private fun loadForSave(file: File): JSONObject = when (val loaded = load(file)) {
        Load.Absent -> JSONObject()
        is Load.Ready -> JSONObject(loaded.json.toString())
        is Load.Bad -> when (onUnreadableSave) {
            SavePolicy.Refuse -> throw UserFileUnreadable(file, loaded.reason)
            SavePolicy.BackupThenOverwrite -> {
                backup(file)
                JSONObject()
            }
        }
    }

    private fun backup(file: File) {
        val parent = file.absoluteFile.parentFile
        val stamp = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'")
            .withZone(ZoneOffset.UTC).format(Instant.now())
        var target = File(parent, "${file.name}.unreadable-$stamp")
        var suffix = 1
        while (target.exists()) target = File(parent, "${file.name}.unreadable-$stamp-${suffix++}")
        try {
            Files.move(file.toPath(), target.toPath())
        } catch (error: Exception) {
            throw UserFileUnreadable(file, "无法备份不可读文件（${error.javaClass.simpleName}）")
        }
    }

    companion object {
        const val DEFAULT_MAX_BYTES: Int = 1 shl 20
    }
}

/**
 * A [UserFile] whose top-level keys are independent entries. Reading keeps the good entries;
 * writing one entry keeps every other entry, including entries this build cannot parse.
 */
class EntryFile<E>(
    val name: String,
    val writes: Int,
    val reads: IntRange,
    val parse: (String, Any?) -> E,
    val render: (E) -> Any?,
    val migrations: Map<Int, (JSONObject) -> JSONObject> = emptyMap(),
    val onUnreadableSave: SavePolicy = SavePolicy.Refuse,
    val maxBytes: Int = UserFile.DEFAULT_MAX_BYTES,
    val report: (String) -> Unit = {},
    install: (File, File) -> Unit = { from, target -> target.installFrom(from) },
    tempFile: (File) -> File = { directory -> File.createTempFile(".user-file-", ".tmp", directory) }
) {
    private val document = UserFile<JSONObject>(
        name = name,
        writes = writes,
        reads = reads,
        default = { JSONObject() },
        parse = { it },
        render = { it },
        migrations = migrations,
        onUnreadableSave = onUnreadableSave,
        maxBytes = maxBytes,
        report = report,
        install = install,
        tempFile = tempFile
    )

    fun inspect(file: File): UserFileInspection = document.inspect(file)

    fun readDocument(file: File): JSONObject? = document.readDocument(file)

    fun parseEntries(document: JSONObject): Map<String, E> = this.document.parseEntries(document, parse)

    fun readEntries(file: File): Map<String, E> = document.readEntries(file, parse)

    fun readEntriesStrict(file: File): Map<String, E> = document.readEntriesStrict(file, parse)

    fun saveEntry(file: File, key: String, value: E) = document.saveEntry(file, key, value, render)

    fun encodeDocument(file: File, body: JSONObject): UserFileDocument = document.encodeDocument(file, body)

    fun writeDocument(file: File, value: UserFileDocument) = document.writeDocument(file, value)

    /** Replace the readable entries with [values]; entries this build cannot parse stay as they are. */
    fun save(file: File, values: Map<String, E>) {
        val body = JSONObject()
        val existing = if (document.inspect(file) is UserFileInspection.Readable) document.readDocument(file) else null
        if (existing != null) for (key in existing.keys()) {
            if (key !in values && runCatching { parse(key, existing.opt(key)) }.isFailure) body.put(key, existing.get(key))
        }
        for ((key, value) in values) body.put(key, render(value) ?: JSONObject.NULL)
        document.save(file, body)
    }
}
