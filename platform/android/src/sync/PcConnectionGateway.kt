package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.PcTransportException
import com.mindtravel.reduction.runtime.api.pc.RelayCheck
import org.json.JSONObject
import java.io.File

/** Pairing over the relay. The long-lived key itself never leaves the personal library. */
interface RelayPairing {
    fun library(base: String, cancellation: CancelSignal?): String
    fun redeem(base: String, packet: JSONObject, cancellation: CancelSignal?): JSONObject
    fun remember(base: String, library: String)
}

/**
 * One paired computer. Every request first tries the saved direct address with its pinned host key,
 * and falls back to the relay when that address is not connected. Upper layers see one [PcGateway].
 */
class PcConnectionGateway(
    private val direct: PcGateway,
    private val identity: RelayIdentitySource,
    private val directory: RelayDirectory,
    transport: RelayTransport = HttpRelayTransport()
) : PcGateway, RelayPairing {
    private val relay = RelayPcGateway(identity, directory, transport)

    fun relaySelected(): Boolean = !directConnectedWhenDirectIsSaved() && relay.available()

    override fun profile(legacy: PcProfile): PcProfile =
        if (hasDirectAddress(legacy)) legacy
        else if (relay.available()) PcProfile.RELAY
        else legacy

    private fun hasDirectAddress(profile: PcProfile) = profile.host.isNotBlank() && profile.user.isNotBlank()

    private fun directUsable(profile: PcProfile, hostKey: String? = null): Boolean =
        profile != PcProfile.RELAY && hasDirectAddress(profile) && direct.isConnectedTo(profile) &&
            (hostKey == null || direct.pairedHostKey(profile) == hostKey)

    private fun directConnectedWhenDirectIsSaved(): Boolean =
        direct.isConnected()

    override fun transport(profile: PcProfile): String =
        if (directUsable(profile, direct.pairedHostKey(profile)) || !relay.available()) "ssh" else "relay"

    override fun pairedHostKey(profile: PcProfile): String? {
        if (profile != PcProfile.RELAY) {
            val key = direct.pairedHostKey(profile)
            if (key != null) return key
        }
        return relay.selected()?.identity?.library
    }

    /** A relay request may carry the saved direct pin as identity, or the relay library itself. */
    private fun relayHostKeyMatches(profile: PcProfile, hostKey: String): Boolean =
        relay.selected()?.identity?.library == hostKey ||
            (profile != PcProfile.RELAY && direct.pairedHostKey(profile) == hostKey)

    override fun isConnectedTo(profile: PcProfile): Boolean =
        if (profile == PcProfile.RELAY) relay.available()
        else direct.isConnectedTo(profile) || relay.available()

    override fun isConnected(): Boolean = direct.isConnected() || relay.available()

    override fun connect(profile: PcProfile) = connect(profile, CancelSignal())

    override fun connect(profile: PcProfile, cancellation: CancelSignal) {
        cancellation.ensureActive()
        if (profile == PcProfile.RELAY) {
            check(relay.available()) { "请重新扫码连接电脑" }
            return
        }
        if (!hasDirectAddress(profile)) {
            check(relay.available()) { "请重新扫码连接电脑" }
            return
        }
        try {
            direct.connect(profile, cancellation)
        } catch (error: Exception) {
            cancellation.ensureActive()
            if (!relay.available()) throw error
        }
        cancellation.ensureActive()
    }

    override fun confirmHostKey(profile: PcProfile, expected: String) = direct.confirmHostKey(profile, expected)
    override fun restoreHostKey(profile: PcProfile, key: String?) = direct.restoreHostKey(profile, key)
    override fun publicKey(): String = direct.publicKey()

    override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                  cancellation: CancelSignal?): String =
        executeRelayAware(profile, hostKey, command, input, cancellation).stdout

    override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                               cancellation: CancelSignal?): PcCommandResult =
        executeRelayAware(profile, hostKey, command, input, cancellation)

    private fun executeRelayAware(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                  cancellation: CancelSignal?): PcCommandResult {
        if (directUsable(profile, hostKey)) {
            try {
                return direct.executePinned(profile, hostKey, command, input, cancellation)
            } catch (error: PcTransportException) {
                cancellation?.ensureActive()
                if (error.mayHaveExecuted || !relay.available()) throw error
            } catch (error: java.util.concurrent.CancellationException) {
                throw error
            }
        }
        if (PhoneBackendEndpoint.isUpdateManifest(command)) {
            check(relayHostKeyMatches(profile, hostKey)) { "电脑配对已变化，请重新扫码" }
            val response = relay.manifest(cancellation)
            if (response.status == 404) return PcCommandResult(0, "\n404", "")
            if (response.status != 200) throw RelayException("更新检查失败（HTTP ${response.status}）")
            return PcCommandResult(0, response.body + "\n200", "")
        }
        val route = PhoneBackendEndpoint.relayAction(command.substringAfterLast(' '))
            ?: error("转接只支持个人库和工作区协议")
        check(relayHostKeyMatches(profile, hostKey)) { "电脑配对已变化，请重新扫码" }
        val payload = if (route == "health") null else JSONObject(input.toString(Charsets.UTF_8))
        val reply = relay.request(route, payload, cancellation)
        check(relayHostKeyMatches(profile, hostKey)) { "电脑配对已变化，请重新扫码" }
        return PcCommandResult(0, reply.toString(), "")
    }

    override fun receivePinned(profile: PcProfile, hostKey: String, command: String, destination: File,
                               append: Boolean, cancellation: CancelSignal?): PcCommandResult {
        if (directUsable(profile, hostKey)) {
            return direct.receivePinned(profile, hostKey, command, destination, append, cancellation)
        }
        val name = PhoneBackendEndpoint.updateFileName(command)
            ?: throw RelayException("转接只支持清单列出的更新文件")
        val offset = PhoneBackendEndpoint.updateFileOffset(command)
        check(relayHostKeyMatches(profile, hostKey)) { "电脑配对已变化，请重新扫码" }
        val response = relay.file(name, offset, destination, append, cancellation)
        return when (response.status) {
            200, 206 -> PcCommandResult(0, "", "")
            404, 416 -> PcCommandResult(22, "", "更新文件不存在")
            else -> throw RelayException("电脑更新服务不可用（HTTP ${response.status}）")
        }
    }

    override fun info(profile: PcProfile): PcInfo {
        if (directUsable(profile, direct.pairedHostKey(profile))) return direct.info(profile)
        val library = relay.selected()?.identity?.library ?: error("请重新扫码连接电脑")
        return PcInfo(hostname = "转接电脑", os = "Reduction 配对转接", hostKey = library, relay = RelayCheck())
    }

    override fun exec(profile: PcProfile, command: String): String {
        if (!directUsable(profile)) error("转接连接不支持直接命令")
        return direct.exec(profile, command)
    }

    override fun send(profile: PcProfile, command: String, input: ByteArray): String {
        if (!directUsable(profile)) error("转接连接不支持直接命令")
        return direct.send(profile, command, input)
    }

    override fun close() {
        direct.close()
    }

    /** Forgets the local pairing; the key and the desktop's allow list are removed separately. */
    fun removePairing() {
        directory.clear()
        identity.clear()
        runCatching { direct.close() }
    }

    override fun library(base: String, cancellation: CancelSignal?): String = relay.library(base, cancellation)
    override fun redeem(base: String, packet: JSONObject, cancellation: CancelSignal?): JSONObject =
        relay.redeem(base, packet, cancellation)
    override fun remember(base: String, library: String) = directory.save(RelayChoice(library, base))

    fun signatureKey(): ByteArray? = relay.signatureKey()

    fun pairingKeyAvailable(): Boolean = identity.current() != null
}
