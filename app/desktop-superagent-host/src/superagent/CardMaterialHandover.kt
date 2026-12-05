package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.CanonicalJson
import com.mindtravel.reduction.runtime.api.io.installFrom
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Text a non-personal workspace wants personal to turn into a card. The bytes are content
 * addressed; the record remembers the suggested name, sha256 and source workspace so personal
 * reads exactly the delivered text and the handover stays auditable.
 */
class CardMaterialHandover(root: File) {
    data class Entry(
        val id: String,
        val name: String,
        val sha256: String,
        val size: Long,
        val sourceWorkspace: String,
        val libraryId: String,
        val messageId: String
    ) {
        val title get() = "写卡材料-" + sourceWorkspace.replace(Regex("[/\\\\]"), "-") + "-" +
            name.replace(Regex("[/\\\\]"), "-") + ".txt"
    }

    private val records = File(root, "records")
    private val objects = File(root, "objects")

    /** The entry this material has or would have; its id covers the work, the source, the name and the text. */
    fun entry(libraryId: String, messageId: String, sourceWorkspace: String, name: String, text: String): Entry {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val sha256 = digest(bytes)
        val id = digest(CanonicalJson.canonical(org.json.JSONArray(listOf(libraryId, messageId, sourceWorkspace, sha256, name)))
            .toByteArray(Charsets.UTF_8))
        return Entry(id, name, sha256, bytes.size.toLong(), sourceWorkspace, libraryId, messageId)
    }

    fun record(libraryId: String, messageId: String, sourceWorkspace: String, name: String, text: String): Entry {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val (id, _, sha256) = entry(libraryId, messageId, sourceWorkspace, name, text)
        writeOnce(File(objects, sha256), bytes, sha256)
        val row = JSONObject().put("libraryId", libraryId).put("messageId", messageId)
            .put("sourceWorkspace", sourceWorkspace).put("name", name).put("sha256", sha256).put("size", bytes.size)
        writeOnce(File(records, "$id.json"), row.toString().toByteArray(Charsets.UTF_8), digest(row.toString().toByteArray(Charsets.UTF_8)))
        return Entry(id, name, sha256, bytes.size.toLong(), sourceWorkspace, libraryId, messageId)
    }

    fun find(libraryId: String, messageId: String): List<Entry> {
        val directory = records.listFiles { file -> file.isFile && file.name.endsWith(".json") }.orEmpty()
        return directory.mapNotNull { file ->
            val row = runCatching { JSONObject(file.readText(Charsets.UTF_8)) }.getOrNull() ?: return@mapNotNull null
            if (row.optString("libraryId") != libraryId || row.optString("messageId") != messageId) return@mapNotNull null
            Entry(file.name.removeSuffix(".json"), row.getString("name"), row.getString("sha256"),
                row.getLong("size"), row.getString("sourceWorkspace"), libraryId, messageId)
        }.sortedBy { it.id }
    }

    /** Withdraw a record that was never accepted, so a retry is not blocked by an orphan. */
    fun discard(entry: Entry) {
        File(records, entry.id + ".json").delete()
    }

    /** Copy the frozen text into the reading workspace's object directory after verifying its digest. */
    fun ensureObject(entry: Entry, directory: File) {
        val source = File(objects, entry.sha256)
        val bytes = source.readBytes()
        require(digest(bytes) == entry.sha256 && bytes.size.toLong() == entry.size) { "写卡材料已损坏" }
        writeOnce(File(directory, entry.sha256), bytes, entry.sha256)
    }

    private fun writeOnce(target: File, bytes: ByteArray, expected: String) {
        if (target.isFile) {
            val existing = target.readBytes()
            require(digest(existing) == expected) { "写卡材料位置已被其他内容占用" }
            return
        }
        val parent = requireNotNull(target.parentFile) { "写卡材料目录无效" }
        Files.createDirectories(parent.toPath())
        val tmp = File.createTempFile(".card-material-", ".tmp", parent)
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
