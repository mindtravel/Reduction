package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.CardBatch
import com.mindtravel.reduction.data.storage.library.MemoId
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalConflict
import com.mindtravel.reduction.data.storage.library.PersonalPreferences
import com.mindtravel.reduction.data.storage.library.PersonalRows
import com.mindtravel.reduction.data.storage.library.PersonalSnapshot
import com.mindtravel.reduction.data.storage.library.Record
import com.mindtravel.reduction.data.storage.library.SharingPolicy
import com.mindtravel.reduction.data.storage.library.SuggestionId
import com.mindtravel.reduction.runtime.api.materials.Card
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.runtime.api.materials.CardId

import com.mindtravel.reduction.runtime.api.prompt.PromptLibrary
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** Per-entity content digests from the last confirmed exchange. A missing row never means deletion. */
class PersonalBaseline internal constructor(internal val hashes: Map<String, String>) {
    fun encode() = JSONObject(hashes)

    /** One value for the whole baseline; key order carries no meaning. */
    internal fun digest(): String =
        PersonalWire.digest(JSONArray(hashes.toSortedMap().flatMap { (key, value) -> listOf(key, value) }))

    /**
     * The baseline of `this` image after [delta]'s records replace their counterparts. The small parts
     * (language, skin, portable preferences, sharing) always travel whole, so they replace all old values.
     * Equals [from] of the full image whenever [delta] holds every record whose digest changed.
     */
    internal fun overlay(delta: PersonalSnapshot): PersonalBaseline {
        val next = hashes.filterKeys { key ->
            key != "language" && key != "skin" && !key.startsWith("pref/") && !key.startsWith("sharing/")
        }.toMutableMap()
        val whole = from(delta)
        for ((id, r) in delta.cards) if (r !is Record.Present) {
            next.remove("card-content/" + id.value)
            next.remove("card-files/" + id.value)
        }
        next.putAll(whole.hashes)
        return PersonalBaseline(next)
    }

    override fun equals(other: Any?) = other is PersonalBaseline && other.hashes == hashes
    override fun hashCode() = hashes.hashCode()
    override fun toString() = "PersonalBaseline(${hashes.size} digests)"

    companion object {
        fun decode(json: JSONObject) = PersonalBaseline(json.keys().asSequence().associateWith {
            BlobHash(json.get(it) as String).value
        })

        fun from(snapshot: PersonalSnapshot): PersonalBaseline {
            val hashes = mutableMapOf<String, String>()
            fun <K,V> collect(kind: String, rows: Map<K,Record<V>>, key: (K) -> String, encode: (V) -> JSONArray) {
                rows.forEach { (id, r) -> hashes["$kind/" + key(id)] = fingerprint(r, encode) }
            }
            collect("card", snapshot.cards, { it.value }, PersonalWire::card)
            collect("memo", snapshot.memos, { it.value }, PersonalRows::encode)
            collect("message", snapshot.messages, { it.value }, PersonalWire::message)
            collect("suggestion", snapshot.suggestions, { it.value }, PersonalRows::encode)
            collect("batch", snapshot.batches, { it.value }, PersonalRows::encode)
            for ((id, r) in snapshot.cards) if (r is Record.Present) {
                hashes["card-content/" + id.value] = cardContent(r.value)
                hashes["card-files/" + id.value] = cardFiles(r.value)
            }
            hashes["language"] = PersonalWire.digest(snapshot.preferences.language)
            hashes["skin"] = PersonalWire.digest(snapshot.preferences.skin)
            for ((key, value) in snapshot.preferences.portable) hashes["pref/$key"] = PersonalWire.digest(value)
            for ((group, members) in policyGroups(snapshot.sharingPolicy)) {
                members.forEach { hashes["sharing/$group/$it"] = PRESENT }
            }
            return PersonalBaseline(hashes)
        }
    }
}

/** Records of [snapshot] whose digest differs from [base]; the small parts are always carried whole. */
internal fun changedSince(snapshot: PersonalSnapshot, base: PersonalBaseline): PersonalSnapshot {
    fun <K, V> changed(kind: String, rows: Map<K, Record<V>>, key: (K) -> String, encode: (V) -> JSONArray) =
        rows.filter { (id, r) -> base.hashes["$kind/" + key(id)] != fingerprint(r, encode) }
    return snapshot.copy(
        cards = changed("card", snapshot.cards, { it.value }, PersonalWire::card),
        memos = changed("memo", snapshot.memos, { it.value }, PersonalRows::encode),
        messages = changed("message", snapshot.messages, { it.value }, PersonalWire::message),
        suggestions = changed("suggestion", snapshot.suggestions, { it.value }, PersonalRows::encode),
        batches = changed("batch", snapshot.batches, { it.value }, PersonalRows::encode),
        blobs = emptyMap()
    )
}

/** [base] with [delta]'s records laid over it. Preferences, sharing and conflicts come from [delta]. */
internal fun overlay(base: PersonalSnapshot, delta: PersonalSnapshot) = base.copy(
    cards = base.cards + delta.cards, memos = base.memos + delta.memos,
    messages = base.messages + delta.messages, suggestions = base.suggestions + delta.suggestions,
    batches = base.batches + delta.batches,
    preferences = delta.preferences, sharingPolicy = delta.sharingPolicy, conflicts = delta.conflicts, blobs = emptyMap()
)

/** Every record key a baseline names, as `kind/id`, for the record kinds that travel as rows. */
internal fun PersonalBaseline.recordKeys(): Set<String> =
    hashes.keys.filterTo(mutableSetOf()) { it.substringBefore('/') in setOf("card", "memo", "message", "suggestion", "batch") }

internal fun PersonalSnapshot.recordKeys(): Set<String> = buildSet {
    cards.keys.forEach { add("card/" + it.value) }
    memos.keys.forEach { add("memo/" + it.value) }
    messages.keys.forEach { add("message/" + it.value) }
    suggestions.keys.forEach { add("suggestion/" + it.value) }
    batches.keys.forEach { add("batch/" + it.value) }
}

private val PRESENT = PersonalWire.digest(true)
private val DELETED = PersonalWire.digest(null)
private fun <V> fingerprint(record: Record<V>, encode: (V) -> JSONArray) =
    if (record is Record.Present) PersonalWire.digest(encode(record.value)) else DELETED

private fun cardContent(c: Card) = PersonalWire.digest(JSONArray(listOf(c.title, c.folder, c.document, c.purpose)))
private fun cardFiles(c: Card) = PersonalWire.digest(JSONArray(c.attachments.map(PersonalWire::attachment)))
private fun stableId(vararg parts: String) =
    UUID.nameUUIDFromBytes(PersonalWire.digest(JSONArray(parts.toList())).toByteArray(Charsets.US_ASCII)).toString()

private fun mergePromptVersions(desktop: String?, phone: String?): String? {
    if (desktop == phone || phone == null) return desktop
    val official = desktop?.let(PromptLibrary::fromPortable) ?: PromptLibrary()
    return official.mergeVersions(PromptLibrary.fromPortable(phone), useOtherSelection = false).portableText()
}
private fun policyGroups(policy: SharingPolicy) = mapOf(
    "privateRoots" to policy.privateRoots, "annotatedRoots" to policy.annotatedRoots, "publicRoots" to policy.publicRoots,
    "publicCards" to policy.publicCards.map { it.value }.toSet(), "privateCards" to policy.privateCards.map { it.value }.toSet()
)

/** Desktop stays the primary version on an overlap. The other edit remains a stable, addressable record. */
object PersonalMerge {
    fun merge(
        base: PersonalBaseline,
        primary: PersonalSnapshot,
        other: PersonalSnapshot,
        otherIsPromptAuthority: Boolean = false
    ): PersonalSnapshot {
        val result = mergeCatalog(base, primary, other, otherIsPromptAuthority)
        val originals = primary.blobs + other.blobs
        return result.copy(blobs = result.referencedBlobs().associateWith(originals::getValue)).also { it.validate() }
    }

    internal fun mergeCatalog(
        base: PersonalBaseline,
        primary: PersonalSnapshot,
        other: PersonalSnapshot,
        otherIsPromptAuthority: Boolean = false
    ): PersonalSnapshot {
        require(primary.libraryId == other.libraryId) { "Different personal libraries" }
        val conflicts = (other.conflicts + primary.conflicts).toMutableMap()
        val inheritedPrivate = mutableSetOf<CardId>()

        fun <K,V> mergeRows(
            kind: String, left: Map<K,Record<V>>, right: Map<K,Record<V>>, key: (K) -> String, makeKey: (String) -> K,
            encode: (V) -> JSONArray, copy: (V, K) -> V, combine: (V,V) -> V? = { _,_ -> null }
        ): Map<K,Record<V>> {
            val result = mutableMapOf<K,Record<V>>()
            val copies = mutableMapOf<K,Record<V>>()
            for (id in left.keys + right.keys) {
                val a = left[id]
                val b = right[id]
                if (a == null || b == null || a == b) {
                    result[id] = a ?: requireNotNull(b)
                    continue
                }
                val originalId = key(id)
                val old = base.hashes["$kind/$originalId"]
                val aHash = fingerprint(a, encode)
                val bHash = fingerprint(b, encode)
                if (aHash == old || bHash == old) {
                    result[id] = if (aHash == old) b else a
                    continue
                }
                if (a is Record.Present && b is Record.Present) {
                    val combined = combine(a.value, b.value)
                    if (combined != null) {
                        result[id] = Record.Present(combined)
                        continue
                    }
                }
                val deletion = a == Record.Deleted || b == Record.Deleted
                val conflictId = stableId(primary.libraryId.value, kind, originalId, if (deletion) "delete" else "edit",
                    if (deletion) DELETED else bHash)
                val copyId = if (deletion) null else stableId(conflictId, "copy")
                result[id] = if (a == Record.Deleted) b else a
                if (copyId != null && b is Record.Present) {
                    // An existing edited or explicitly deleted copy is authoritative on a retry.
                    val k = makeKey(copyId)
                    if (k !in left && k !in right) copies[k] = Record.Present(copy(b.value, k))
                    if (kind == "card" && CardId(originalId) in (primary.sharingPolicy.privateCards + other.sharingPolicy.privateCards))
                        inheritedPrivate += CardId(copyId)
                }
                conflicts[conflictId] = PersonalConflict(conflictId, kind, originalId, copyId, deletion)
            }
            return result + copies
        }
        val cards = mergeRows("card", primary.cards, other.cards, { it.value }, ::CardId, PersonalWire::card,
            { card, id -> card.copy(id = id) }) { a, b ->
            // Metadata/content and the mounted originals have independent user entry points.
            val content = when {
                cardContent(a) == cardContent(b) || cardContent(b) == base.hashes["card-content/" + a.id.value] -> a
                cardContent(a) == base.hashes["card-content/" + a.id.value] -> b
                else -> null
            }
            val files = when {
                a.attachments == b.attachments || cardFiles(b) == base.hashes["card-files/" + a.id.value] -> a.attachments
                cardFiles(a) == base.hashes["card-files/" + a.id.value] -> b.attachments
                else -> null
            }
            if (content == null || files == null) null else content.copy(attachments = files, updatedAt = maxOf(a.updatedAt, b.updatedAt))
        }
        val memos = mergeRows("memo", primary.memos, other.memos, { it.value }, ::MemoId, PersonalRows::encode,
            { memo, id -> memo.copy(id = id) })
        val messages = mergeRows("message", primary.messages, other.messages, { it.value }, ::MessageId, PersonalWire::message,
            { message, id -> message.copy(id = id) })
        val suggestions = mergeRows("suggestion", primary.suggestions, other.suggestions, { it.value }, ::SuggestionId,
            PersonalRows::encode, { suggestion, id -> suggestion.copy(id = id) })
        // Batches never conflict: a pruned batch stays deleted, and two versions of one batch merge
        // entry by entry (the primary's entry, undone if either side undid it).
        val batches = (primary.batches.keys + other.batches.keys).associateWith { id ->
            val a = primary.batches[id]
            val b = other.batches[id]
            when {
                a == null -> requireNotNull(b)
                b == null || a == b -> a
                a !is Record.Present || b !is Record.Present -> Record.Deleted
                else -> Record.Present(mergeBatch(a.value, b.value))
            }
        }
        fun preference(field: String, a: String?, b: String?): String? {
            val old = base.hashes[field] ?: PersonalWire.digest(null)
            return if (PersonalWire.digest(a) == old) b else a
        }
        val localPolicy = policyGroups(primary.sharingPolicy)
        val remotePolicy = policyGroups(other.sharingPolicy)
        fun members(group: String): Set<String> {
            val a = localPolicy.getValue(group)
            val b = remotePolicy.getValue(group)
            return (a + b).filterTo(mutableSetOf()) { member ->
                val old = base.hashes["sharing/$group/$member"] == PRESENT
                if ((member in a) == old) member in b else member in a
            }
        }
        val policy = SharingPolicy(members("privateRoots"), members("annotatedRoots"), members("publicRoots"),
            members("publicCards").map(::CardId).toSet(), members("privateCards").map(::CardId).toSet() + inheritedPrivate)
        val a = primary.preferences.portable
        val b = other.preferences.portable
        val portable = (a.keys + b.keys).mapNotNull { key ->
            val left = a[key]
            val right = b[key]
            val value = if (key == "prompt.library") {
                if (otherIsPromptAuthority) mergePromptVersions(right, left) else mergePromptVersions(left, right)
            } else if (key.startsWith("package.") && left != null && right != null && left != right) {
                if (JSONObject(right).getInt("version") > JSONObject(left).getInt("version")) right else left
            } else preference("pref/$key", left, right)
            value?.let { key to it }
        }.toMap()
        val result = PersonalSnapshot(primary.libraryId, cards, memos, messages, suggestions,
            PersonalPreferences(preference("language",primary.preferences.language,other.preferences.language),
                preference("skin",primary.preferences.skin,other.preferences.skin), portable), policy, conflicts = conflicts,
            batches = batches)
        return result.also { it.validateRecords() }
    }
}

private fun mergeBatch(a: CardBatch, b: CardBatch): CardBatch {
    val theirs = b.entries.associateBy { it.cardId }
    val entries = a.entries.map { mine ->
        val other = theirs[mine.cardId]
        if (other != null && other.undone && other.before == mine.before && other.afterRevision == mine.afterRevision)
            mine.copy(undone = true) else mine
    } + b.entries.filter { entry -> a.entries.none { it.cardId == entry.cardId } }
    return a.copy(at = minOf(a.at, b.at), entries = entries)
}
