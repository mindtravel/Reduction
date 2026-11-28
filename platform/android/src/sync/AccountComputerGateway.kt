package com.mindtravel.reduction.feature.sync

import android.content.Context
import android.content.SharedPreferences
import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.account.AccountDeviceClient
import com.mindtravel.reduction.hardware.pc.PcGateway
import com.mindtravel.reduction.hardware.pc.PcProfile
import com.mindtravel.reduction.hardware.pc.PcCommandResult
import org.json.JSONObject
import java.util.concurrent.CancellationException

/** Bridges only the sealed computer protocols. SSH remains a separate explicit route. */
class AccountComputerGateway internal constructor(private val choices: SharedPreferences,
    private val ssh: PcGateway, private val account: AccountDeviceClient) : PcGateway by ssh {
    constructor(context: Context, ssh: PcGateway, account: AccountDeviceClient) :
        this(context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE), ssh, account)
    private data class Session(val owner: String, val generation: Long, val cancellation: CancelSignal)
    private val sessionLock = Any()
    private var generation = 0L
    private var activeSession: Session? = null
    private var pairingGeneration = 0L
    private var selectionRevision = 0L
    private val pairings = mutableSetOf<PairingScope>()
    val selected: Boolean get() = choices.contains(OWNER)
    fun profile(legacy: PcProfile): PcProfile = if (selected) PROFILE else legacy
    fun currentAccount(): String? = account.sessionOwner()
    fun select(owner: String) {
        var retired: Session? = null
        var retiredPairings = emptyList<PairingScope>()
        try {
            synchronized(sessionLock) {
                check(currentAccount() == owner) { "账户登录已变化" }
                selectionRevision++
                retired = retireLocked()
                retiredPairings = retirePairingsLocked()
                check(choices.edit().putString(OWNER, owner).commit()) { "无法保存电脑连接方式" }
            }
        } finally { retired?.cancellation?.cancel(); retiredPairings.forEach { it.close() } }
    }
    fun selectSsh() {
        var retired: Session? = null
        var retiredPairings = emptyList<PairingScope>()
        try {
            synchronized(sessionLock) {
                selectionRevision++
                retired = retireLocked()
                retiredPairings = retirePairingsLocked()
                if (selected) check(choices.edit().remove(OWNER).commit()) { "无法保存电脑连接方式" }
            }
        } finally { retired?.cancellation?.cancel(); retiredPairings.forEach { it.close() } }
    }

    override fun pairedHostKey(profile: PcProfile): String? =
        if (profile != PROFILE) ssh.pairedHostKey(profile)
        else choices.getString(OWNER, null)?.takeIf { currentAccount() == it }

    override fun isConnectedTo(profile: PcProfile): Boolean =
        if (profile != PROFILE) ssh.isConnectedTo(profile) else currentSession() != null

    override fun isConnected(): Boolean = if (selected) isConnectedTo(PROFILE) else ssh.isConnected()

    override fun connect(profile: PcProfile) = connect(profile, CancelSignal())

    override fun connect(profile: PcProfile, cancellation: CancelSignal) {
        cancellation.ensureActive()
        if (profile != PROFILE) {
            retireSession()
            ssh.connect(profile, cancellation)
        } else {
            var retired: Session? = null
            var published: Session? = null
            try {
                synchronized(sessionLock) {
                    cancellation.ensureActive()
                    val owner = checkNotNull(pairedHostKey(profile)) { "请重新登录已配对的账户" }
                    if (activeSession?.let { it.owner == owner && !it.cancellation.isCancelled } != true) {
                        retired = retireLocked()
                        published = Session(owner, generation, CancelSignal()).also { activeSession = it }
                    }
                }
                retired?.cancellation?.cancel()
                cancellation.ensureActive()
            } catch (failure: Exception) {
                if (cancellation.isCancelled) {
                    val ownSession = published
                    val rollback = synchronized(sessionLock) {
                        if (ownSession != null && activeSession === ownSession) retireLocked() else null
                    }
                    rollback?.cancellation?.cancel()
                    cancellation.ensureActive()
                }
                throw failure
            }
        }
    }

    private fun retireLocked(): Session? = activeSession.also { generation++; activeSession = null }

    private fun retireSession() { synchronized(sessionLock) { retireLocked() }?.cancellation?.cancel() }

    private fun currentSession(): Session? {
        var retired: Session? = null
        val current = synchronized(sessionLock) {
            activeSession?.takeIf { it.owner == pairedHostKey(PROFILE) && !it.cancellation.isCancelled }
                .also { if (it == null && activeSession != null) retired = retireLocked() }
        }
        retired?.cancellation?.cancel()
        return current
    }

    private fun ensureCurrent(session: Session) {
        session.cancellation.ensureActive()
        if (currentSession() !== session) throw CancellationException("账户电脑连接已停止或变化，旧请求结果已废弃")
    }

    override fun close() {
        val retired = synchronized(sessionLock) { retireLocked() to retirePairingsLocked() }
        retired.first?.cancellation?.cancel(); retired.second.forEach { it.close() }
        ssh.close()
    }

    private fun retirePairingsLocked(): List<PairingScope> {
        pairingGeneration++
        return pairings.toList().also { pairings.clear() }
    }

    /** Explicit invitation entry. It grants only health/join and never selects or enables a transport. */
    internal fun pairing(owner: String, cancellation: CancelSignal, stillCurrent: () -> Boolean): PairingScope {
        cancellation.ensureActive()
        val scope = synchronized(sessionLock) {
            if (!stillCurrent()) throw CancellationException("连接操作已变化")
            check(currentAccount() == owner) { "账户登录已变化" }
            PairingScope(owner, pairingGeneration, selectionRevision, choices.getString(OWNER, null), stillCurrent).also { pairings += it }
        }
        val subscription = cancellation.onCancel(scope.signal::cancel)
        synchronized(sessionLock) {
            if (scope in pairings) scope.caller = subscription else subscription.close()
        }
        try { scope.ensureActive(); return scope } catch (failure: Throwable) { scope.close(); throw failure }
    }

    internal inner class PairingScope internal constructor(
        private val owner: String, private val epoch: Long, private val selectionEpoch: Long, private val previousOwner: String?,
        private val stillCurrent: () -> Boolean
    ) : AutoCloseable {
        internal val signal = CancelSignal()
        internal var caller: AutoCloseable? = null
        private var expectedOwner = previousOwner

        internal fun ensureActive() {
            signal.ensureActive()
            val valid = synchronized(sessionLock) {
                this in pairings && epoch == pairingGeneration && currentAccount() == owner &&
                    choices.getString(OWNER, null) == expectedOwner && stillCurrent()
            }
            if (!valid) {
                signal.cancel()
                throw CancellationException("账户配对操作已停止或变化，旧回执已废弃")
            }
        }

        fun health(): String = request("health", null)
        fun join(packet: JSONObject): String = request("join", packet)
        private fun request(route: String, packet: JSONObject?): String {
            ensureActive()
            try { return account.relay(route, owner, packet, signal).also { ensureActive() }.toString() }
            catch (failure: Exception) { ensureActive(); throw failure }
        }

        /** The participant runs only after the sealed reply is validated, inside the library transaction. */
        fun <T> commit(transaction: (() -> Unit) -> T): T {
            var retired: Session? = null
            var retiredPairings = emptyList<PairingScope>()
            try {
                return synchronized(sessionLock) {
                    ensureActive()
                    var touched = false
                    try {
                        val result = transaction {
                            ensureActive()
                            check(!touched) { "配对选择已写入" }
                            touched = true
                            expectedOwner = owner
                            check(choices.edit().putString(OWNER, owner).commit()) { "无法保存电脑连接方式" }
                            ensureActive()
                        }
                        check(touched) { "配对事务未保存连接方式" }
                        selectionRevision++
                        retired = retireLocked()
                        retiredPairings = retirePairingsLocked()
                        result
                    } catch (failure: Throwable) {
                        // Preferences and SQLite are distinct stores. On a failed library commit,
                        // restore only this operation's selection; never overwrite a newer action.
                        if (touched && selectionEpoch == selectionRevision && choices.getString(OWNER, null) == owner) {
                            runCatching {
                                val edit = choices.edit()
                                if (previousOwner == null) edit.remove(OWNER) else edit.putString(OWNER, previousOwner)
                                check(edit.commit()) { "原电脑选择的持久恢复未确认" }
                            }.exceptionOrNull()?.let(failure::addSuppressed)
                            expectedOwner = previousOwner
                        }
                        throw failure
                    }
                }
            } finally {
                retired?.cancellation?.cancel(); retiredPairings.forEach { it.close() }
            }
        }

        override fun close() {
            val subscription = synchronized(sessionLock) { pairings.remove(this); caller.also { caller = null } }
            subscription?.close(); signal.cancel()
        }
    }

    override fun executePinned(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                               cancellation: CancelSignal?): PcCommandResult =
        if (profile != PROFILE) ssh.executePinned(profile, hostKey, command, input, cancellation)
        else PcCommandResult(0, sendToPinnedHost(profile, hostKey, command, input, cancellation), "")

    override fun sendToPinnedHost(profile: PcProfile, hostKey: String, command: String, input: ByteArray,
                                  cancellation: CancelSignal?): String {
        if (profile != PROFILE) return ssh.sendToPinnedHost(profile, hostKey, command, input, cancellation)
        cancellation?.ensureActive()
        val session = checkNotNull(currentSession()?.takeIf { it.owner == hostKey }) { "账户电脑连接已停止，请重新连接" }
        val path = localRequest.matchEntire(command.substringAfterLast(' '))?.groupValues?.get(1)
            ?: error("账户连接只支持个人库和工作区协议")
        val route = when (path) {
            "personal/health" -> "health"
            "personal/join" -> "join"
            "personal/exchange" -> "exchange"
            "personal/parts" -> "parts"
            "control/exchange" -> "control"
            else -> error("账户连接不支持此电脑请求")
        }
        val payload = if (route == "health") null else JSONObject(input.toString(Charsets.UTF_8))
        val combined = CancelSignal()
        val lifetime = session.cancellation.onCancel(combined::cancel)
        val caller = cancellation?.onCancel(combined::cancel)
        try {
            combined.ensureActive(); ensureCurrent(session)
            return account.relay(route, session.owner, payload, combined).also {
                combined.ensureActive(); ensureCurrent(session)
            }.toString()
        } catch (error: Exception) {
            combined.ensureActive(); ensureCurrent(session)
            throw error
        } finally {
            caller?.close(); lifetime.close()
        }
    }

    companion object {
        val PROFILE = PcProfile("account-computer.invalid", 443, "reduction-sync")
        const val PREFERENCES = "reduction-computer-transport"
        const val OWNER = "account-computer-owner"
        private val localRequest = Regex("http://127\\.0\\.0\\.1:(?:8780|8781)/([a-z/]+)")
    }
}
