package com.mindtravel.reduction.data.storage.library

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId

import java.util.UUID

private fun newId(): String = UUID.randomUUID().toString()

@JvmInline value class LibraryId(val value: String) {
    init { com.mindtravel.reduction.runtime.api.materials.validatePersonalId(value) }
    companion object { fun new() = LibraryId(newId()) }
}
@JvmInline value class MemoId(val value: String) {
    init { com.mindtravel.reduction.runtime.api.materials.validatePersonalId(value) }
    companion object { fun new() = MemoId(newId()) }
}
@JvmInline value class MessageId(val value: String) {
    init { com.mindtravel.reduction.runtime.api.materials.validatePersonalId(value) }
    companion object { fun new() = MessageId(newId()) }
}
@JvmInline value class SuggestionId(val value: String) {
    init { com.mindtravel.reduction.runtime.api.materials.validatePersonalId(value) }
    companion object { fun new() = SuggestionId(newId()) }
}
@JvmInline value class CardBatchId(val value: String) {
    init { com.mindtravel.reduction.runtime.api.materials.validatePersonalId(value) }
}
/** Snapshot contents cannot be changed by mutating the input or returned byte array. */
class Blob(bytes: ByteArray) {
    private val content = bytes.copyOf()
    val hash: BlobHash by lazy { BlobHash.of(content) }
    fun bytes(): ByteArray = content.copyOf()
    fun open() = content.inputStream()
    override fun equals(other: Any?): Boolean = other is Blob && content.contentEquals(other.content)
    override fun hashCode(): Int = content.contentHashCode()
}

data class PersonalMemo(val id: MemoId, val text: String, val due: String? = null, val part: String? = null,
                        val done: Boolean = false, val createdAt: Long = 0, val doneAt: Long = 0, val updatedAt: Long = 0,
                        val repeat: String? = null)

data class PersonalMessage(val id: MessageId, val role: String, val content: String, val at: Long,
                           val attachments: List<AttachmentRef> = emptyList(),
                           val pointerContext: String? = null) {
    init {
        require(role in setOf("user", "assistant"))
        require(attachments.map { it.id }.distinct().size == attachments.size)
        require(pointerContext == null || pointerContext.length <= 20_000)
    }
}

data class CardSuggestion(val id: SuggestionId, val cardId: CardId, val quote: String, val before: String,
                          val after: String, val note: String, val resolved: Boolean, val updated: Long)

/**
 * One card in a change batch: the version before the batch (null when the batch created the card)
 * and the revision the batch left behind (empty when the batch deleted it).
 */
data class CardBatchEntry(val cardId: CardId, val before: Card?, val afterRevision: String, val undone: Boolean = false) {
    init { require(before == null || before.id == cardId) }
}

/** Card changes made by one piece of work, undone together. [source] is the card change source as JSON text. */
data class CardBatch(val id: CardBatchId, val source: String, val at: Long, val entries: List<CardBatchEntry>) {
    init { require(entries.map { it.cardId }.distinct().size == entries.size) }
}

data class PersonalPreferences(val language: String? = null, val skin: String? = null,
                               val portable: Map<String, String> = emptyMap()) {
    init {
        require(language == null || language == "zh" || language == "en")
        require(skin == null || Regex("[a-z][a-z0-9_-]{0,39}").matches(skin))
        for ((key, value) in portable) {
            require(when {
                key == "assistant.name" || key == "wake.phrase" -> true
                key == "voice.id" -> value in setOf("stella","tide","android-system")
                key == "voice.autoSpeak" -> value == "true" || value == "false"
                key in roleKeys -> pluginId.matches(value)
                key in providerKeys -> value.isEmpty() || pluginId.matches(value)
                modelName.matches(key) -> true
                key == "prompt.library" -> { com.mindtravel.reduction.runtime.api.prompt.PromptLibrary.fromPortable(value); true }
                key.startsWith("package.") -> {
                    val id = key.removePrefix("package.")
                    require(id.matches(Regex("ext-[a-z][a-z0-9-]{0,40}")) && value.toByteArray().size <= 48 * 1024)
                    val manifest = org.json.JSONObject(value)
                    manifest.keys().asSequence().toSet() == setOf("apiVersion","id","version","kind","name","description","provider") &&
                        manifest.getString("id") == id && manifest.get("version") is Int && manifest.getInt("version") > 0
                }
                else -> false
            }) { "未知或无效的可同步偏好：$key" }
        }
    }

    private companion object {
        val pluginId = Regex("[a-z][a-z0-9-]{0,95}")
        // The phone still writes the pre-migration keys, so this shared value object accepts both
        // spellings. Desktop reads and writes only the new names after the library opening migration.
        val roleKeys = setOf(
            "model.assistant.profile", "model.orchestrator.profile", "model.worker.profile",
            "model.chief.profile", "model.staff.profile")
        val providerKeys = setOf("provider.public-card","provider.gaze","provider.computer-use","provider.harness","provider.microphone","provider.reminder")
        val modelName = Regex("model\\.(assistant|orchestrator|worker|chief|staff)\\.name\\.[a-z][a-z0-9-]{0,95}")
    }
}

data class SharingPolicy(val privateRoots: Set<String> = setOf("个人", "实验室"),
                         val annotatedRoots: Set<String> = setOf("Reduction"),
                         val publicRoots: Set<String> = setOf("资料", "个人知识库", "模板"),
                         val publicCards: Set<CardId> = emptySet(), val privateCards: Set<CardId> = emptySet())

sealed interface Record<out T> {
    data class Present<T>(val value: T) : Record<T>
    data object Deleted : Record<Nothing>
}

data class PersonalConflict(val id: String, val kind: String, val entityId: String, val copyId: String?,
                            val deletedByPeer: Boolean)

data class PersonalSnapshot(
    val libraryId: LibraryId,
    val cards: Map<CardId, Record<Card>> = emptyMap(),
    val memos: Map<MemoId, Record<PersonalMemo>> = emptyMap(),
    val messages: Map<MessageId, Record<PersonalMessage>> = emptyMap(),
    val suggestions: Map<SuggestionId, Record<CardSuggestion>> = emptyMap(),
    val preferences: PersonalPreferences = PersonalPreferences(),
    val sharingPolicy: SharingPolicy = SharingPolicy(),
    val blobs: Map<BlobHash, Blob> = emptyMap(),
    val conflicts: Map<String, PersonalConflict> = emptyMap(),
    val batches: Map<CardBatchId, Record<CardBatch>> = emptyMap()
) {
    fun referencedBlobs(): Set<BlobHash> = buildSet {
        cards.values.forEach { if (it is Record.Present) it.value.attachments.forEach { ref -> add(ref.content) } }
        messages.values.forEach { if (it is Record.Present) it.value.attachments.forEach { ref -> add(ref.content) } }
    }

    fun validate() {
        require(blobs.keys == referencedBlobs()) { "The snapshot must include exactly its referenced originals" }
        require(blobs.all { (hash, blob) -> hash == blob.hash }) { "An original does not match its digest" }
        validateRecords()
    }

    internal fun validateRecords() {
        require(cards.all { (id, record) -> record !is Record.Present || id == record.value.id })
        require(memos.all { (id, record) -> record !is Record.Present || id == record.value.id })
        require(messages.all { (id, record) -> record !is Record.Present || id == record.value.id })
        require(suggestions.all { (id, record) -> record !is Record.Present || id == record.value.id })
        require(batches.all { (id, record) -> record !is Record.Present || id == record.value.id })
        require(conflicts.all { (id, conflict) -> id == conflict.id })
        val contents = mutableMapOf<AttachmentId, BlobHash>()
        fun checkRefs(refs: List<AttachmentRef>) = refs.forEach { ref ->
            val previous = contents.put(ref.id, ref.content)
            require(previous == null || previous == ref.content) { "One attachment ID references different originals" }
        }
        cards.values.forEach { if (it is Record.Present) checkRefs(it.value.attachments) }
        messages.values.forEach { if (it is Record.Present) checkRefs(it.value.attachments) }
    }
}
