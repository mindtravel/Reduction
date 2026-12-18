package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.Blob
import com.mindtravel.reduction.data.storage.library.CardBatchId
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.MemoId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalMessage
import com.mindtravel.reduction.data.storage.library.PersonalRows
import com.mindtravel.reduction.data.storage.library.PersonalSnapshot
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.storage.library.SuggestionId
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.AttachmentRef
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.AttachmentId
import com.mindtravel.reduction.runtime.api.materials.CardId

import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

/** The wire schema contains only library-owned values. Row order and JSON rendering are not identities. */
object PersonalWire {
    const val PROTOCOL = "personal-library-v3"

    private fun <K, V> records(items: Map<K, Record<V>>, id: (K) -> String, encode: (V) -> JSONArray) =
        JSONArray().apply {
            items.entries.sortedBy { id(it.key) }.forEach { (key, record) ->
                put(JSONArray().put(id(key)).put(if (record is Record.Present) encode(record.value) else JSONObject.NULL))
            }
        }

    private fun <K, V> records(rows: JSONArray, id: (String) -> K, decode: (K, JSONArray) -> V): Map<K, Record<V>> =
        buildMap {
            for (i in 0 until rows.length()) {
                val row = rows.getJSONArray(i)
                require(row.length() == 2)
                val key = id(row.get(0) as String)
                require(key !in this) { "Duplicate record" }
                put(key, if (row.isNull(1)) Record.Deleted else Record.Present(decode(key, row.getJSONArray(1))))
            }
        }

    internal fun attachment(ref: AttachmentRef) =
        JSONArray().put(ref.id.value).put(ref.filename).put(ref.mediaType).put(ref.content.value)

    private fun attachments(rows: JSONArray) = (0 until rows.length()).map {
        val row = rows.getJSONArray(it)
        require(row.length() == 4)
        AttachmentRef(AttachmentId(row.get(0) as String), row.get(1) as String, row.get(2) as String, BlobHash(row.get(3) as String))
    }

    internal fun card(card: Card): JSONArray = PersonalRows.encode(card).put(JSONArray(card.attachments.map(::attachment)))

    internal fun decodeCard(id: CardId, row: JSONArray) =
        checked(row, { PersonalRows.card(id, row, attachments(row.getJSONArray(5))) }, ::card)

    internal fun message(msg: PersonalMessage): JSONArray = PersonalRows.encode(msg).put(JSONArray(msg.attachments.map(::attachment)))

    fun encode(snapshot: PersonalSnapshot): JSONObject {
        snapshot.validate()
        return encodeCatalog(snapshot).put("blobs", JSONObject().apply {
            snapshot.blobs.forEach { (hash, blob) -> put(hash.value, Base64.getEncoder().encodeToString(blob.bytes())) }
        })
    }

    fun encodeCatalog(snapshot: PersonalSnapshot): JSONObject {
        snapshot.validateRecords()
        return JSONObject().put("library", snapshot.libraryId.value)
            .put("cards", records(snapshot.cards, { it.value }, ::card))
            .put("memos", records(snapshot.memos, { it.value }, PersonalRows::encode))
            .put("messages", records(snapshot.messages, { it.value }, ::message))
            .put("suggestions", records(snapshot.suggestions, { it.value }, PersonalRows::encode))
            .put("preferences", PersonalRows.encode(snapshot.preferences))
            .put("sharing", PersonalRows.encode(snapshot.sharingPolicy))
            .put("conflicts", JSONObject().apply {
                snapshot.conflicts.forEach { (id, record) -> put(id, PersonalRows.encode(record)) }
            })
            // Only present once a batch exists, so a library without one keeps the earlier wire shape.
            .apply { if (snapshot.batches.isNotEmpty()) put("batches", records(snapshot.batches, { it.value }, PersonalRows::encode)) }
    }

    internal fun fields(obj: JSONObject, vararg names: String) {
        require(obj.keys().asSequence().toSet() - "batches" == names.toSet()) { "Unexpected personal library fields" }
    }


    // Re-encoding typed rows rejects extra fields and JSON coercions on either host.
    private fun <T> checked(row: JSONArray, decode: () -> T, encode: (T) -> JSONArray): T =
        decode().also { require(digest(row) == digest(encode(it))) { "Invalid typed personal record" } }

    fun decode(obj: JSONObject): PersonalSnapshot {
        fields(obj, "library", "cards", "memos", "messages", "suggestions", "preferences", "sharing", "blobs", "conflicts")
        val blobs = obj.getJSONObject("blobs")
        val catalog = JSONObject().also { out -> obj.keys().asSequence().filter { it != "blobs" }.forEach { out.put(it,obj.get(it)) } }
        return decodeCatalog(catalog).copy(blobs = blobs.keys().asSequence().associate { key ->
            BlobHash(key) to Blob(Base64.getDecoder().decode(blobs.get(key) as String))
        }).also { it.validate() }
    }

    fun decodeCatalog(obj: JSONObject): PersonalSnapshot {
        fields(obj, "library", "cards", "memos", "messages", "suggestions", "preferences", "sharing", "conflicts")
        val conflicts = obj.getJSONObject("conflicts")
        val prefs = obj.getJSONArray("preferences")
        val policy = obj.getJSONArray("sharing")
        return PersonalSnapshot(
            libraryId = LibraryId(obj.get("library") as String),
            cards = records(obj.getJSONArray("cards"), ::CardId, ::decodeCard),
            memos = records(obj.getJSONArray("memos"), ::MemoId) { id, row ->
                checked(row, { PersonalRows.memo(id, row) }, PersonalRows::encode)
            },
            messages = records(obj.getJSONArray("messages"), ::MessageId) { id, row ->
                checked(row, { PersonalRows.message(id, row, attachments(row.getJSONArray(4))) }, ::message)
            },
            suggestions = records(obj.getJSONArray("suggestions"), ::SuggestionId) { id, row ->
                checked(row, { PersonalRows.suggestion(id, row) }, PersonalRows::encode)
            },
            preferences = checked(prefs, { PersonalRows.preferences(prefs) }, PersonalRows::encode),
            sharingPolicy = checked(policy, { PersonalRows.policy(policy) }, PersonalRows::encode),
            conflicts = conflicts.keys().asSequence().associateWith { id ->
                val row = conflicts.getJSONArray(id)
                checked(row, { PersonalRows.conflict(id, row) }, PersonalRows::encode)
            },
            batches = obj.optJSONArray("batches")?.let { rows ->
                records(rows, ::CardBatchId) { id, row -> checked(row, { PersonalRows.batch(id, row) }, PersonalRows::encode) }
            }.orEmpty()
        ).also { it.validateRecords() }
    }

    /** One value for everything a commit would carry, so two sides can tell they already agree. */
    internal fun state(snapshot: JSONObject, models: JSONObject?): String {
        // Object keys carry no order of their own, so they are written sorted.
        fun ordered(value: Any?): Any? = when (value) {
            is JSONObject -> JSONArray(value.keys().asSequence().sorted().flatMap { listOf(it, ordered(value.get(it))) }.toList())
            is JSONArray -> JSONArray((0 until value.length()).map { ordered(value.get(it)) })
            else -> value
        }
        return BlobHash.of(JSONArray(listOf(ordered(snapshot), ordered(models ?: JSONObject.NULL))).toString().toByteArray(Charsets.UTF_8)).value
    }

    internal fun digest(value: Any?): String = com.mindtravel.reduction.runtime.api.CanonicalJson.typedDigest(value)
}
