package com.mindtravel.reduction.data.storage.library

import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.CardId

import org.json.JSONArray
import org.json.JSONObject

/** SQLite row format. Attachment ownership and bytes are stored in separate tables. */
internal object PersonalRows {
    private fun array(vararg values: Any?) = JSONArray().apply { values.forEach { put(it ?: JSONObject.NULL) } }
    private fun JSONArray.optionalString(i: Int): String? = if (isNull(i)) null else getString(i)
    private fun strings(values: Collection<String>) = JSONArray(values.sorted())
    private fun JSONArray.strings(i: Int): Set<String> {
        val values = getJSONArray(i)
        return (0 until values.length()).mapTo(linkedSetOf(), values::getString)
    }

    fun encode(row: Card) = array(row.title, row.folder, row.document, row.purpose, row.updatedAt)
    fun card(id: CardId, row: JSONArray, attachments: List<AttachmentRef>) =
        Card(id, row.getString(0), row.getString(1), row.getString(2), row.getString(3), attachments, row.getLong(4))

    fun cardContents(row: Card) = array(row.document, row.purpose)
    fun card(id: CardId, name: List<String>, row: JSONArray, attachments: List<AttachmentRef>) =
        Card(id, name[0], name[1], row.getString(0), row.getString(1), attachments, name[2].toLong())

    // The repeat rule is an optional trailing field: an old seven-field row reads as null and
    // re-encodes unchanged, so rows written before the rule existed stay valid.
    fun encode(row: PersonalMemo) = array(row.text, row.due, row.part, row.done, row.createdAt, row.doneAt, row.updatedAt)
        .apply { row.repeat?.let { put(it) } }
    fun memo(id: MemoId, row: JSONArray) = PersonalMemo(id, row.getString(0), row.optionalString(1),
        row.optionalString(2), row.getBoolean(3), row.getLong(4), row.getLong(5), row.getLong(6),
        if (row.length() > 7) row.optionalString(7) else null)

    fun encode(row: PersonalMessage) = array(row.role, row.content, row.at, row.pointerContext)
    fun message(id: MessageId, row: JSONArray, attachments: List<AttachmentRef>) =
        // A message saved before the pointer context existed has three fields.
        PersonalMessage(id, row.getString(0), row.getString(1), row.getLong(2), attachments,
            if (row.length() > 3) row.optionalString(3) else null)

    fun encode(row: CardSuggestion) = array(row.cardId.value, row.quote, row.before, row.after, row.note, row.resolved, row.updated)
    fun suggestion(id: SuggestionId, row: JSONArray) = CardSuggestion(id, CardId(row.getString(0)), row.getString(1),
        row.getString(2), row.getString(3), row.getString(4), row.getBoolean(5), row.getLong(6))

    // A batch keeps whole earlier card versions, in the same row shape the sync wire uses for cards.
    fun encode(row: CardBatch) = array(row.source, row.at, JSONArray(row.entries.map { entry ->
        array(entry.cardId.value, entry.before?.let(com.mindtravel.reduction.data.sync.PersonalWire::card), entry.afterRevision, entry.undone)
    }))
    fun batch(id: CardBatchId, row: JSONArray): CardBatch {
        require(row.length() == 3)
        val entries = row.getJSONArray(2)
        return CardBatch(id, row.getString(0), row.getLong(1), (0 until entries.length()).map { i ->
            val entry = entries.getJSONArray(i)
            require(entry.length() == 4)
            val cardId = CardId(entry.getString(0))
            CardBatchEntry(cardId, if (entry.isNull(1)) null else com.mindtravel.reduction.data.sync.PersonalWire.decodeCard(cardId, entry.getJSONArray(1)),
                entry.getString(2), entry.getBoolean(3))
        })
    }

    fun encode(row: PersonalPreferences) = array(row.language, row.skin).apply {
        if (row.portable.isNotEmpty()) put(JSONArray(row.portable.toSortedMap().map { (key, value) -> array(key,value) }))
    }
    fun preferences(row: JSONArray): PersonalPreferences {
        require(row.length() in 2..3)
        val values = if (row.length() == 2) emptyMap() else row.getJSONArray(2).let { entries ->
            buildMap {
                for (index in 0 until entries.length()) {
                    val pair = entries.getJSONArray(index)
                    require(pair.length() == 2 && put(pair.get(0) as String,pair.get(1) as String) == null)
                }
            }
        }
        return PersonalPreferences(row.optionalString(0), row.optionalString(1), values)
    }
    fun encode(row: SharingPolicy) = array(strings(row.privateRoots), strings(row.annotatedRoots), strings(row.publicRoots),
        strings(row.publicCards.map { it.value }), strings(row.privateCards.map { it.value }))
    fun policy(row: JSONArray) = SharingPolicy(row.strings(0), row.strings(1), row.strings(2),
        row.strings(3).mapTo(linkedSetOf(), ::CardId), row.strings(4).mapTo(linkedSetOf(), ::CardId))

    fun encode(row: PersonalConflict) = array(row.kind, row.entityId, row.copyId, row.deletedByPeer)
    fun conflict(id: String, row: JSONArray) =
        PersonalConflict(id, row.getString(0), row.getString(1), row.optionalString(2), row.getBoolean(3))
}
