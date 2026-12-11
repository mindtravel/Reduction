package com.mindtravel.reduction.data.sync

import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.runtime.api.materials.BlobHash

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** The relay carries authenticated ciphertext. Bootstrap uses trusted direct SSH or a desktop invitation. */
class SealedPersonalExchange(private val store: PersonalStore) {
    data class Pairing internal constructor(val library: LibraryId, val phone: String, internal val secret: String) {
        val identity: String get() = BlobHash.of(Base64.getDecoder().decode(secret)).value
    }
    fun health(): JSONObject = JSONObject().put("protocol", PersonalWire.PROTOCOL).put("library", store.libraryId.value)

    private val transfers = LibraryTransfer(store)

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
            val sequence = request.getLong("sequence")
            val reply = send(seal(request, pair, "phone", protocol, sequence), part)
            require(reply.getLong("sequence") == sequence) { "个人库回执序号不匹配" }
            open(reply, pair, "desktop", protocol)
        }

    fun acceptTransfer(packet: JSONObject, part: Boolean): PersonalExchange.Result = store.transaction {
        val pair = Pairing(libraryId,checkNotNull(meta("seal.phone")),checkNotNull(meta("seal.key")))
        val protocol = if (part) PART else CATALOG
        val clear = open(packet, pair, "phone", protocol)
        val result = transfers.accept(pair, clear, part)
        result.copy(payload = seal(result.payload, pair, "desktop", protocol, packet.getLong("sequence")))
    }

    /** The long-lived relay credential for this library's paired phone, or null before pairing. */
    fun relayCredential(): String? = store.transaction {
        val phone = meta("seal.phone") ?: return@transaction null
        val key = meta("seal.key") ?: return@transaction null
        RelayProtocol.credentialHex(key, libraryId.value, phone)
    }

    fun relayAllowance(): Pair<String, String>? = store.transaction {
        val phone = meta("seal.phone") ?: return@transaction null
        val key = meta("seal.key") ?: return@transaction null
        phone to RelayProtocol.credentialDigest(RelayProtocol.credentialHex(key, libraryId.value, phone))
    }

    /** Constant-time check of `Authorization: Bearer <credential>` against the paired phone. */
    fun authorizeRelay(authorization: String?): Boolean = store.transaction {
        val phone = meta("seal.phone") ?: return@transaction false
        val key = meta("seal.key") ?: return@transaction false
        RelayProtocol.matches(authorization, RelayProtocol.credential(key, libraryId.value, phone))
    }

    fun pairedPhone(): String? = store.transaction { meta("seal.phone") }

    /** Sign the exact manifest the phone will verify; null when this desktop is not paired. */
    fun signUpdateManifest(manifest: JSONObject): String? = store.transaction {
        val key = meta("seal.key") ?: return@transaction null
        RelayProtocol.updateSignature(key, manifest)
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

    fun saveDirectPairing(reply: JSONObject, library: LibraryId, phone: String, stillPaired: () -> Boolean): Pairing {
        PersonalWire.fields(reply, "library", "phone", "key")
        require(reply.get("library") == library.value && reply.get("phone") == phone)
        val key = reply.get("key") as String
        require(Base64.getDecoder().decode(key).size == 32)
        return store.transaction {
            val old = pairing(library,phone)
            require(old == null || old.secret == key) { "个人库配对密钥发生变化" }
            setMeta("seal.desktopLibrary", library.value)
            setMeta("seal.ownPhone", phone)
            setMeta("seal.desktopKey", key)
            require(stillPaired()) { "直连配对身份已变化" }
            Pairing(library, phone, key)
        }
    }

    /** A short-lived, high-entropy invitation is displayed locally on the desktop. Only authenticated
     * ciphertext crosses the relay. Cache the exact response so a lost reply remains retryable. */
    private data class Invitation(val code: String, val until: Long, val replaceIdentity: String?,
                                  var requestId: String? = null, var response: String? = null) {
        fun expired() = System.nanoTime() - until >= 0
    }
    private var invitation: Invitation? = null

    @Synchronized fun issueInvitation(replacingPeer: String? = null): String {
        val replaceIdentity = replacingPeer?.let { expected ->
            val current = requireNotNull(desktopControlIdentity()) { "当前没有已配对手机" }
            require(BlobHash.of(current.toByteArray(Charsets.UTF_8)).value == expected) { "配对手机已变化，请刷新后重试" }
            current
        }
        val code = randomBytes(16).joinToString("") { "%02x".format(it) }
        // A fresh invitation starts a new JOIN epoch; the code-derived key already makes old
        // packets undecryptable, and the window only needs to guard this code's retries.
        RelayWindow(store).reset("phone", "join")
        invitation = Invitation(code, System.nanoTime() + 300_000_000_000L, replaceIdentity)
        return code
    }

    @Synchronized fun cancelInvitation() { invitation = null }

    @Synchronized fun hasPendingInvitation(): Boolean = invitation?.let { !it.expired() && it.response == null } == true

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
        val sequence = RelayWindow(store).next("phone", "join")
        val clear = JSONObject().put("id",id).put("library",library.value).put("phone",BlobHash(phone).value)
        return JoinRequest(key,id,phone,seal(clear,key,"phone",JOIN,sequence))
    }

    @Synchronized fun acceptInvitation(packet: JSONObject, authorize: (String) -> Unit): JSONObject {
        val current = requireNotNull(invitation) { "请先在电脑生成连接码" }
        require(!current.expired()) { "连接码已过期" }
        require(packet.toString().length <= 4096)
        val key = invitationKey(current.code,store.libraryId)
        val clear = open(packet,key,"phone",JOIN)
        PersonalWire.fields(clear,"id","library","phone")
        val id = java.util.UUID.fromString(clear.getString("id")).toString()
        require(clear.getString("library") == store.libraryId.value)
        val phone = BlobHash(clear.getString("phone")).value
        val requestId = id + "/" + phone
        require(current.requestId == null || current.requestId == requestId) { "连接码已使用" }
        current.response?.let { return JSONObject(it) }
        val sequence = packet.getLong("sequence")
        // A retry of the same request id resumes the interrupted grant; only a new request
        // has to advance the JOIN window.
        if (current.requestId == null) {
            require(RelayWindow(store).accept("phone", "join", sequence)) { "relay.replay.dropped" }
        }
        val pairing = bindPhone(phone, key.library, current.replaceIdentity)
        // A grant write can fail after SQLite committed. Only this request may resume it.
        current.requestId = requestId
        authorize(Pairing(store.libraryId,phone,pairing.getString("key")).identity)
        val result = seal(JSONObject().put("id",id).put("pairing",pairing),key,"desktop",JOIN,sequence)
        current.response = result.toString()
        return result
    }

    fun finishInvitation(request: JoinRequest, reply: JSONObject, stillPaired: () -> Boolean): Pairing =
        finishInvitation(request, reply, {}, stillPaired)

    /** A native selection participant runs after authentication and before this library transaction commits. */
    fun finishInvitation(request: JoinRequest, reply: JSONObject, verifiedCommit: () -> Unit, stillPaired: () -> Boolean): Pairing {
        require(reply.toString().length <= 4096)
        val clear = open(reply,request.key,"desktop",JOIN)
        PersonalWire.fields(clear,"id","pairing")
        require(clear.getString("id") == request.id)
        return store.transaction {
            val pairing = saveDirectPairing(clear.getJSONObject("pairing"),request.key.library,request.phone,stillPaired)
            verifiedCommit()
            require(stillPaired()) { "配对提交身份已变化" }
            pairing
        }
    }

    data class ControlRequest internal constructor(val packet: JSONObject, internal val pairing: Pairing,
                                                   internal val id: String, internal val sequence: Long)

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
        val sequence = RelayWindow(store).next("phone", "control")
        val clear = JSONObject().put("id",id).put("expires",System.currentTimeMillis() + 120000L).put("payload",payload)
        return ControlRequest(seal(clear,pair,"phone",CONTROL,sequence),pair,id,sequence)
    }

    fun controlReply(request: ControlRequest, packet: JSONObject): JSONObject {
        require(packet.getLong("sequence") == request.sequence) { "控制回执序号不匹配" }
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
        val now = System.currentTimeMillis()
        require(expires in now..(now+180000L)) { "控制请求已过期，请检查两端时间" }
        // Claim before side effects. The persisted window is the only replay record.
        val sequence = packet.getLong("sequence")
        require(RelayWindow(store).accept("phone", "control", sequence)) { "relay.replay.dropped" }
        val reply = handle(pair.identity, clear.getJSONObject("payload"))
        return seal(JSONObject().put("id",id).put("payload",reply),pair,"desktop",CONTROL,sequence)
    }

    private fun cipher(mode: Int, pair: Pairing, direction: String, nonce: ByteArray, protocol: String,
                       sequence: Long): Cipher {
        require(nonce.size == 12)
        // High-entropy pairing material; independent keys for the two directions.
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
            updateAAD(java.nio.ByteBuffer.allocate(8).putLong(sequence).array())
        }
    }

    private fun seal(value: JSONObject, pair: Pairing, direction: String, protocol: String, sequence: Long): JSONObject {
        val bytes = value.toString().toByteArray(Charsets.UTF_8)
        if (protocol == CONTROL) require(bytes.size <= CONTROL_CLEAR_BYTES) { "控制报文过大" }
        val nonce = randomBytes(12)
        val body = cipher(Cipher.ENCRYPT_MODE, pair, direction, nonce, protocol, sequence).doFinal(bytes)
        val encoded = if (protocol==PART) Base64.getUrlEncoder().encodeToString(body) else encode(body)
        return JSONObject().put("protocol", protocol).put("nonce", encode(nonce)).put("body", encoded)
            .put("sequence", sequence)
    }

    private fun open(packet: JSONObject, pair: Pairing, direction: String, protocol: String): JSONObject {
        PersonalWire.fields(packet, "protocol", "nonce", "body", "sequence")
        require(packet.get("protocol") == protocol) { "需要加密的个人库交换" }
        val nonce = Base64.getDecoder().decode(packet.get("nonce") as String)
        val encoded = packet.get("body") as String
        if (protocol == CONTROL) require(encoded.length <= 4*((CONTROL_CLEAR_BYTES+16+2)/3)) { "控制报文过大" }
        if (protocol == PART) require(encoded.length < MAX_PART_PACKET)
        val body = (if (protocol==PART) Base64.getUrlDecoder() else Base64.getDecoder()).decode(encoded)
        val sequence = packet.getLong("sequence")
        val clear = cipher(Cipher.DECRYPT_MODE, pair, direction, nonce, protocol, sequence).doFinal(body)
        return JSONObject(String(clear, Charsets.UTF_8))
    }

    companion object {
        private const val CONTROL_CLEAR_BYTES = 12*1024*1024 + 4096
        const val MAX_PART_PACKET = 2 * 1024 * 1024
        private const val PART = "personal-original-v1"
        private const val CATALOG = "personal-catalog-v1"
        const val JOIN = "personal-invitation-v1"
        const val CONTROL = "workspace-control-sealed-v1"
        private val random = SecureRandom()
        private fun randomBytes(size: Int) = ByteArray(size).also(random::nextBytes)
        private fun encode(value: ByteArray) = Base64.getEncoder().encodeToString(value)
    }
}
