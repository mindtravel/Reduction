package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.CanonicalJson
import com.mindtravel.reduction.runtime.api.io.installFrom
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Files a request hands to the receiving workspace. The bytes are content addressed and the record
 * remembers the name, the source (a workspace project or "assistant") and the target workspace, so
 * only the addressed workspace lists them and it reads exactly the bytes that were sent.
 */
class RequestAttachments(root: File) {
    data class Entry(
        val id: String,
        val name: String,
        val sha256: String,
        val size: Long,
        val source: String,
        val targetWorkspace: String,
        val libraryId: String,
        val messageId: String
    )

    private val records = File(root, "records")
    private val objects = File(root, "objects")

    fun record(libraryId: String, messageId: String, source: String, targetWorkspace: String,
               name: String, text: String): Entry =
        record(libraryId, messageId, source, targetWorkspace, name, text.toByteArray(Charsets.UTF_8))

    fun record(libraryId: String, messageId: String, source: String, targetWorkspace: String,
               name: String, bytes: ByteArray): Entry {
        val sha256 = digest(bytes)
        val id = digest(CanonicalJson.canonical(JSONArray(listOf(libraryId, messageId, source, targetWorkspace, sha256, name)))
            .toByteArray(Charsets.UTF_8))
        writeOnce(File(objects, sha256), bytes, sha256)
        val row = JSONObject().put("libraryId", libraryId).put("messageId", messageId)
            .put("source", source).put("targetWorkspace", targetWorkspace)
            .put("name", name).put("sha256", sha256).put("size", bytes.size)
        val encoded = row.toString().toByteArray(Charsets.UTF_8)
        writeOnce(File(records, "$id.json"), encoded, digest(encoded))
        return Entry(id, name, sha256, bytes.size.toLong(), source, targetWorkspace, libraryId, messageId)
    }

    fun find(libraryId: String, messageId: String, targetWorkspace: String): List<Entry> =
        records.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty().mapNotNull { file ->
            val row = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return@mapNotNull null
            if (row.optString("libraryId") != libraryId || row.optString("messageId") != messageId ||
                row.optString("targetWorkspace") != targetWorkspace) return@mapNotNull null
            Entry(file.name.removeSuffix(".json"), row.getString("name"), row.getString("sha256"),
                row.getLong("size"), row.getString("source"), targetWorkspace, libraryId, messageId)
        }.sortedBy { it.id }

    /** Withdraw a record that was never accepted, so a retry is not blocked by an orphan. */
    fun discard(entry: Entry) {
        File(records, entry.id + ".json").delete()
    }

    /** Copy the frozen text into the reading workspace's object directory after verifying its digest. */
    fun ensureObject(entry: Entry, directory: File) {
        val source = File(objects, entry.sha256)
        val bytes = source.readBytes()
        require(digest(bytes) == entry.sha256 && bytes.size.toLong() == entry.size) { "请求附件已损坏" }
        writeOnce(File(directory, entry.sha256), bytes, entry.sha256)
    }

    private fun writeOnce(target: File, bytes: ByteArray, expected: String) {
        if (target.isFile) {
            val existing = target.readBytes()
            require(digest(existing) == expected) { "请求附件位置已被其他内容占用" }
            return
        }
        val parent = requireNotNull(target.parentFile) { "请求附件目录无效" }
        Files.createDirectories(parent.toPath())
        val tmp = File.createTempFile(".request-attachment-", ".tmp", parent)
        try {
            tmp.writeBytes(bytes)
            target.installFrom(tmp)
        } finally {
            Files.deleteIfExists(tmp.toPath())
        }
    }

    private fun digest(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
