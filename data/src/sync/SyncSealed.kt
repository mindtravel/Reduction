package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.CanonicalJson
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** One long-term pairing key authenticates relay access, encrypts packets, orders them and signs updates. */
class SealedPersonalExchange(private val store: PersonalStore, private val deviceName: String = "", private val now: () -> Long = System::currentTimeMillis) {
    class ReplayException(message: String) : IllegalArgumentException(message)

    data class Pairing internal constructor(val library: LibraryId, val phone: String, internal val secret: String) {
        val identity: String get() = BlobHash.of(Base64.getDecoder().decode(secret)).value
        fun keyMaterial(): String = secret
        private fun keyBytes(): ByteArray = Base64.getDecoder().decode(secret)

        /** Relayed requests present this value. The server keeps only SHA-256(credential). */
        fun relayCredential(): String {
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keyBytes(), "HmacSHA256")) }
            val input = "Reduction/relay-credential/v1\n${library.value}\n$phone\nrelay"
            return base64Url(mac.doFinal(input.toByteArray(Charsets.UTF_8)))
        }

        /** Covers every field of the manifest except the signature itself. */
        fun signManifest(manifest: JSONObject): String {
            val body = JSONObject().apply { manifest.keys().forEach { if (it != "signature") put(it, manifest.get(it)) } }
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keyBytes(), "HmacSHA256")) }
            val input = "Reduction/update-manifest/v1\n" + CanonicalJson.canonical(body)
            return base64Url(mac.doFinal(input.toByteArray(Charsets.UTF_8)))
        }

        fun manifestSigned(manifest: JSONObject): JSONObject =
            JSONObject(manifest.toString()).put("signature", signManifest(manifest))

        fun verifyManifest(manifest: JSONObject): Boolean {
            val supplied = manifest.optString("signature")
            if (!supplied.matches(Regex("[A-Za-z0-9_-]{43}"))) return false
            val expected = signManifest(manifest)
            return MessageDigest.isEqual(supplied.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
        }
    }

    fun health(): JSONObject = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("library", store.libraryId.value)

    private val transfers = LibraryTransfer(store, deviceName)

    /** Verified originals are in local staging. Only a returned exchange has committed them. */
    data class DownloadProgress(val verifiedOriginals: Int, val totalOriginals: Int)

    fun transfer(pair: Pairing, stillPaired: () -> Boolean, send: (JSONObject, Boolean) -> JSONObject): PersonalExchange.Applied =
        transfer(pair, stillPaired, {}, send)

    fun transfer(
        pair: Pairing,
        stillPaired: () -> Boolean,
        onProgress: (DownloadProgress) -> Unit,
        send: (JSONObject, Boolean) -> JSONObject
    ): PersonalExchange.Applied =
        transfers.run(pair, {
            stillPaired() && pairing(pair.library, pair.phone) == pair
        }, onProgress) { request, part ->
            val protocol = if (part) PART else CATALOG
            val reply = send(seal(request, pair, "phone", protocol), part)
            open(reply, pair, "desktop", protocol)
        }

    fun acceptTransfer(packet: JSONObject, part: Boolean): PersonalExchange.Result = store.transaction {
        val pair = Pairing(libraryId,checkNotNull(meta("seal.phone")),checkNotNull(meta("seal.key")))
        val protocol = if (part) PART else CATALOG
        val clear = open(packet, pair, "phone", protocol)
        val result = transfers.accept(pair, clear, part)
        result.copy(payload = seal(result.payload, pair, "desktop", protocol))
    }

    /** The desktop serves this only on its loopback service. The public adapter never forwards this route. */
    fun pairDirect(request: JSONObject): JSONObject {
        PersonalWire.fields(request, "phone", "library")
        val phone = BlobHash(request.get("phone") as String).value
        val target = LibraryId(request.get("library") as String)
        return bindPhone(phone, target, null)
    }

    private fun bindPhone(phone: String, target: LibraryId, replaceIdentity: String?): JSONObject =
        store.transaction {
            require(target == libraryId)
            val previous = meta("seal.phone")
            val oldKey = meta("seal.key")
            val replacing = previous != null && previous != phone
            if (replacing) {
                require(replaceIdentity != null && Pairing(libraryId, previous!!, checkNotNull(oldKey)).identity == replaceIdentity) {
                    "个人库已配对其他手机。重装后请在电脑上选择「替换已配对手机」。"
                }
                transfers.resetPhoneReceipts()
            }
            val secret = if (oldKey != null && !replacing) oldKey else encode(randomBytes(32)).also {
                setMeta("seal.phone", phone)
                setMeta("seal.key", it)
            }
            JSONObject().put("library", libraryId.value).put("phone", phone).put("key", secret)
        }

    fun pairing(library: LibraryId, phone: String): Pairing? = store.transaction {
        val id = meta("seal.desktopLibrary") ?: return@transaction null
        require(id == library.value && meta("seal.ownPhone") == phone) { "个人库或已配对的手机身份已变化" }
        Pairing(library, phone, checkNotNull(meta("seal.desktopKey")))
    }

    /** Library paired on this phone for the given phone identity, without requiring the caller to know it first. */
    fun pairedLibrary(phone: String): LibraryId? = store.transaction {
        val id = meta("seal.desktopLibrary") ?: return@transaction null
        if (meta("seal.ownPhone") != phone || meta("seal.desktopKey") == null) return@transaction null
        LibraryId(id)
    }

    fun saveDirectPairing(reply: JSONObject, library: LibraryId, phone: String, stillPaired: () -> Boolean): Pairing =
        savePairing(reply, library, phone, stillPaired, allowReplace = false)

    private fun savePairing(reply: JSONObject, library: LibraryId, phone: String, stillPaired: () -> Boolean, allowReplace: Boolean): Pairing {
        PersonalWire.fields(reply, "library", "phone", "key")
        require(reply.get("library") == library.value && reply.get("phone") == phone)
        val key = reply.get("key") as String
        require(Base64.getDecoder().decode(key).size == 32)
        return store.transaction {
            val old = pairing(library,phone)
            require(old == null || allowReplace || old.secret == key) { "个人库配对密钥发生变化" }
            if (old != null && old.secret != key) {
                for (syncKey in listOf("sync.desktop", "sync.ack", "sync.sent", "sync.baseline",
                        ModelSettingsSync.BASELINE, ModelSettingsSync.LAST_PHONE)) setMeta(syncKey, null)
            }
            setMeta("seal.desktopLibrary", library.value)
            setMeta("seal.ownPhone", phone)
            setMeta("seal.desktopKey", key)
            require(stillPaired()) { "直连配对身份已变化" }
            Pairing(library, phone, key)
        }
    }

    /** Current desktop pairing with this phone, if any. */
    fun currentPairing(): Pairing? = store.transaction {
        val phone = meta("seal.phone") ?: return@transaction null
        Pairing(libraryId, phone, checkNotNull(meta("seal.key")))
    }

    /** Removes the desktop's allowed phone. The server revocation uses the returned phone identity. */
    fun revokePhone(): String? = store.transaction {
        val phone = meta("seal.phone") ?: return@transaction null
        setMeta("seal.phone", null)
        setMeta("seal.key", null)
        transfers.resetPhoneReceipts()
        cancelInvitation()
        phone
    }

    /** Checks a phone credential against this desktop's allowed phone. */
    fun verifyRelayCredential(credential: String): Boolean {
        val pair = currentPairing() ?: return false
        val expected = pair.relayCredential()
        return MessageDigest.isEqual(credential.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    /** A short-lived, high-entropy invitation is displayed locally on the desktop. Only authenticated
     * ciphertext crosses the relay. Cache the exact response so a lost reply remains retryable. */
    private class Invitation(val code: String, val until: Long, val replaceIdentity: String?,
                             var requestId: String? = null, var response: String? = null, var failures: Int = 0) {
        fun expired(at: Long) = at >= until
    }
    private var invitation: Invitation? = null

    @Synchronized fun issueInvitation(replacingPeer: String? = null): String {
        val replaceIdentity = replacingPeer?.let { expected ->
            val current = requireNotNull(desktopControlIdentity()) { "当前没有已配对手机" }
            require(BlobHash.of(current.toByteArray(Charsets.UTF_8)).value == expected) { "配对手机已变化，请刷新后重试" }
            current
        }
        val code = randomBytes(16).joinToString("") { "%02x".format(it) }
        invitation = Invitation(code, now() + 300_000L, replaceIdentity)
        return code
    }

    @Synchronized fun cancelInvitation() { invitation = null }

    @Synchronized fun hasPendingInvitation(): Boolean = invitation?.let { !it.expired(now()) && it.response == null } == true

    @Synchronized fun invitationFailureCount(): Int = invitation?.failures ?: 0

    private fun invitationKey(code: String, library: LibraryId): Pairing {
        require(code.matches(Regex("[0-9a-f]{32}"))) { "请输入电脑显示的完整连接码" }
        val bytes = ByteArray(16) { index -> code.substring(index * 2, index * 2 + 2).toInt(16).toByte() }
        return Pairing(library, "invitation", encode(bytes))
    }

    class JoinRequest internal constructor(internal val key: Pairing, internal val id: String,
                                          internal val phone: String, val packet: JSONObject)

    fun requestInvitation(code: String, library: LibraryId, phone: String): JoinRequest {
        val key = invitationKey(code, library)
        val id = java.util.UUID.randomUUID().toString()
        val clear = JSONObject().put("id",id).put("library",library.value).put("phone",BlobHash(phone).value)
        return JoinRequest(key,id,phone,sealInvitation(clear,key,"phone",JOIN))
    }

    @Synchronized fun acceptInvitation(packet: JSONObject, authorize: (String) -> Unit): JSONObject {
        val current = requireNotNull(invitation) { "请先在电脑生成连接码" }
        if (current.expired(now())) {
            invitation = null
            throw IllegalArgumentException("连接码已过期")
        }
        require(packet.toString().length <= 4096)
        val key = invitationKey(current.code,store.libraryId)
        val id: String
        val phone: String
        try {
            val clear = openInvitation(packet,key,"phone",JOIN)
            PersonalWire.fields(clear,"id","library","phone")
            id = java.util.UUID.fromString(clear.getString("id")).toString()
            require(clear.getString("library") == store.libraryId.value)
            phone = BlobHash(clear.getString("phone")).value
        } catch (failure: Exception) {
            current.failures++
            if (current.failures >= MAX_INVITATION_FAILURES) invitation = null
            throw failure
        }
        val requestId = id + "/" + phone
        require(current.requestId == null || current.requestId == requestId) { "连接码已使用" }
        current.response?.let { return JSONObject(it) }
        val pairing = bindPhone(phone, key.library, current.replaceIdentity)
        // A grant write can fail after SQLite committed. Only this request may resume it.
        current.requestId = requestId
        authorize(Pairing(store.libraryId,phone,pairing.getString("key")).identity)
        val result = sealInvitation(JSONObject().put("id",id).put("pairing",pairing),key,"desktop",JOIN)
        current.response = result.toString()
        return result
    }

    fun finishInvitation(request: JoinRequest, reply: JSONObject, stillPaired: () -> Boolean): Pairing =
        finishInvitation(request, reply, {}, stillPaired)

    /** A native selection participant runs after authentication and before this library transaction commits. */
    fun finishInvitation(request: JoinRequest, reply: JSONObject, verifiedCommit: () -> Unit, stillPaired: () -> Boolean): Pairing {
        require(reply.toString().length <= 4096)
        val clear = openInvitation(reply,request.key,"desktop",JOIN)
        PersonalWire.fields(clear,"id","pairing")
        require(clear.getString("id") == request.id)
        return store.transaction {
            val pairing = savePairing(clear.getJSONObject("pairing"),request.key.library,request.phone,stillPaired,allowReplace = true)
            verifiedCommit()
            require(stillPaired()) { "配对提交身份已变化" }
            pairing
        }
    }

    data class ControlRequest internal constructor(val packet: JSONObject, internal val pairing: Pairing, val id: String)

    /** Private to this device. The secret never enters a card, task body or relay log. */
    fun controlPairing(phone: String): Pairing? = store.transaction {
        meta("seal.desktopLibrary")?.let { pairing(LibraryId(it),phone) }
    }

    /** Local desktop settings may grant Assistant access only to this already paired identity. */
    fun desktopControlIdentity(): String? = store.transaction {
        val phone = meta("seal.phone") ?: return@transaction null
        Pairing(libraryId, phone, checkNotNull(meta("seal.key"))).identity
    }

    fun controlRequest(pair: Pairing, payload: JSONObject): ControlRequest {
        val id = java.util.UUID.randomUUID().toString()
        val clear = JSONObject().put("id",id).put("expires",now() + 120000L).put("payload",payload)
        return ControlRequest(seal(clear,pair,"phone",CONTROL),pair,id)
    }

    fun controlReply(request: ControlRequest, packet: JSONObject): JSONObject {
        val clear = open(packet,request.pairing,"desktop",CONTROL)
        PersonalWire.fields(clear,"id","payload")
        require(clear.getString("id")==request.id) { "控制回执不属于本次请求" }
        return clear.getJSONObject("payload")
    }

    fun acceptControl(packet: JSONObject, handle: (String, JSONObject) -> JSONObject): JSONObject {
        val pair = store.transaction { Pairing(libraryId,checkNotNull(meta("seal.phone")),checkNotNull(meta("seal.key"))) }
        val clear = open(packet,pair,"phone",CONTROL)
        PersonalWire.fields(clear,"id","expires","payload")
        val id = java.util.UUID.fromString(clear.getString("id")).toString()
        val expires = clear.getLong("expires")
        val at = now()
        require(expires in at..(at+180000L)) { "控制请求已过期，请检查两端时间" }
        val reply = handle(pair.identity, clear.getJSONObject("payload"))
        return seal(JSONObject().put("id",id).put("payload",reply),pair,"desktop",CONTROL)
    }

    private fun sequenceKey(pair: Pairing, direction: String, protocol: String) =
        "seal.seq.$direction.$protocol.${pair.identity}"

    private fun nextSequence(pair: Pairing, direction: String, protocol: String): Long = store.transaction {
        val key = sequenceKey(pair, direction, protocol)
        val next = Math.addExact(meta(key)?.toLong() ?: 0L, 1L)
        setMeta(key, next.toString())
        next
    }

    private fun acceptSequence(pair: Pairing, direction: String, protocol: String, sequence: Long) = store.transaction {
        require(sequence > 0) { "Invalid packet sequence" }
        val key = sequenceKey(pair, direction, protocol)
        val previous = meta(key)?.toLong() ?: 0L
        if (sequence <= previous) throw ReplayException("Replayed or out-of-order packet")
        setMeta(key, sequence.toString())
    }

    internal fun copySequenceFloorFrom(peer: SealedPersonalExchange, pair: Pairing, direction: String) = store.transaction {
        for (protocol in listOf(JOIN, CATALOG, PART, CONTROL)) {
            val key = sequenceKey(pair, direction, protocol)
            val remote = peer.store.transaction { meta(sequenceKey(pair, direction, protocol))?.toLong() ?: 0L }
            val local = meta(key)?.toLong() ?: 0L
            if (remote > local) setMeta(key, remote.toString())
        }
    }

    private fun cipher(mode: Int, pair: Pairing, direction: String, nonce: ByteArray, protocol: String, sequence: Long): Cipher {
        require(nonce.size == 12)
        // High-entropy pairing material; independent keys for the two directions and purposes.
        val key = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(Base64.getDecoder().decode(pair.secret), "HmacSHA256"))
            doFinal(("Reduction/"+protocol+"/"+direction).toByteArray(Charsets.US_ASCII))
        }
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            updateAAD(pair.library.value.toByteArray(Charsets.UTF_8))
            updateAAD(byteArrayOf(0))
            updateAAD(pair.phone.toByteArray(Charsets.US_ASCII))
            updateAAD(byteArrayOf(0))
            updateAAD(protocol.toByteArray(Charsets.US_ASCII))
            updateAAD(byteArrayOf(0))
            updateAAD(direction.toByteArray(Charsets.US_ASCII))
            updateAAD(byteArrayOf(0))
            updateAAD(sequence.toString().toByteArray(Charsets.US_ASCII))
        }
    }

    private fun seal(value: JSONObject, pair: Pairing, direction: String, protocol: String): JSONObject {
        val sequence = nextSequence(pair, direction, protocol)
        return sealAt(value, pair, direction, protocol, sequence)
    }

    private fun sealAt(value: JSONObject, pair: Pairing, direction: String, protocol: String, sequence: Long): JSONObject {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        if (protocol == CONTROL) require(bytes.size <= CONTROL_CLEAR_BYTES) { "控制报文过大" }
        val nonce = randomBytes(12)
        val body = cipher(Cipher.ENCRYPT_MODE, pair, direction, nonce, protocol, sequence).doFinal(bytes)
        val encoded = if (protocol==PART) Base64.getUrlEncoder().encodeToString(body) else encode(body)
        return JSONObject().put("protocol", protocol).put("sequence", sequence)
            .put("nonce", encode(nonce)).put("body", encoded)
    }

    private fun open(packet: JSONObject, pair: Pairing, direction: String, protocol: String): JSONObject {
        PersonalWire.fields(packet, "protocol", "sequence", "nonce", "body")
        require(packet.get("protocol") == protocol) { "需要加密的个人库交换" }
        val sequence = packet.getLong("sequence")
        val clear = openAt(packet, pair, direction, protocol, sequence)
        acceptSequence(pair, direction, protocol, sequence)
        return clear
    }

    private fun openAt(packet: JSONObject, pair: Pairing, direction: String, protocol: String, sequence: Long): JSONObject {
        PersonalWire.fields(packet, "protocol", "sequence", "nonce", "body")
        require(packet.get("protocol") == protocol) { "需要加密的个人库交换" }
        val nonce = Base64.getDecoder().decode(packet.get("nonce") as String)
        val encoded = packet.get("body") as String
        if (protocol == CONTROL) require(encoded.length <= 4*((CONTROL_CLEAR_BYTES+16+2)/3)) { "控制报文过大" }
        if (protocol == PART) require(encoded.length < MAX_PART_PACKET)
        val body = (if (protocol==PART) Base64.getUrlDecoder() else Base64.getDecoder()).decode(encoded)
        val clear = cipher(Cipher.DECRYPT_MODE, pair, direction, nonce, protocol, sequence).doFinal(body)
        return JSONObject(String(clear, Charsets.UTF_8))
    }

    private fun sealInvitation(value: JSONObject, key: Pairing, direction: String, protocol: String): JSONObject =
        sealAt(value, key, direction, protocol, 1L)

    private fun openInvitation(packet: JSONObject, key: Pairing, direction: String, protocol: String): JSONObject =
        openAt(packet, key, direction, protocol, 1L)

    companion object {
        private const val CONTROL_CLEAR_BYTES = 12*1024*1024 + 4096
        const val MAX_PART_PACKET = 2 * 1024 * 1024
        private const val MAX_INVITATION_FAILURES = 5
        private const val PART = "personal-original-v1"
        private const val CATALOG = "personal-catalog-v1"
        const val JOIN = "personal-invitation-v1"
        const val CONTROL = "workspace-control-sealed-v1"
        private val random = SecureRandom()
        private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
        private fun encode(value: ByteArray) = Base64.getEncoder().encodeToString(value)
        private fun base64Url(value: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(value)
    }
}
