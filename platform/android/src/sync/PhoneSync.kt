package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.RelayCheck
import com.mindtravel.reduction.runtime.api.materials.BlobHash
import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.sync.PersonalExchange
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.data.sync.PersonalWire
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock

class PhoneSync internal constructor(
    private val sync: SealedPersonalExchange,
    private val pcGateway: PcGateway,
    private val settings: SettingsGateway,
    private val scope: CoroutineScope,
    private val onApplied: (PersonalExchange.Applied) -> Unit = {},
    private val reconnect: (PcProfile) -> Unit = {},
    private val profileRevision: () -> Long = { 0L },
    private val onLibraryStateChanged: () -> Unit = {},
    private val onLibraryProgressChanged: () -> Unit = {},
    private val endpoints: PhoneBackendSelection? = null,
    private val computer: ComputerGateway? = null,
    /** A message waits for the computer's answer: look again soon instead of at the usual interval. */
    private val awaitingReply: () -> Boolean = { false },
) {
    private enum class LibraryState(val wire: String) {
        WAITING("waiting"), PAIRING_REQUIRED("pairing-required"), SYNCING("syncing"), SYNCED("synced"), RETRY("retry")
    }
    private data class LibraryStatus(
        val revision: Long,
        val state: LibraryState,
        val progress: SealedPersonalExchange.DownloadProgress? = null
    )

    @Volatile private var libraryStatus = LibraryStatus(0, LibraryState.WAITING)
    private var worker: Job? = null
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private val merging = ThreadLocal<Boolean>()
    private val exchangeLock = ReentrantLock()

    /** Something changed here: the computer is told shortly, once things have settled. */
    fun changed() {
        // What the exchange itself writes is not news for the computer.
        if (merging.get() != true) changes.trySend(Unit)
    }

    private fun currentLibraryStatus(): LibraryStatus = libraryStatus.let { status ->
        val revision = profileRevision()
        status.takeIf { it.revision == revision } ?: LibraryStatus(revision, LibraryState.WAITING)
    }

    fun libraryState(): String = currentLibraryStatus().state.wire

    /** The personal library is exchanging with a connected computer: the conversation goes there. */
    fun reachable(): Boolean = currentLibraryStatus().state.let { it == LibraryState.SYNCED || it == LibraryState.SYNCING } &&
        pcGateway.isConnectedTo(configuredProfile())

    fun libraryStatusJson(): String = currentLibraryStatus().let { status ->
        JSONObject().put("state", status.state.wire).apply {
            status.progress?.let {
                put("verifiedOriginals", it.verifiedOriginals)
                put("totalOriginals", it.totalOriginals)
            }
        }.toString()
    }

    fun pcProfileChanged() {
        setLibraryState(profileRevision(), LibraryState.WAITING)
        changed()
    }

    private fun setLibraryState(
        revision: Long,
        state: LibraryState,
        progress: SealedPersonalExchange.DownloadProgress? = null
    ) {
        val before = libraryStatus
        val status = LibraryStatus(revision, state, progress)
        if (revision != profileRevision() || status == before) return
        libraryStatus = status
        if (before.revision != revision || before.state != state) runCatching(onLibraryStateChanged)
        else runCatching(onLibraryProgressChanged)
    }

    @Synchronized fun start() {
        if (worker?.isActive == true) return
        worker = scope.launch(Dispatchers.IO) {
            var lastReconnect: Long? = null
            while (isActive) {
                val wait = try {
                    val profile = configuredProfile()
                    val more = exchange(profile)
                    val lost = profile != ComputerGateway.PROFILE && !pcGateway.isConnectedTo(profile) &&
                        profile.host.isNotBlank() && profile.user.isNotBlank()
                    if (lost) {
                        val now = System.nanoTime()
                        val previous = lastReconnect
                        if (previous == null || now - previous >= RECONNECT_MS * 1_000_000) {
                            lastReconnect = now
                            reconnect(profile)
                        }
                    }
                    when {
                        more -> SETTLE_MS
                        lost -> RECONNECT_MS
                        runCatching(awaitingReply).getOrDefault(false) -> SETTLE_MS
                        else -> EVERY_MS
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    Logs.add("Sync connection check failed: ${error.javaClass.simpleName}")
                    EVERY_MS
                }
                if (withTimeoutOrNull(wait) { changes.receive(); true } == true) {
                    delay(SETTLE_MS)
                    changes.tryReceive()
                }
            }
        }
    }

    private fun exchange(profile: PcProfile): Boolean {
        if (!pcGateway.isConnectedTo(profile)) {
            if (configuredProfile() == profile) setLibraryState(profileRevision(), LibraryState.WAITING)
            return false
        }
        val more = try {
            exchangeWith(profile)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (t: Exception) {
            Logs.add("Sync failed: ${t.message}")
            false
        }
        return more
    }

    private fun sshProfile(): PcProfile = settings.load().let { PcProfile(it.pcHost,it.pcPort,it.pcUser) }
    private fun configuredProfile(): PcProfile = sshProfile().let { computer?.profile(it) ?: it }

    private fun healthyLibrary(profile: PcProfile, hostKey: String, cancellation: CancelSignal? = null): LibraryId {
        val json = send(profile, hostKey, PhoneBackendRoute.HEALTH, byteArrayOf(), cancellation)
        return libraryFromHealth(json)
    }

    private fun libraryFromHealth(json: JSONObject): LibraryId {
        require(json.keys().asSequence().toSet() == setOf("protocol", "library") &&
            json.get("protocol") == PersonalWire.PROTOCOL) { "请升级手机和电脑上的 Reduction" }
        return LibraryId(json.get("library") as String)
    }

    private var retryJoin: Pair<String,SealedPersonalExchange.JoinRequest>? = null

    private fun awaitJoinTurn(cancellation: CancelSignal, stillCurrent: () -> Boolean) {
        try {
            while (true) {
                cancellation.ensureActive()
                if (!stillCurrent()) throw CancellationException("连接操作已变化")
                if (exchangeLock.tryLock(50, TimeUnit.MILLISECONDS)) return
            }
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("连接排队已取消").apply { initCause(interrupted) }
        }
    }

    /** Scan/paste the desktop code through the relay. The desktop validates the code before the pairing key is issued. */
    fun joinRelay(code: String, stillCurrent: () -> Boolean = { true }, cancellation: CancelSignal = CancelSignal()) {
        awaitJoinTurn(cancellation, stillCurrent)
        try {
            cancellation.ensureActive()
            if (!stillCurrent()) throw CancellationException("连接操作已变化")
            val gateway = requireNotNull(computer) { "当前版本不支持扫码连接" }
            val revision = profileRevision()
            try {
                fun connected() = !cancellation.isCancelled && stillCurrent() && profileRevision() == revision
                val library = LibraryId(gateway.library(cancellation))
                cancellation.ensureActive(); check(connected()) { "配对连接已变化" }
                val phone = BlobHash.of(pcGateway.publicKey().trim().toByteArray(Charsets.UTF_8)).value
                sync.pairing(library, phone)
                val attempt = BlobHash.of((code + "|" + library.value + "|" + phone).toByteArray(Charsets.UTF_8)).value
                val request = retryJoin?.takeIf { it.first == attempt }?.second
                    ?: sync.requestInvitation(code, library, phone)
                retryJoin = attempt to request
                cancellation.ensureActive(); check(connected()) { "配对连接已变化" }
                val grant = gateway.redeem(request.packet, cancellation)
                require(grant.library == library.value) { "电脑个人库与配对连接码不一致" }
                cancellation.ensureActive(); check(connected()) { "配对连接已变化" }
                sync.finishInvitation(request, grant.reply, ::connected)
                retryJoin = null
                check(connected()) { "配对连接已变化" }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw IllegalStateException("未能完成配对。请核对电脑上五分钟内生成的连接码。", error)
            }
            if (!cancellation.isCancelled && stillCurrent()) {
                setLibraryState(revision, LibraryState.SYNCING)
                changed()
            }
        } finally { exchangeLock.unlock() }
    }

    fun joinWithCode(code: String, sshRoute: PcProfile? = null,
                     stillCurrent: () -> Boolean = { true }, cancellation: CancelSignal = CancelSignal()) {
        awaitJoinTurn(cancellation, stillCurrent)
        try {
            cancellation.ensureActive()
            if (!stillCurrent()) throw CancellationException("连接操作已变化")
            val revision = profileRevision()
            val profile = sshRoute ?: sshProfile()
            require(profile != ComputerGateway.PROFILE) { "请选择正确的电脑连接方式" }
            val key = requireNotNull(pcGateway.pairedHostKey(profile)) { "请先连接电脑并核对 SSH 指纹" }
            fun connected() = !cancellation.isCancelled && stillCurrent() && profileRevision() == revision &&
                (sshRoute != null || sshProfile() == profile) && pcGateway.isConnectedTo(profile) &&
                pcGateway.pairedHostKey(profile) == key
            check(connected()) { "请先连接电脑" }
            try {
                val health = send(profile, key, PhoneBackendRoute.HEALTH, byteArrayOf(), cancellation, joining = true)
                cancellation.ensureActive(); check(connected()) { "配对连接已变化" }
                val library = libraryFromHealth(health)
                val phone = BlobHash.of(pcGateway.publicKey().trim().toByteArray(Charsets.UTF_8)).value
                sync.pairing(library, phone) // Reject an existing binding to a different desktop.
                val attempt = BlobHash.of((code + "|" + library.value + "|" + phone + "|" + key).toByteArray(Charsets.UTF_8)).value
                val request = retryJoin?.takeIf { it.first == attempt }?.second ?: sync.requestInvitation(code, library, phone)
                retryJoin = attempt to request
                cancellation.ensureActive(); check(connected()) { "配对连接已变化" }
                val reply = send(profile, key, PhoneBackendRoute.JOIN, request.packet.toString().toByteArray(Charsets.UTF_8), cancellation, joining = true)
                sync.finishInvitation(request, reply, ::connected)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                throw IllegalStateException("未能完成连接。请核对两端版本和 SSH 连接，再粘贴电脑上五分钟内生成的连接码。", error)
            }
            retryJoin = null
            if (!cancellation.isCancelled && stillCurrent()) {
                setLibraryState(revision, LibraryState.SYNCING)
                changed()
            }
        } finally { exchangeLock.unlock() }
    }

    /** AF04/AF05: a returned transfer committed originals; `more` is not a success flag. */
    internal fun synchronizeAttachments(profile: PcProfile, hostKey: String, peer: String, cancellation: CancelSignal) {
        exchangeWith(profile, cancellation, hostKey, peer)
        cancellation.ensureActive()
    }

    internal fun exchangeWith(profile: PcProfile, cancellation: CancelSignal? = null,
                              expectedHostKey: String? = null, expectedPeer: String? = null): Boolean {
        val queuedRevision = profileRevision()
        if (cancellation == null) exchangeLock.lock() else awaitJoinTurn(cancellation) {
            profileRevision() == queuedRevision && configuredProfile() == profile && pcGateway.isConnectedTo(profile) &&
                pcGateway.pairedHostKey(profile) == expectedHostKey
        }
        try {
            cancellation?.ensureActive()
            val revision = profileRevision()
            val hostKey = pcGateway.pairedHostKey(profile)
            if (expectedPeer != null) check(hostKey != null && hostKey == expectedHostKey) { "附件同步的配对电脑已变化" }
            if (hostKey == null) return false
            val phone = BlobHash.of(pcGateway.publicKey().trim().toByteArray(Charsets.UTF_8)).value
            fun stillPaired() = cancellation?.isCancelled != true && profileRevision() == revision && configuredProfile() == profile &&
                pcGateway.isConnectedTo(profile) && pcGateway.pairedHostKey(profile) == hostKey &&
                (expectedPeer == null || sync.controlPairing(phone)?.identity == expectedPeer)
            if (!stillPaired()) {
                check(expectedPeer == null) { "附件同步的个人库配对已变化" }
                return false
            }
            return try {
                val library = healthyLibrary(profile, hostKey, cancellation)
                val pairing = sync.pairing(library, phone) ?: run {
                    check(expectedPeer == null) { "附件同步需要原来的个人库配对" }
                    if (profile.syncOnly) {
                        setLibraryState(revision, LibraryState.PAIRING_REQUIRED)
                        return false
                    }
                    val request = JSONObject().put("library", library.value).put("phone", phone)
                    val response = send(profile, hostKey, PhoneBackendRoute.PAIR, request.toString().toByteArray(Charsets.UTF_8), cancellation)
                    sync.saveDirectPairing(response, library, phone, ::stillPaired)
                }
                check(stillPaired()) { "配对电脑已变化" }
                setLibraryState(revision, LibraryState.SYNCING)
                merging.set(true)
                val applied = sync.transfer(pairing, ::stillPaired, onProgress = { progress ->
                    if (stillPaired()) setLibraryState(revision, LibraryState.SYNCING, progress)
                }) { packet, part ->
                    val route = if (part) PhoneBackendRoute.PARTS else PhoneBackendRoute.EXCHANGE
                    send(profile, hostKey, route, packet.toString().toByteArray(Charsets.UTF_8), cancellation)
                }
                applied.traffic?.let { Logs.add(it.toString()) }
                cancellation?.ensureActive()
                check(stillPaired()) { "附件同步完成前配对已变化" }
                if (applied.changed) runCatching { onApplied(applied) }.onFailure {
                    if (it is CancellationException) throw it
                    Logs.add("Committed personal library refresh failed: ${it.javaClass.simpleName}")
                }
                if (stillPaired()) setLibraryState(revision, if (applied.more) LibraryState.SYNCING else LibraryState.SYNCED)
                applied.more
            } catch (cancelled: CancellationException) {
                setLibraryState(revision, LibraryState.WAITING)
                throw cancelled
            } catch (error: Exception) {
                setLibraryState(revision, LibraryState.RETRY)
                throw error
            } finally { merging.remove() }
        } finally { exchangeLock.unlock() }
    }

    fun verifyRelay(profile: PcProfile): RelayCheck {
        val hostKey = requireNotNull(pcGateway.pairedHostKey(profile)) { "请先核对 SSH 主机配对" }
        healthyLibrary(profile, hostKey)
        return RelayCheck()
    }

    private fun send(profile: PcProfile, hostKey: String, route: PhoneBackendRoute, input: ByteArray, cancellation: CancelSignal? = null,
                     joining: Boolean = false): JSONObject {
        cancellation?.ensureActive()
        // An invitation may name a new profile before the user commits that selection.
        val selected = if (joining) null else endpoints?.select(profile, hostKey, cancellation)
        val command = (selected?.endpoint ?: PhoneBackendEndpoint.configured).command(route)
        try {
            val output = pcGateway.sendToPinnedHost(profile, hostKey, command, input, cancellation)
            cancellation?.ensureActive()
            check(selected == null || endpoints!!.current(selected)) { "同步连接或个人库已变化" }
            return parseReply(output)
        } catch (error: Exception) {
            if (selected != null) endpoints?.invalidate()
            throw error
        }
    }

    private fun parseReply(output: String): JSONObject {
        check(output.trimStart().startsWith("{")) { "电脑没有返回个人库回执，请确认两端已升级" }
        val reply = JSONObject(output)
        check(!reply.has("error")) { reply.optString("error") }
        return reply
    }

    private companion object {
        const val SETTLE_MS = 2_500L
        const val RECONNECT_MS = 15_000L
        const val EVERY_MS = 60_000L
    }
}
