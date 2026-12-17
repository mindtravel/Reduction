package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.data.storage.library.LibraryId
import com.mindtravel.reduction.data.sync.SealedPersonalExchange
import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.pc.PcCommandFailed
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.runtime.api.pc.PcTransportPhase
import com.mindtravel.reduction.runtime.api.pc.PhoneUpdateRoutes
import com.mindtravel.reduction.runtime.api.pc.RelayCheck
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.CancellationException

/** The existing connection profile names a directly paired computer; relay profiles carry no name. */
internal fun pairedComputerName(profile: PcProfile): String? = profile.host.trim().ifEmpty { null }

/**
 * The phone's one computer connection. A configured direct SSH route (local LAN or Tailscale)
 * is used when it works; otherwise the same sealed packets travel through the relay service.
 */
class ComputerGateway(
    private val ssh: PcGateway,
    private val relay: PhoneRelayClient,
    private val exchange: SealedPersonalExchange,
    private val phoneIdentity: () -> String,
) : PcGateway {
    internal var now: () -> Long = System::currentTimeMillis
    @Volatile private var directRetryAt = 0L
    override val requiresPairedHostKey: Boolean get() = ssh.requiresPairedHostKey

    fun profile(legacy: PcProfile): PcProfile =
        if (legacy.host.isNotBlank() && legacy.user.isNotBlank()) legacy else PROFILE

    fun pairedLibrary(): String? = exchange.pairedLibrary(phoneIdentity())?.value

    fun currentPairing(): SealedPersonalExchange.Pairing? {
        val phone = phoneIdentity()
        val library = exchange.pairedLibrary(phone) ?: return null
        return exchange.pairing(library, phone)
    }

    fun library(cancellation: CancelSignal? = null): String = relay.pairInfo(cancellation)

    fun redeem(packet: JSONObject, cancellation: CancelSignal? = null): PhoneRelayClient.Grant =
        relay.redeem(packet, cancellation)

    private fun credential(): String {
        val phone = phoneIdentity()
        val library = exchange.pairedLibrary(phone) ?: error("请先完成电脑连接")
        return requireNotNull(exchange.pairing(library, phone)).relayCredential()
    }

    override fun pairedHostKey(profile: PcProfile): String? =
        if (profile == PROFILE) pairedLibrary() else ssh.pairedHostKey(profile)

    override fun isConnectedTo(profile: PcProfile): Boolean =
        if (profile == PROFILE) pairedLibrary() != null
        else ssh.isConnectedTo(profile) || pairedLibrary() != null

    override fun isConnected(): Boolean = ssh.isConnected() || pairedLibrary() != null

    override fun connect(profile: PcProfile) = connect(profile, CancelSignal())

    override fun connect(profile: PcProfile, cancellation: CancelSignal) {
        cancellation.ensureActive()
        if (profile == PROFILE) {
            check(pairedLibrary() != null) { "请先扫码连接电脑" }
            return
        }
        if (!direct(profile)) return
        try {
            ssh.connect(profile, cancellation)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            cancellation.ensureActive()
            if (pairedLibrary() == null) throw error
            directLost()
        }
    }

    override fun confirmHostKey(profile: PcProfile, expected: String) {
        if (profile != PROFILE) ssh.confirmHostKey(profile, expected)
    }

    override fun restoreHostKey(profile: PcProfile, key: String?) {
        if (profile != PROFILE) ssh.restoreHostKey(profile, key)
    }

    override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                  cancellation: CancelSignal?): String {
        if (direct(profile)) {
            try {
                return ssh.sendToPinnedHost(profile, hostKey, command, input, cancellation)
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                cancellation?.ensureActive()
                if ((error !is PcTransportException && error !is PcCommandFailed) || pairedLibrary() == null) throw error
                if (error is PcTransportException) directLost()
            }
        }
        return relayCommand(command, input, cancellation)
    }

    /**
     * Whether to try the direct host first. After it could not be reached, a paired phone goes straight
     * to the relay for a while: otherwise every request pays for a connection that is known to fail.
     */
    private fun direct(profile: PcProfile): Boolean {
        if (profile == PROFILE) return false
        return pairedLibrary() == null || ssh.isConnectedTo(profile) || now() >= directRetryAt
    }

    private fun directLost() { directRetryAt = now() + DIRECT_RETRY }

    private fun relayCommand(command: String, input: ByteArray, cancellation: CancelSignal?): String {
        val url = command.substringAfterLast(' ')
        val route = PhoneBackendEndpoint.relayAction(url)
            ?: error("转接只支持个人库、工作区和更新协议")
        val packet = if (route == "health") null else JSONObject(input.toString(Charsets.UTF_8))
        val credential = if (route == "join" && exchange.pairedLibrary(phoneIdentity()) == null) null else credential()
        return relay.sync(route, credential, packet, cancellation).toString()
    }

    override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                               cancellation: CancelSignal?): PcCommandResult {
        if (direct(profile)) {
            try {
                val direct = ssh.executePinned(profile, hostKey, command, input, cancellation)
                // The direct host answered but its command failed, as when the computer behind it is gone:
                // the relay may still reach the computer.
                if (direct.exitCode == 0 || pairedLibrary() == null || !relayed(command)) return direct
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                cancellation?.ensureActive()
                if (error !is PcTransportException || pairedLibrary() == null) throw error
                directLost()
            }
        }
        if (command.contains(PhoneUpdateRoutes.MANIFEST)) return relayManifest(cancellation)
        return PcCommandResult(0, sendToPinnedHost(profile, hostKey, command, input, cancellation), "")
    }

    private fun relayed(command: String): Boolean = command.contains(PhoneUpdateRoutes.MANIFEST) ||
        PhoneBackendEndpoint.relayAction(command.substringAfterLast(' ')) != null

    private fun relayManifest(cancellation: CancelSignal?): PcCommandResult {
        val raw = try {
            relay.updateManifest(credential(), cancellation)
        } catch (error: CancellationException) {
            throw error
        } catch (error: IOException) {
            cancellation?.ensureActive()
            throw PcTransportException(PcTransportPhase.CHANNEL, false, "电脑连接中断，请重试", error)
        }
        val text = String(raw.body, Charsets.UTF_8)
        return when (raw.status) {
            200 -> PcCommandResult(0, text + "\n200", "")
            404 -> PcCommandResult(0, "\n404", "")
            401, 403 -> throw PcTransportException(PcTransportPhase.CHANNEL, false, "电脑配对已失效，请重新扫码连接")
            426 -> throw PcTransportException(PcTransportPhase.CHANNEL, false, "版本过旧，请同时升级电脑、服务器和手机上的 Reduction")
            503 -> throw PcTransportException(PcTransportPhase.CHANNEL, false, "电脑暂时不可用")
            else -> PcCommandResult(0, text + "\n${raw.status}", "")
        }
    }

    override fun receivePinned(profile: PcProfile, hostKey: String, command: String, destination: File,
                               append: Boolean, cancellation: CancelSignal?): PcCommandResult {
        if (direct(profile)) {
            try {
                val direct = ssh.receivePinned(profile, hostKey, command, destination, append, cancellation)
                if (direct.exitCode == 0 || pairedLibrary() == null) return direct
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                cancellation?.ensureActive()
                if (error !is PcTransportException || pairedLibrary() == null) throw error
                directLost()
            }
        }
        return relayDownload(command, destination, append, cancellation)
    }

    private fun relayDownload(command: String, destination: File, append: Boolean,
                              cancellation: CancelSignal?): PcCommandResult {
        val name = Regex("name=([A-Za-z0-9._-]+)").find(command)?.groupValues?.get(1)
            ?: return PcCommandResult(22, "", "")
        val requested = Regex(" -r (\\d+)-").find(command)?.groupValues?.get(1)?.toLong() ?: 0L
        val existing = if (append && destination.isFile) destination.length() else 0L
        var start = maxOf(requested, existing)
        destination.parentFile?.mkdirs()
        var output: FileOutputStream? = null
        try {
            output = FileOutputStream(destination, append || start > 0)
            while (true) {
                cancellation?.ensureActive()
                val end = start + CHUNK_SIZE - 1
                val raw = relay.updateFileChunk(credential(), name, start, end, cancellation)
                if (raw.status == 404 || raw.status == 416) return PcCommandResult(22, "", "")
                if (raw.status == 401 || raw.status == 403) {
                    throw PcTransportException(PcTransportPhase.CHANNEL, false, "电脑配对已失效，请重新扫码连接")
                }
                if (raw.status == 426) {
                    throw PcTransportException(PcTransportPhase.CHANNEL, false, "版本过旧，请同时升级电脑、服务器和手机上的 Reduction")
                }
                if (raw.status == 503) {
                    throw PcTransportException(PcTransportPhase.CHANNEL, false, "电脑暂时不可用")
                }
                if (raw.status != 200 && raw.status != 206) {
                    throw PcTransportException(PcTransportPhase.CHANNEL, true, "更新文件读取失败（HTTP ${raw.status}）")
                }
                if (raw.body.isNotEmpty()) {
                    output.write(raw.body)
                    output.flush()
                    output.fd.sync()
                }
                val next = start + raw.body.size
                if (raw.status == 200 || raw.body.isEmpty()) return PcCommandResult(0, "", "")
                val total = raw.headers.entries.firstOrNull { it.key.equals("Content-Range", true) }?.value
                    ?.let { Regex("bytes \\d+-\\d+/(\\d+)").find(it)?.groupValues?.get(1)?.toLongOrNull() }
                if (total != null && next >= total) return PcCommandResult(0, "", "")
                start = next
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: PcTransportException) {
            cancellation?.ensureActive()
            throw error
        } catch (error: Exception) {
            cancellation?.ensureActive()
            throw PcTransportException(PcTransportPhase.CHANNEL, true, "更新中继连接中断，请重新连接电脑", error)
        } finally {
            runCatching { output?.close() }
        }
    }

    override fun info(profile: PcProfile): PcInfo {
        if (profile != PROFILE) return ssh.info(profile)
        val library = pairedHostKey(PROFILE) ?: error("请先扫码连接电脑")
        return PcInfo(hostname = "电脑", os = "Reduction 转接", hostKey = library, relay = RelayCheck())
    }

    override fun exec(profile: PcProfile, command: String): String {
        if (profile == PROFILE) error("转接只支持个人库、工作区和更新协议")
        return ssh.exec(profile, command)
    }

    override fun send(profile: PcProfile, command: String, input: ByteArray): String =
        if (profile == PROFILE) relayCommand(command, input, null) else ssh.send(profile, command, input)

    override fun send(profile: PcProfile, command: String, input: ByteArray, cancellation: CancelSignal): String =
        if (profile == PROFILE) relayCommand(command, input, cancellation) else ssh.send(profile, command, input, cancellation)

    override fun publicKey(): String = ssh.publicKey()

    override fun close() = ssh.close()

    companion object {
        val PROFILE = PcProfile("", 443, "reduction-sync")
        private const val DIRECT_RETRY = 60_000L
        private const val CHUNK_SIZE = 512 * 1024L
    }
}
