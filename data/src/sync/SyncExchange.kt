package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.ModelSettingsException
import com.mindtravel.reduction.data.storage.library.ModelSettingsState
import com.mindtravel.reduction.data.storage.library.PersonalConflict
import com.mindtravel.reduction.data.storage.library.PersonalSnapshot
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import org.json.JSONObject

/** Pairing data, sequence numbers and content baselines live in the local transaction, outside the snapshot. */
class PersonalExchange internal constructor(private val store: PersonalStore) {
    class Pending internal constructor(
        val request: JSONObject, internal val sent: PersonalSnapshot, internal val localLibrary: LibraryId,
        internal val peer: String, internal val sequence: Long, internal val models: ModelSettingsState?,
        internal val deltaReady: Boolean = false
    ) {
        override fun toString() = "Pending(personal exchange; credentials redacted)"
    }
    data class Result(val payload: JSONObject, val changed: Boolean, val conflicts: List<PersonalConflict>,
                      val cards: List<String> = emptyList(), val traffic: Traffic? = null) {
        override fun toString() = "Result(changed=$changed; payload redacted)"
    }
    data class Applied(val changed: Boolean, val more: Boolean, val conflicts: List<PersonalConflict>,
                       val cards: List<String> = emptyList(), val traffic: Traffic? = null)

    /**
     * Diagnostic counts for one catalog commit. [mode] is `full`, `delta` or `fallback:<reason>`.
     * Only counts are kept, never record content.
     */
    data class Traffic(val mode: String, val sentRecords: Int, val receivedRecords: Int) {
        override fun toString() = "Personal sync $mode: records sent=$sentRecords received=$receivedRecords"
    }

    fun begin(desktop: LibraryId, pinnedDesktop: String, phone: String): Pending = store.transaction {
        require(pinnedDesktop.isNotBlank())
        BlobHash(phone)
        val localLibrary = libraryId
        val paired = meta("sync.desktop")
        require(paired == null || (paired == pinnedDesktop && localLibrary == desktop)) { "配对电脑或个人库已变化" }
        val sequence = Math.addExact(meta("sync.sent")?.toLong() ?: 0L, 1L)
        setMeta("sync.sent", sequence.toString())
        val sent = catalog().copy(libraryId = desktop)
        val baseline = meta("sync.baseline")?.let(::JSONObject)
            ?: PersonalBaseline.from(PersonalSnapshot(desktop)).encode()
        val request = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("peer", phone)
            .put("sequence", sequence).put("ack", meta("sync.ack")?.toLong() ?: 0L)
            .put("base", baseline).put("snapshot", PersonalWire.encodeCatalog(sent))
        val models = modelSettings.forSync()
        if (models != null) {
            request.put("modelSettings", models.encode())
                .put("modelBase", meta(ModelSettingsSync.BASELINE)?.let(::JSONObject) ?: JSONObject())
        }
        Pending(request, sent, localLibrary, pinnedDesktop, sequence, models,
            deltaReady = meta("sync.baseline") != null && meta(FULL_NEXT) == null)
    }

    /**
     * The same commit as [Pending.request], carrying only the records whose digest differs from the claimed
     * baseline. The desktop checks both digests and answers `full` whenever it cannot reproduce [Pending.sent].
     */
    internal fun deltaRequest(pending: Pending): JSONObject {
        val base = PersonalBaseline.decode(pending.request.getJSONObject("base"))
        val delta = changedSince(pending.sent, base)
        val request = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("peer", pending.request.get("peer"))
            .put("sequence", pending.sequence).put("ack", pending.request.getLong("ack"))
            .put("baseDigest", base.digest()).put("sentDigest", PersonalBaseline.from(pending.sent).digest())
            .put("delta", PersonalWire.encodeCatalog(delta))
        if (pending.request.has("modelSettings")) {
            request.put("modelSettings", pending.request.get("modelSettings")).put("modelBase", pending.request.get("modelBase"))
        }
        return request
    }

    /** Records a delta commit carries; for the diagnostic counts only. */
    internal fun deltaRecords(request: JSONObject) = PersonalWire.decodeCatalog(request.getJSONObject("delta")).recordKeys().size

    /**
     * Rebuilds the full reply [finish] expects from a delta reply: the sent image with the desktop's changed
     * records laid over it must hash to the desktop's state. A mismatch fails this round and makes the next
     * commit full; the desktop then holds a newer receipt than this phone's ack, so it merges from the last phone image.
     */
    internal fun expandDelta(pending: Pending, reply: JSONObject): JSONObject {
        PersonalWire.fields(reply, *if (pending.models != null)
            arrayOf("protocol", "peer", "sequence", "delta", "state", "modelSettings")
            else arrayOf("protocol", "peer", "sequence", "delta", "state"))
        require(reply.get("protocol") == PersonalWire.PROTOCOL && reply.get("peer") == pending.request.get("peer")
            && reply.getLong("sequence") == pending.sequence) { "个人库回执与请求不匹配" }
        val delta = PersonalWire.decodeCatalog(reply.getJSONObject("delta"))
        require(delta.libraryId == pending.sent.libraryId)
        val snapshot = PersonalWire.encodeCatalog(overlay(pending.sent, delta))
        val models = if (pending.models != null) reply.getJSONObject("modelSettings") else null
        if (PersonalWire.state(snapshot, models) != reply.get("state")) {
            store.transaction { setMeta(FULL_NEXT, pending.sequence.toString()) }
            throw IllegalStateException("个人库差量回执与电脑状态不一致")
        }
        val full = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("peer", pending.request.get("peer"))
            .put("sequence", pending.sequence).put("snapshot", snapshot)
        models?.let { full.put("modelSettings", it) }
        return full
    }

    fun accept(request: JSONObject): Result {
        val sharesModels = request.has("modelSettings")
        PersonalWire.fields(request, *if (sharesModels)
            arrayOf("protocol", "peer", "sequence", "ack", "base", "snapshot", "modelSettings", "modelBase")
            else arrayOf("protocol", "peer", "sequence", "ack", "base", "snapshot"))
        require(request.get("protocol") == PersonalWire.PROTOCOL) { "请升级两端 Reduction" }
        val peer = BlobHash(request.get("peer") as String).value
        val sequence = request.getLong("sequence")
        val ack = request.getLong("ack")
        require(ack >= 0 && sequence > ack)
        val incoming = PersonalWire.decodeCatalog(request.getJSONObject("snapshot"))
        val claimed = PersonalBaseline.decode(request.getJSONObject("base"))
        return store.transaction {
            val previous = meta("sync.received")?.toLong() ?: 0L
            // A lost response leaves the client at the old baseline. The last phone image that
            // actually reached this desktop is then the common ancestor for its next changes.
            val base = if (previous > ack && sequence > previous)
                PersonalBaseline.decode(JSONObject(checkNotNull(meta("sync.lastPhone")))) else claimed
            val merged = commit(request, peer, sequence, ack, incoming, incoming.referencedBlobs(), base, PersonalBaseline.from(incoming))
            val payload = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("peer", peer)
                .put("sequence", sequence).put("snapshot", PersonalWire.encodeCatalog(merged.catalog))
            merged.models?.let { payload.put("modelSettings", it.encode()) }
            merged.result(payload, Traffic("full", merged.catalog.recordKeys().size, incoming.recordKeys().size))
        }
    }

    /** A delta commit that was accepted, or the reason the phone must send its full image instead. */
    internal class DeltaAccepted(val result: Result, val catalog: PersonalSnapshot?)

    /**
     * Accepts a commit carrying only changed records. It merges exactly what [accept] would merge for the
     * phone's full image: every record the phone left at the agreed digest makes the three-way merge keep the
     * desktop's current value, so that value stands in for the phone's. Any mismatch answers `full` and changes nothing.
     */
    /** [install] makes the delta's originals available and returns every original the phone's whole image references. */
    internal fun acceptDelta(request: JSONObject, install: PersonalTransaction.(PersonalSnapshot) -> Set<BlobHash>): DeltaAccepted {
        val sharesModels = request.has("modelSettings")
        PersonalWire.fields(request, *if (sharesModels)
            arrayOf("protocol", "peer", "sequence", "ack", "baseDigest", "sentDigest", "delta", "modelSettings", "modelBase")
            else arrayOf("protocol", "peer", "sequence", "ack", "baseDigest", "sentDigest", "delta"))
        require(request.get("protocol") == PersonalWire.PROTOCOL) { "请升级两端 Reduction" }
        val peer = BlobHash(request.get("peer") as String).value
        val sequence = request.getLong("sequence")
        val ack = request.getLong("ack")
        require(ack >= 0 && sequence > ack)
        val baseDigest = request.get("baseDigest") as String
        val sentDigest = request.get("sentDigest") as String
        val delta = PersonalWire.decodeCatalog(request.getJSONObject("delta"))
        return store.transaction {
            val current = catalog()
            require(current.libraryId == delta.libraryId) { "个人库已变化" }
            val acceptedPeer = meta("sync.phone")
            require(acceptedPeer == null || acceptedPeer == peer) { "手机与当前个人库的配对不一致" }
            val previous = meta("sync.received")?.toLong() ?: 0L
            val agreed = meta(AGREED)?.let { PersonalBaseline.decode(JSONObject(it)) }
            val phoneImage = agreed?.overlay(delta)
            val currentKeys = current.recordKeys()
            val reason = when {
                agreed == null || phoneImage == null -> "no-agreed-baseline"
                ack != previous || sequence <= previous -> "receipt"
                agreed.digest() != baseDigest -> "baseline"
                phoneImage.digest() != sentDigest -> "sent-image"
                !(agreed.recordKeys() - delta.recordKeys()).all { it in currentKeys } -> "missing-record"
                else -> null
            }
            if (reason != null || agreed == null || phoneImage == null) {
                return@transaction DeltaAccepted(Result(JSONObject().put("full", true), false, emptyList(),
                    traffic = Traffic("fallback:$reason", 0, delta.recordKeys().size)), null)
            }
            val phoneBlobs = install(delta)
            // lastPhone gets the phone's real image, never the stand-in built from desktop rows:
            // a later lost-receipt merge uses it as the common ancestor.
            val merged = commit(request, peer, sequence, ack, overlay(current, delta), phoneBlobs, agreed, phoneImage)
            val changed = changedSince(merged.catalog, phoneImage)
            val payload = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("peer", peer)
                .put("sequence", sequence).put("delta", PersonalWire.encodeCatalog(changed))
                .put("state", PersonalWire.state(PersonalWire.encodeCatalog(merged.catalog), merged.models?.encode()))
            merged.models?.let { payload.put("modelSettings", it.encode()) }
            DeltaAccepted(merged.result(payload, Traffic("delta", changed.recordKeys().size, delta.recordKeys().size)), merged.catalog)
        }
    }

    private class Merged(val catalog: PersonalSnapshot, val models: ModelSettingsState?, val changed: Boolean,
                         val conflicts: List<PersonalConflict>, val cards: List<String>) {
        fun result(payload: JSONObject, traffic: Traffic) = Result(payload, changed, conflicts, cards, traffic)
    }

    /** The one merge and receipt step behind both commit forms. [phoneBlobs] and [phoneImage] describe the phone's whole image. */
    private fun PersonalTransaction.commit(
        request: JSONObject, peer: String, sequence: Long, ack: Long,
        incoming: PersonalSnapshot, phoneBlobs: Set<BlobHash>, base: PersonalBaseline, phoneImage: PersonalBaseline
    ): Merged {
        val sharesModels = request.has("modelSettings")
        val current = catalog()
        val currentModels = modelSettings.forSync()
        if (sharesModels != (currentModels != null)) throw ModelSettingsException("peer_upgrade_required", "请升级两端以加密同步模型配置")
        val incomingModels = if (sharesModels) ModelSettingsState.decode(request.getJSONObject("modelSettings")) else null
        val claimedModels = if (sharesModels) ModelSettingsSync.baseline(request.getJSONObject("modelBase")) else emptyMap()
        // Originals only this desktop holds are served back to the phone; they must be intact before anything commits.
        transferParts.verify(current.referencedBlobs() - phoneBlobs)
        require(current.libraryId == incoming.libraryId) { "个人库已变化" }
        val acceptedPeer = meta("sync.phone")
        require(acceptedPeer == null || acceptedPeer == peer) { "手机与当前个人库的配对不一致" }
        val previous = meta("sync.received")?.toLong() ?: 0L
        require(sequence >= previous && ack <= previous) { "过期的个人库交换" }
        val result = if (sequence == previous) current else {
            val merged = PersonalMerge.mergeCatalog(base, current, incoming)
            replaceCatalog(merged)
            setMeta("sync.phone", peer)
            setMeta("sync.received", sequence.toString())
            setMeta("sync.lastPhone", phoneImage.encode().toString())
            merged
        }
        // The baseline the phone adopts once it finishes with this reply.
        setMeta(AGREED, PersonalBaseline.from(result).encode().toString())
        val changedCards = cardsFromPeer(current, result)
        val resultModels = if (currentModels == null || sequence == previous) currentModels else {
            val modelBase = if (previous > ack)
                ModelSettingsSync.baseline(meta(ModelSettingsSync.LAST_PHONE)?.let(::JSONObject) ?: JSONObject())
                else claimedModels
            ModelSettingsSync.merge(modelBase, currentModels, checkNotNull(incomingModels)).also {
                modelSettings.install(it)
                setMeta(ModelSettingsSync.LAST_PHONE, incomingModels.baseline().toString())
            }
        }
        return Merged(result, resultModels, current != result || currentModels != resultModels,
            result.conflicts.filterKeys { it !in current.conflicts }.values.toList(), changedCards)
    }

    fun finish(pending: Pending, response: JSONObject, stillPaired: () -> Boolean): Applied {
        PersonalWire.fields(response, *if (pending.models != null)
            arrayOf("protocol", "peer", "sequence", "snapshot", "modelSettings")
            else arrayOf("protocol", "peer", "sequence", "snapshot"))
        require(response.get("protocol") == PersonalWire.PROTOCOL && response.get("peer") == pending.request.get("peer")
            && response.getLong("sequence") == pending.sequence) { "个人库回执与请求不匹配" }
        val remote = PersonalWire.decodeCatalog(response.getJSONObject("snapshot"))
        require(remote.libraryId == pending.sent.libraryId)
        val remoteModels = if (pending.models != null) ModelSettingsState.decode(response.getJSONObject("modelSettings")) else null
        return store.transaction {
            require(libraryId == pending.localLibrary && meta("sync.sent")?.toLong() == pending.sequence &&
                (meta("sync.ack")?.toLong() ?: 0L) < pending.sequence) { "个人库交换已过期" }
            require(stillPaired()) { "配对电脑已变化" }
            val peer = meta("sync.desktop")
            if (peer == null) adoptLibraryId(pending.localLibrary, remote.libraryId)
            else require(peer == pending.peer && libraryId == remote.libraryId)
            val current = catalog()
            transferParts.verify(current.referencedBlobs() - remote.referencedBlobs())
            val merged = if (current == pending.sent) remote else
                PersonalMerge.mergeCatalog(PersonalBaseline.from(pending.sent), current, remote, otherIsPromptAuthority = true)
            replaceCatalog(merged)
            val changedCards = cardsFromPeer(current, merged)
            val currentModels = modelSettings.forSync()
            require((pending.models != null) == (currentModels != null)) { "模型配置同步状态已变化" }
            val mergedModels = if (currentModels == null) null else
                ModelSettingsSync.merge(ModelSettingsSync.baseline(checkNotNull(pending.models).baseline()),
                    currentModels, checkNotNull(remoteModels)).also {
                    modelSettings.install(it)
                    setMeta(ModelSettingsSync.BASELINE, remoteModels.baseline().toString())
                }
            setMeta("sync.desktop", pending.peer)
            setMeta("sync.ack", pending.sequence.toString())
            setMeta("sync.baseline", PersonalBaseline.from(remote).encode().toString())
            setMeta(FULL_NEXT, null)
            require(stillPaired()) { "提交时配对电脑已变化" }
            Applied(current != merged || currentModels != mergedModels, merged != remote || mergedModels != remoteModels,
                merged.conflicts.filterKeys { it !in current.conflicts }.values.toList(),
                changedCards)
        }
    }

    /** Cards whose new content actually came from the peer; conflict artifacts stay unattributed. */
    private fun cardsFromPeer(before: PersonalSnapshot, after: PersonalSnapshot): List<String> {
        val conflictCards = after.conflicts.values
            .flatMap { listOfNotNull(it.entityId, it.copyId) }.toSet()
        return (before.cards.keys + after.cards.keys)
            .filter { before.cards[it] != after.cards[it] }
            .map { it.value }
            .filterNot { it in conflictCards }
    }

    internal companion object {
        /** Desktop: the baseline the phone adopts after finishing the last accepted commit. */
        const val AGREED = "sync.agreed"
        /** Phone: a delta reply did not reproduce the desktop's state, so the next commit carries the full image. */
        const val FULL_NEXT = "sync.fullNext"
    }
}
