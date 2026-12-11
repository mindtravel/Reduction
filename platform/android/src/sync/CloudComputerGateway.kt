package com.mindtravel.reduction.platform.android.sync

import com.mindtravel.reduction.plugin.standard.settings.account.CloudPairingClient
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.pc.PcCommandResult
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcInfo
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import com.mindtravel.reduction.runtime.api.pc.RelayCheck
import android.content.Context
import org.json.JSONObject
import java.util.concurrent.CancellationException

/**
 * The account-free cloud transport. The phone sends a sealed JOIN packet through the relay;
 * the desktop validates the invitation code before the relay token is issued. All
 * personal-library packets remain end-to-end encrypted.
 */
class CloudComputerGateway(
    context: Context,
    private val ssh: PcGateway,
    private val client: CloudPairingClient,
    private val session: CloudPairingSession = CloudPairingSession(context)
) : PcGateway by ssh {
    private data class Selection(val token: String, val library: String, val expiresAt: Long)
    private val lock = Any()
    private var selected: Selection? = null
    private val pairings = mutableSetOf<PairingScope>()

    init { selected = session.load()?.let { Selection(it.token, it.library, it.expiresAt) } }

    val isCloudSelected: Boolean get() = synchronized(lock) { selected != null && selected!!.expiresAt > System.currentTimeMillis() }
    fun profile(legacy: PcProfile): PcProfile = if (isCloudSelected) PROFILE else legacy

    override fun pairedHostKey(profile: PcProfile): String? =
        if (profile != PROFILE) ssh.pairedHostKey(profile)
        else synchronized(lock) { selected?.takeIf { it.expiresAt > System.currentTimeMillis() }?.library }

    override fun isConnectedTo(profile: PcProfile): Boolean =
        if (profile != PROFILE) ssh.isConnectedTo(profile) else pairedHostKey(profile) != null

    override fun isConnected(): Boolean = if (isCloudSelected) isConnectedTo(PROFILE) else ssh.isConnected()

    override fun connect(profile: PcProfile) {
        if (profile == PROFILE) check(isCloudSelected) { "请重新扫码连接电脑" }
        else ssh.connect(profile)
    }

    override fun connect(profile: PcProfile, cancellation: CancelSignal) {
        cancellation.ensureActive()
        if (profile == PROFILE) check(isCloudSelected) { "请重新扫码连接电脑" }
        else ssh.connect(profile, cancellation)
        cancellation.ensureActive()
    }

    override fun restoreHostKey(profile: PcProfile, key: String?) {
        if (profile != PROFILE) ssh.restoreHostKey(profile, key)
    }

    override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                  cancellation: CancelSignal?): String {
        if (profile != PROFILE) return ssh.sendToPinnedHost(profile, hostKey, command, input, cancellation)
        cancellation?.ensureActive()
        val chosen = synchronized(lock) { selected } ?: error("请重新扫码连接电脑")
        check(chosen.library == hostKey) { "电脑配对已变化，请重新扫码" }
        val route = PhoneBackendEndpoint.relayAction(command.substringAfterLast(' '))
            ?: error("云端配对只支持个人库和工作区协议")
        val payload = if (route == "health") null else JSONObject(input.toString(Charsets.UTF_8))
        return client.relay(route, chosen.token, payload, cancellation).also {
            cancellation?.ensureActive()
            check(pairedHostKey(PROFILE) == hostKey) { "电脑配对已变化，请重新扫码" }
        }.toString()
    }

    override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                               cancellation: CancelSignal?): PcCommandResult =
        PcCommandResult(0, sendToPinnedHost(profile, hostKey, command, input, cancellation), "")

    override fun info(profile: PcProfile): PcInfo {
        if (profile != PROFILE) return ssh.info(profile)
        val library = pairedHostKey(PROFILE) ?: error("请重新扫码连接电脑")
        return PcInfo(hostname = "云端配对电脑", os = "Reduction 配对中继", hostKey = library, relay = RelayCheck())
    }

    override fun exec(profile: PcProfile, command: String): String {
        if (profile == PROFILE) error("云端配对只支持个人库同步")
        return ssh.exec(profile, command)
    }

    override fun watchUpdates(profile: PcProfile, manifestUrl: String, onLine: (String) -> Unit): AutoCloseable {
        if (profile == PROFILE) return AutoCloseable {}
        return ssh.watchUpdates(profile, manifestUrl, onLine)
    }

    override fun publicKey(): String = ssh.publicKey()

    override fun close() = ssh.close()

    fun selectSsh() {
        synchronized(lock) { selected = null }
        session.clear()
    }

    internal fun library(cancellation: CancelSignal): String {
        cancellation.ensureActive()
        return client.library(cancellation).also { cancellation.ensureActive() }
    }

    /** Starts one sealed join attempt. The selection is only durable after the desktop reply commits. */
    internal fun pairing(packet: JSONObject, cancellation: CancelSignal, stillCurrent: () -> Boolean): PairingScope {
        cancellation.ensureActive()
        val grant = client.redeem(packet, cancellation)
        val scope = synchronized(lock) {
            if (!stillCurrent()) throw CancellationException("连接操作已变化")
            PairingScope(grant.token, grant.library, System.currentTimeMillis() + grant.expiresIn * 1_000,
                grant.reply, cancellation, stillCurrent).also { pairings += it }
        }
        return try { scope.ensureActive(); scope } catch (failure: Throwable) { scope.close(); throw failure }
    }

    internal inner class PairingScope internal constructor(
        private val token: String,
        val library: String,
        private val expiresAt: Long,
        val reply: JSONObject,
        private val caller: CancelSignal,
        private val stillCurrent: () -> Boolean
    ) : AutoCloseable {
        private val signal = CancelSignal()
        private var expected: Selection? = null
        private val subscription = caller.onCancel(signal::cancel)

        internal fun ensureActive() {
            signal.ensureActive()
            val valid = synchronized(lock) { this in pairings && stillCurrent() }
            if (!valid) {
                signal.cancel()
                throw CancellationException("云端配对操作已停止或变化，旧回执已废弃")
            }
        }

        fun <T> commit(transaction: (() -> Unit) -> T): T {
            ensureActive()
            val value = synchronized(lock) {
                val selection = Selection(token, library, expiresAt)
                try {
                    transaction {
                        ensureActive()
                        expected = selection
                        selected = selection
                        session.save(token, library, expiresAt)
                        ensureActive()
                    }.also {
                        check(expected === selection) { "云端配对未保存电脑选择" }
                    }
                } catch (failure: Throwable) {
                    if (selected === selection) selected = null
                    session.clear()
                    throw failure
                }
            }
            return value
        }

        override fun close() {
            synchronized(lock) { pairings.remove(this) }
            subscription.close()
            signal.cancel()
        }
    }

    companion object {
        val PROFILE = PcProfile("cloud-computer.invalid", 443, "reduction-sync")
    }
}
