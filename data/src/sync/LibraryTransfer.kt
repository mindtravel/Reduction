package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.storage.library.PersonalTransaction
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/** The phone drives both directions. Metadata uses the existing three-way merge and committed sequence receipts. */
internal class LibraryTransfer(private val store: PersonalStore, deviceName: String = "") {
    private val exchange = PersonalExchange(store, deviceName)

    /** Reset only the desktop's old phone transfer history, inside the pairing transaction. */
    fun resetPhoneReceipts() = store.transaction {
        for (key in listOf("sync.phone", "sync.received", "sync.offerSequence", "sync.lastPhone", ModelSettingsSync.LAST_PHONE)) setMeta(key, null)
        transferParts.prepare(UPLOAD, emptySet())
        transferParts.prepare(SERVED, emptySet())
    }

    private fun Iterable<BlobHash>.json() = JSONArray(map { it.value })
    private fun JSONArray.hashes(): Set<BlobHash> = (0 until length()).map { BlobHash(get(it) as String) }.toSet()
        .also { require(it.size==length()) }

    fun run(
        pair: SealedPersonalExchange.Pairing,
        paired: () -> Boolean,
        onProgress: (SealedPersonalExchange.DownloadProgress) -> Unit,
        send: (JSONObject, Boolean) -> JSONObject
    ): PersonalExchange.Applied {
        require(paired()) { "配对电脑已变化" }
        val pending = exchange.begin(pair.library,pair.identity,pair.phone)
        fun call(action: String, payload: JSONObject): JSONObject {
            require(paired()) { "配对电脑已变化" }
            val id = UUID.randomUUID().toString()
            val request = JSONObject().put("id",id).put("sequence",pending.sequence).put("action",action).put("payload",payload)
            val reply = send(request, action=="write" || action=="read")
            PersonalWire.fields(reply,"id","payload")
            require(reply.get("id")==id) { "个人库回执与请求不匹配" }
            return reply.getJSONObject("payload")
        }
        val offered = pending.sent.referencedBlobs()
        val missing = call("offer",JSONObject().put("hashes",offered.json())).getJSONObject("missing")
        for (key in missing.keys()) {
            val hash = BlobHash(key)
            require(hash in offered)
            var first = missing.getInt(key)
            do {
                val page = store.transaction { transferParts.page(hash,first) }
                val reply = call("write",JSONObject().put("hash",hash.value).put("page",page))
                first = Math.addExact(first,page.getJSONArray("parts").length())
                require(reply.getBoolean("valid") && reply.getInt("next")==first) { "Incomplete or corrupt original" }
            } while (!page.getBoolean("end"))
        }
        val response = call("commit",pending.request)
        require(response.getLong("sequence")==pending.sequence && response.get("peer")==pair.phone)
        val remote = PersonalWire.decodeCatalog(response.getJSONObject("snapshot"))
        require(remote.libraryId==pair.library)
        val hashes = remote.referencedBlobs()
        fun PersonalTransaction.checkPending() {
            require(libraryId==pending.localLibrary && meta("sync.sent")?.toLong()==pending.sequence && paired())
        }
        val (downloads, total) = store.transaction {
            checkPending()
            transferParts.prepare(DOWNLOAD,hashes) to transferParts.pendingOriginals(DOWNLOAD)
        }
        var verified = total - downloads.size
        onProgress(SealedPersonalExchange.DownloadProgress(verified, total))
        for ((hash,offset) in downloads) {
            var first = offset
            do {
                val page = call("read",JSONObject().put("hash",hash.value).put("first",first))
                require(page.getInt("first")==first)
                require(store.transaction { checkPending(); transferParts.stage(DOWNLOAD,hash,page) }) { "Incomplete or corrupt original" }
                first = Math.addExact(first,page.getJSONArray("parts").length())
            } while (!page.getBoolean("end"))
            onProgress(SealedPersonalExchange.DownloadProgress(++verified, total))
        }
        return store.transaction {
            checkPending()
            transferParts.install(DOWNLOAD,hashes)
            exchange.finish(pending,response,paired)
        }
    }

    fun accept(pair: SealedPersonalExchange.Pairing, request: JSONObject, part: Boolean): PersonalExchange.Result = store.transaction {
        PersonalWire.fields(request,"id","sequence","action","payload")
        val id = UUID.fromString(request.get("id") as String).toString()
        val sequence = request.getLong("sequence")
        val action = request.get("action") as String
        val args = request.getJSONObject("payload")
        require(part == (action=="read" || action=="write"))
        val received = meta("sync.received")?.toLong() ?: 0L
        val offered = meta("sync.offerSequence")?.toLong() ?: 0L
        require(sequence>0 && sequence>=received && sequence>=offered) { "过期的个人库交换" }
        if (action!="offer") require(sequence==offered)
        fun answer(payload: JSONObject) = PersonalExchange.Result(payload,false,emptyList())
        val result = when (action) {
            "offer" -> {
                PersonalWire.fields(args,"hashes")
                val hashes = args.getJSONArray("hashes").hashes()
                if (sequence==offered) require(transferParts.wanted(UPLOAD)==hashes)
                setMeta("sync.offerSequence",sequence.toString())
                val missing = transferParts.prepare(UPLOAD,hashes)
                answer(JSONObject().put("missing",JSONObject(missing.mapKeys { it.key.value })))
            }
            "write" -> {
                require(sequence>received)
                PersonalWire.fields(args,"hash","page")
                val page = args.getJSONObject("page")
                val valid = transferParts.stage(UPLOAD,BlobHash(args.get("hash") as String),page)
                answer(JSONObject().put("valid",valid).put("next",Math.addExact(page.getInt("first"),page.getJSONArray("parts").length())))
            }
            "commit" -> {
                require(args.get("peer")==pair.phone && args.getLong("sequence")==sequence)
                val incoming = PersonalWire.decodeCatalog(args.getJSONObject("snapshot"))
                require(incoming.libraryId==pair.library)
                transferParts.install(UPLOAD,incoming.referencedBlobs())
                exchange.accept(args).also {
                    val catalog = PersonalWire.decodeCatalog(it.payload.getJSONObject("snapshot"))
                    val served = catalog.referencedBlobs()
                    check(transferParts.prepare(SERVED,served).isEmpty())
                }
            }
            "read" -> {
                PersonalWire.fields(args,"hash","first")
                val hash = BlobHash(args.get("hash") as String)
                require(sequence==received && transferParts.permits(SERVED,hash))
                answer(transferParts.page(hash,args.getInt("first")))
            }
            else -> throw IllegalArgumentException("Unknown personal transfer action")
        }
        result.copy(payload = JSONObject().put("id",id).put("payload",result.payload))
    }

    private companion object {
        const val UPLOAD = "from-phone"
        const val DOWNLOAD = "from-desktop"
        const val SERVED = "to-phone"
    }
}
