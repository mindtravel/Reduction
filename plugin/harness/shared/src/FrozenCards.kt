package com.mindtravel.reduction.plugin.harness.shared

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId
import com.mindtravel.reduction.runtime.api.materials.WorkspaceCardStore
import org.json.JSONArray
import java.io.File
import java.io.InputStream
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.Base64

/** One content-addressed version of selected material or a workspace delivery. Paths stay inside this adapter. */
class FrozenCards(directory: File) {
    private val root = directory.toPath()
    private fun hash(value: ByteArray) = BlobHash.of(value).value
    private fun digest(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    private fun original(hash: BlobHash) = root.resolve("originals").resolve(hash.value)
    private fun manifest(revision: String) = root.resolve("versions").resolve(BlobHash(revision).value)

    private fun install(file: Path, expected: String, input: InputStream) {
        Files.createDirectories(file.parent)
        val tmp = Files.createTempFile(file.parent, ".incoming-", ".tmp")
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            Files.newOutputStream(tmp).use { dest -> DigestInputStream(input, sha).copyTo(dest) }
            require(digest(sha.digest()) == expected) { "工作区原件摘要不符" }
            try { Files.move(tmp, file) } catch (_: FileAlreadyExistsException) {
                check(Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) { "无效工作区原件" }
                val existing = MessageDigest.getInstance("SHA-256")
                Files.newInputStream(file).use { DigestInputStream(it, existing).transferTo(java.io.OutputStream.nullOutputStream()) }
                check(digest(existing.digest()) == expected) { "工作区原件已损坏" }
            }
        } finally { Files.deleteIfExists(tmp) }
    }

    fun freeze(card: Card, openOriginal: (AttachmentId) -> InputStream): String {
        val attachments = JSONArray()
        card.attachments.forEach { ref ->
            openOriginal(ref.id).use { install(original(ref.content), ref.content.value, it) }
            attachments.put(JSONArray(listOf(ref.id.value, ref.filename, ref.mediaType, ref.content.value)))
        }
        val body = JSONArray(listOf(card.id.value, card.title, card.folder, card.document, card.purpose, attachments)).toString().toByteArray()
        val revision = hash(body)
        body.inputStream().use { install(manifest(revision), revision, it) }
        return revision
    }

    fun card(revision: String): Card {
        val path = manifest(revision)
        check(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) { "缺少工作区卡片快照" }
        val bytes = Files.readAllBytes(path)
        check(hash(bytes) == revision) { "工作区卡片快照已变化" }
        val row = JSONArray(bytes.toString(Charsets.UTF_8))
        val items = row.getJSONArray(5)
        val refs = (0 until items.length()).map { i ->
            val item = items.getJSONArray(i)
            AttachmentRef(AttachmentId(item.getString(0)), item.getString(1), item.getString(2), BlobHash(item.getString(3)))
        }
        return Card(CardId(row.getString(0)), row.getString(1), row.getString(2), row.getString(3), row.getString(4), refs)
    }

    fun verify(revision: String) {
        card(revision).attachments.distinctBy { it.content }.forEach { ref ->
            val sha = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(original(ref.content)).use { DigestInputStream(it, sha).transferTo(java.io.OutputStream.nullOutputStream()) }
            check(digest(sha.digest()) == ref.content.value) { "工作区附件已变化" }
        }
    }

    /** The host supplies a ticket's verified card version and selected attachment, never an arbitrary blob path. */
    fun <T> inspectOriginal(revision: String, id: AttachmentId, inspect: (File) -> T): T {
        val attachment = card(revision).attachments.single { it.id == id }
        val path = original(attachment.content)
        require(Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && path.toRealPath().startsWith(root.toRealPath())) { "冻结的附件原件缺失" }
        val copy = Files.createTempFile("reduction-frozen-artifact-", ".tmp")
        try {
            val sha = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { input ->
                Files.newOutputStream(copy).use { out -> DigestInputStream(input,sha).copyTo(out) }
            }
            require(digest(sha.digest()) == attachment.content.value) { "成果卡附件与已交付版本不符" }
            return inspect(copy.toFile())
        } finally { Files.deleteIfExists(copy) }
    }

    data class Range(val base64: String, val total: Long, val next: Long?)
    fun readOriginal(revision: String, id: AttachmentId, offset: Long): Range {
        val ref = card(revision).attachments.single { it.id == id }
        val path = original(ref.content)
        val total = Files.size(path)
        require(offset in 0..total)
        java.io.RandomAccessFile(path.toFile(), "r").use { input ->
            input.seek(offset)
            val bytes = ByteArray(minOf(total - offset, 48 * 1024L).toInt())
            input.readFully(bytes)
            val end = offset + bytes.size
            return Range(Base64.getEncoder().encodeToString(bytes), total, end.takeIf { it < total })
        }
    }

    /** Called only from an explicit user publication. Retries preserve subsequent personal edits and deletes. */
    fun publish(revision: String, receipt: String, library: WorkspaceCardStore): CardId {
        val source = card(revision)
        val key = "published-work/" + hash(JSONArray(listOf(receipt, revision)).toString().toByteArray())
        return library.withCardTransaction {
            meta(key)?.let { previous ->
                val id = CardId(previous)
                require(card(id) != null) { "已发布的个人卡片已删除" }
                return@withCardTransaction id
            }
            val replacements = linkedMapOf<String,String>()
            val attached = source.attachments.map { ref ->
                val actual = Files.newInputStream(original(ref.content)).use { putBlob(it) }
                check(actual == ref.content) { "工作区附件摘要不符" }
                val id = AttachmentId.new()
                replacements[ref.id.value] = id.value
                ref.copy(id = id)
            }
            val document = if (replacements.isEmpty()) source.document else {
                // Retain literal prose and filenames. Only rewrite an attachment address in the card document.
                val names = replacements.keys.sortedByDescending { it.length }.joinToString("|", transform = Regex::escape)
                Regex("media:($names)(?![A-Za-z0-9._-])").replace(source.document) { match ->
                    "media:" + replacements.getValue(match.groupValues[1])
                }
            }
            val id = CardId.new()
            put(source.copy(id = id, document = document, attachments = attached, updatedAt = System.currentTimeMillis()))
            setMeta(key, id.value)
            id
        }
    }
}

/** The workspace receives only the version named in the selection and its original files. */
class SelectedPersonalCards(private val library: WorkspaceCardStore) {
    data class Option(val id: CardId, val path: String)
    fun lifecycleRevision(card: Card): String = library.lifecycleRevision(card)
    fun options(): List<Option> = library.cards().map { Option(it.id, listOf(it.folder, it.title).filter(String::isNotEmpty).joinToString("/")) }
    fun freeze(id: CardId, target: FrozenCards): Pair<Card,String> = library.withCardTransaction {
        val selected = requireNotNull(card(id)) { "所选个人卡片不存在" }
        selected to target.freeze(selected, library::openOriginal)
    }
}
