package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.ModelSettingsException
import com.mindtravel.reduction.data.storage.library.ModelSettingsState
import com.mindtravel.reduction.data.storage.library.PersonalConflict
import com.mindtravel.reduction.data.storage.library.PersonalSnapshot
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import org.json.JSONObject

/** Pairing data, sequence numbers and content baselines live in the local transaction, outside the snapshot. */
class PersonalExchange internal constructor(private val store: PersonalStore, private val deviceName: String = "") {
    class Pending internal constructor(
        val request: JSONObject, internal val sent: PersonalSnapshot, internal val localLibrary: LibraryId,
        internal val peer: String, internal val sequence: Long, internal val models: ModelSettingsState?
    ) {
        override fun toString() = "Pending(personal exchange; credentials redacted)"
    }
    data class Result(val payload: JSONObject, val changed: Boolean, val conflicts: List<PersonalConflict>,
                      val cards: List<String> = emptyList(), val device: String = "") {
        override fun toString() = "Result(changed=$changed; payload redacted)"
    }
    data class Applied(val changed: Boolean, val more: Boolean, val conflicts: List<PersonalConflict>,
                       val cards: List<String> = emptyList(), val device: String = "")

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
            .put("device", deviceName)
            .put("sequence", sequence).put("ack", meta("sync.ack")?.toLong() ?: 0L)
            .put("base", baseline).put("snapshot", PersonalWire.encodeCatalog(sent))
        val models = modelSettings.forSync()
        if (models != null) {
            request.put("modelSettings", models.encode())
                .put("modelBase", meta(ModelSettingsSync.BASELINE)?.let(::JSONObject) ?: JSONObject())
        }
        Pending(request, sent, localLibrary, pinnedDesktop, sequence, models)
    }

    fun accept(request: JSONObject): Result {
        val sharesModels = request.has("modelSettings")
        PersonalWire.fieldsAllowing(request, setOf("device"), *if (sharesModels)
            arrayOf("protocol", "peer", "sequence", "ack", "base", "snapshot", "modelSettings", "modelBase")
            else arrayOf("protocol", "peer", "sequence", "ack", "base", "snapshot"))
        require(request.get("protocol") == PersonalWire.PROTOCOL) { "请升级两端 Reduction" }
        val peer = BlobHash(request.get("peer") as String).value
        val incomingDevice = if (request.has("device"))
            request.get("device") as? String ?: throw IllegalArgumentException("Invalid device name")
        else ""
        val sequence = request.getLong("sequence")
        val ack = request.getLong("ack")
        require(ack >= 0 && sequence > ack)
        val incoming = PersonalWire.decodeCatalog(request.getJSONObject("snapshot"))
        val claimed = PersonalBaseline.decode(request.getJSONObject("base"))
        return store.transaction {
            val current = catalog()
            val currentModels = modelSettings.forSync()
            if (sharesModels != (currentModels != null)) throw ModelSettingsException("peer_upgrade_required", "请升级两端以加密同步模型配置")
            val incomingModels = if (sharesModels) ModelSettingsState.decode(request.getJSONObject("modelSettings")) else null
            val claimedModels = if (sharesModels) ModelSettingsSync.baseline(request.getJSONObject("modelBase")) else emptyMap()
            transferParts.verify(current.referencedBlobs() - incoming.referencedBlobs())
            require(current.libraryId == incoming.libraryId) { "个人库已变化" }
            val acceptedPeer = meta("sync.phone")
            require(acceptedPeer == null || acceptedPeer == peer) { "手机与当前个人库的配对不一致" }
            val previous = meta("sync.received")?.toLong() ?: 0L
            require(sequence >= previous && ack <= previous) { "过期的个人库交换" }
            val result = if (sequence == previous) current else {
                // A lost response leaves the client at the old baseline. The last phone image that
                // actually reached this desktop is then the common ancestor for its next changes.
                val base = if (previous > ack) PersonalBaseline.decode(JSONObject(checkNotNull(meta("sync.lastPhone"))))
                    else claimed
                val merged = PersonalMerge.mergeCatalog(base, current, incoming)
                replaceCatalog(merged)
                setMeta("sync.phone", peer)
                setMeta("sync.received", sequence.toString())
                setMeta("sync.lastPhone", PersonalBaseline.from(incoming).encode().toString())
                merged
            }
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
            val payload = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("peer", peer)
                .put("device", deviceName).put("sequence", sequence).put("snapshot", PersonalWire.encodeCatalog(result))
            resultModels?.let { payload.put("modelSettings", it.encode()) }
            Result(payload, current != result || currentModels != resultModels,
                result.conflicts.filterKeys { it !in current.conflicts }.values.toList(),
                changedCards, incomingDevice)
        }
    }

    fun finish(pending: Pending, response: JSONObject, stillPaired: () -> Boolean): Applied {
        PersonalWire.fieldsAllowing(response, setOf("device"), *if (pending.models != null)
            arrayOf("protocol", "peer", "sequence", "snapshot", "modelSettings")
            else arrayOf("protocol", "peer", "sequence", "snapshot"))
        require(response.get("protocol") == PersonalWire.PROTOCOL && response.get("peer") == pending.request.get("peer")
            && response.getLong("sequence") == pending.sequence) { "个人库回执与请求不匹配" }
        val remoteDevice = if (response.has("device"))
            response.get("device") as? String ?: throw IllegalArgumentException("Invalid device name")
        else ""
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
            require(stillPaired()) { "提交时配对电脑已变化" }
            Applied(current != merged || currentModels != mergedModels, merged != remote || mergedModels != remoteModels,
                merged.conflicts.filterKeys { it !in current.conflicts }.values.toList(),
                changedCards, remoteDevice)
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
}
