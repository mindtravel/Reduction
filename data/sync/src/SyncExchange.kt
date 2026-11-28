package com.mindtravel.reduction.personal

import org.json.JSONObject

/** Pairing data, sequence numbers and content baselines live in the local transaction, outside the snapshot. */
class PersonalExchange internal constructor(private val store: PersonalStore) {
    data class Pending internal constructor(
        val request: JSONObject, internal val sent: PersonalSnapshot, internal val localLibrary: LibraryId,
        internal val peer: String, internal val sequence: Long
    )
    data class Result(val payload: JSONObject, val changed: Boolean, val conflicts: List<PersonalConflict>)
    data class Applied(val changed: Boolean, val more: Boolean, val conflicts: List<PersonalConflict>)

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
        Pending(request, sent, localLibrary, pinnedDesktop, sequence)
    }

    fun accept(request: JSONObject): Result {
        PersonalWire.fields(request, "protocol", "peer", "sequence", "ack", "base", "snapshot")
        require(request.get("protocol") == PersonalWire.PROTOCOL) { "请升级两端 Reduction" }
        val peer = BlobHash(request.get("peer") as String).value
        val sequence = request.getLong("sequence")
        val ack = request.getLong("ack")
        require(ack >= 0 && sequence > ack)
        val incoming = PersonalWire.decodeCatalog(request.getJSONObject("snapshot"))
        val claimed = PersonalBaseline.decode(request.getJSONObject("base"))
        return store.transaction {
            val current = catalog()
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
            val payload = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("peer", peer)
                .put("sequence", sequence).put("snapshot", PersonalWire.encodeCatalog(result))
            Result(payload, current != result, result.conflicts.filterKeys { it !in current.conflicts }.values.toList())
        }
    }

    fun finish(pending: Pending, response: JSONObject, stillPaired: () -> Boolean): Applied {
        PersonalWire.fields(response, "protocol", "peer", "sequence", "snapshot")
        require(response.get("protocol") == PersonalWire.PROTOCOL && response.get("peer") == pending.request.get("peer")
            && response.getLong("sequence") == pending.sequence) { "个人库回执与请求不匹配" }
        val remote = PersonalWire.decodeCatalog(response.getJSONObject("snapshot"))
        require(remote.libraryId == pending.sent.libraryId)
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
            setMeta("sync.desktop", pending.peer)
            setMeta("sync.ack", pending.sequence.toString())
            setMeta("sync.baseline", PersonalBaseline.from(remote).encode().toString())
            require(stillPaired()) { "提交时配对电脑已变化" }
            Applied(current != merged, merged != remote, merged.conflicts.filterKeys { it !in current.conflicts }.values.toList())
        }
    }
}
