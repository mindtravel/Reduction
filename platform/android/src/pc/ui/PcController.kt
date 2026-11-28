package com.mindtravel.reduction.feature.pc.ui

import com.mindtravel.reduction.core.Logs
import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.events.EventSink
import com.mindtravel.reduction.core.settings.SettingsGateway
import com.mindtravel.reduction.hardware.pc.PcGateway
import com.mindtravel.reduction.hardware.pc.PcProfile
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import org.json.JSONObject
import java.util.concurrent.CancellationException

enum class ComputerAccess(val wire: String) {
    READY("connected"), PAIRING_REQUIRED("pairing-required"), AUTHORIZATION_REQUIRED("authorization-required")
}

class PcController(
    private val settingsRepository: SettingsGateway,
    private val pcGateway: PcGateway,
    private val emitter: EventSink,
    private val scope: CoroutineScope,
    private val verifyRelay: (PcProfile, CancelSignal) -> ComputerAccess,
    private val updateManifestUrl: String,
    private val configuredProfile: () -> PcProfile = {
        settingsRepository.load().let { PcProfile(it.pcHost, it.pcPort, it.pcUser) }
    },
    private val accountSelected: () -> Boolean = { false },
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val checkTimeoutMs: Long = 10_000,
    private val freshnessMs: Long = 15_000,
    private val retryDelayMs: Long = 5_000,
    private val ioDispatcher: kotlinx.coroutines.CoroutineDispatcher = Dispatchers.IO
) {
    /** Called when the computer reports a newer version. Set by whoever can act on it. */
    @Volatile
    var onUpdateSignal: () -> Unit = {}
    var onConnectionReady: () -> Unit = {}


    private var connectionAllowed = true
    private var connectionGeneration = 0L
    class ConnectionChange internal constructor(internal val intent: Long, val cancellation: CancelSignal)
    @Volatile private var connectionIntent = 0L
    @Volatile private var pendingChange: ConnectionChange? = null
    private var selectedProfile = configuredProfile()
    private var selectedKey = pcGateway.pairedHostKey(selectedProfile)
    private data class Check(val profile: PcProfile, val generation: Long, val signal: CancelSignal, val requestId: String?)
    private var activeCheck: Check? = null
    private var monitor: Job? = null
    private var validUntil = 0L
    private var nextCheckAt = 0L
    private var checkedAt: Long? = null
    private var failureMessage = ""

    @Volatile
    private var connectionState = "disconnected"

    private val watchLock = Any()
    private var watch: AutoCloseable? = null
    private var watchStarting = false

    private val publisher = com.mindtravel.reduction.hardware.pc.PcPublisher(pcGateway, scope) {
        emitter.onPcPublish(it)
    }

    fun publish() {
        val target = profile()
        if (target.syncOnly) emitter.onPcPublish("当前账号用于手机同步，发布请使用桌面入口。")
        else publisher.start(target, settingsRepository.load().pcProject)
    }

    @Synchronized fun state(): String {
        if (!connectionAllowed) return "stopped"
        if (selectedProfile != profile() || selectedKey != pcGateway.pairedHostKey(profile())) return "checking"
        if (connectionState == "connected") {
            if (!pcGateway.isConnectedTo(selectedProfile)) return "unavailable"
            if (clock() >= validUntil) return "checking"
        }
        return connectionState
    }

    @Synchronized fun statusJson(): String = JSONObject().put("state", state())
        .put("transport", if (accountSelected()) "account" else "ssh")
        .put("sshConnected", !accountSelected() && pcGateway.isConnectedTo(profile()))
        .put("generation", connectionGeneration)
        .put("checkedAt", checkedAt ?: JSONObject.NULL)
        .put("validForMs", if (state() == "connected") (validUntil - clock()).coerceAtLeast(0) else 0)
        .put("message", failureMessage).toString()

    @Synchronized fun generation(profile: PcProfile): Long {
        adoptSelection()
        return if (connectionAllowed && profile == selectedProfile) connectionGeneration else -1L
    }

    @Synchronized fun requestFailed(profile: PcProfile, generation: Long, error: Throwable) {
        if (error is CancellationException || !isCurrentConnection(profile, generation)) return
        val pending = activeCheck
        pending?.signal?.cancel()
        activeCheck = null
        validUntil = 0
        failureMessage = error.message.orEmpty()
        nextCheckAt = clock() + retryDelayMs
        setState("unavailable")
        pending?.requestId?.let { emitter.onPcError(it, failureMessage.ifBlank { "电脑服务不可用" }) }
    }

    private fun setState(next: String) {
        if (connectionState == next) {
            if (next == "connected") startConnectedWork()
            return
        }
        connectionState = next
        when (next) {
            "connected" -> {
                startConnectedWork()
                onConnectionReady()
                onUpdateSignal()
            }
            "disconnected", "unavailable", "stopped", "pairing-required", "authorization-required" -> stopWatch()
        }
        emitter.onPcConnection(next)
    }

    @Synchronized fun connect() {
        retireConnectionChange()
        connectionAllowed = true
        abandonCheck()
        connectionGeneration++
        connectSaved()
    }

    fun beginConnectionChange(): ConnectionChange {
        val (change, previous) = synchronized(this) {
            val previous = pendingChange
            val change = ConnectionChange(++connectionIntent, CancelSignal())
            pendingChange = change
            connectionGeneration++
            abandonCheck()
            if (connectionAllowed) setState("checking")
            change to previous
        }
        previous?.cancellation?.cancel()
        return change
    }

    fun changeConnection(change: ConnectionChange = beginConnectionChange(),
                         action: (CancelSignal, () -> Boolean) -> Unit) {
        val current = { pendingChange === change && connectionIntent == change.intent && !change.cancellation.isCancelled }
        var completed = false
        try {
            if (!current()) throw CancellationException("电脑连接操作已取消")
            action(change.cancellation, current)
            completed = true
        } finally {
            try {
                synchronized(this) {
                    if (pendingChange === change) {
                        val accepted = current()
                        pendingChange = null
                        if (accepted) {
                            if (completed) {
                                connectionAllowed = true
                                val failure = runCatching { pcGateway.close() }.exceptionOrNull()
                                if (failure != null) {
                                    adoptSelection()
                                    validUntil = 0
                                    failureMessage = failure.message.orEmpty()
                                    nextCheckAt = clock() + retryDelayMs
                                    setState("unavailable")
                                    ensureMonitor()
                                    return@synchronized
                                }
                            }
                            adoptSelection()
                            if (connectionAllowed) { ensureMonitor(); startConnection() }
                        }
                    }
                }
            } finally { change.cancellation.cancel() }
        }
    }

    private fun retireConnectionChange() {
        connectionIntent++
        val previous = pendingChange
        pendingChange = null
        previous?.cancellation?.cancel()
    }

    @Synchronized fun connectSaved() {
        adoptSelection()
        if (!connectionAllowed) return
        ensureMonitor()
        startConnection()
    }

    @Synchronized fun profileChanged() {
        retireConnectionChange()
        abandonCheck()
        connectionGeneration++
        selectedProfile = profile()
        selectedKey = pcGateway.pairedHostKey(selectedProfile)
        checkedAt = null
        failureMessage = ""
        setState(if (connectionAllowed) "checking" else "stopped")
        if (connectionAllowed) { ensureMonitor(); startConnection() }
    }

    @Synchronized internal fun retryPairedConnection(target: PcProfile) {
        if (connectionAllowed && target == profile() && pcGateway.pairedHostKey(target) != null) refresh()
    }

    private fun abandonCheck() {
        activeCheck?.signal?.cancel()
        activeCheck = null
        validUntil = 0
        nextCheckAt = 0
    }

    private fun adoptSelection() {
        val current = profile()
        val key = pcGateway.pairedHostKey(current)
        if (current == selectedProfile && key == selectedKey) return
        abandonCheck()
        connectionGeneration++
        selectedProfile = current
        selectedKey = key
        checkedAt = null
        failureMessage = ""
        setState(if (connectionAllowed) "checking" else "stopped")
    }

    private fun ensureMonitor() {
        if (monitor?.isActive == true) return
        monitor = scope.launch(Dispatchers.Default) {
            while (isActive) { delay(500); refresh() }
        }
    }

    @Synchronized internal fun refresh() {
        adoptSelection()
        if (!connectionAllowed || activeCheck != null || pendingChange != null) return
        if (connectionState == "connected" && state() != "connected") {
            validUntil = 0
            nextCheckAt = 0
            setState("checking")
        }
        if (clock() >= nextCheckAt) startConnection()
    }

    @Synchronized private fun startConnection(requestId: String? = null) {
        if (!connectionAllowed || activeCheck != null || pendingChange != null) return
        val target = selectedProfile
        if (target.host.isBlank() || target.user.isBlank()) {
            setState("disconnected")
            return
        }
        val check = Check(target, connectionGeneration, CancelSignal(), requestId)
        activeCheck = check
        validUntil = 0
        failureMessage = ""
        setState("checking")
        val deadline = scope.launch(Dispatchers.Default) {
            delay(checkTimeoutMs)
            synchronized(this@PcController) {
                if (activeCheck === check) {
                    requestFailed(target, check.generation, IllegalStateException("电脑服务检查超时"))
                }
            }
        }
        scope.launch(ioDispatcher) {
            try {
                check.signal.ensureActive()
                if (!pcGateway.isConnectedTo(target)) pcGateway.connect(target, check.signal)
                val access = verifyRelay(target, check.signal)
                check.signal.ensureActive()
                synchronized(this@PcController) {
                    if (activeCheck !== check || !isCurrentConnection(target, check.generation)) return@synchronized
                    activeCheck = null
                    checkedAt = System.currentTimeMillis()
                    validUntil = clock() + freshnessMs
                    nextCheckAt = if (access == ComputerAccess.READY) validUntil else clock() + retryDelayMs
                    setState(access.wire)
                    requestId?.let {
                        if (access == ComputerAccess.READY) emitter.onPcInfo(it,
                            com.mindtravel.reduction.hardware.pc.PcInfo(
                                hostname = if (accountSelected()) "账户中的已配对电脑" else target.host,
                                user = if (accountSelected()) "" else target.user,
                                hostKey = if (accountSelected()) "" else selectedKey.orEmpty(),
                                relay = com.mindtravel.reduction.hardware.pc.RelayCheck(checkedAt!!)).toJson().toString())
                        else emitter.onPcError(it,
                            if (access == ComputerAccess.PAIRING_REQUIRED) "请先配对个人库" else "请在电脑授权这台手机")
                    }
                }
            } catch (error: Exception) {
                synchronized(this@PcController) {
                    if (activeCheck === check && isCurrentConnection(target, check.generation)) {
                        requestFailed(target, check.generation, error)
                    }
                }
            } finally {
                deadline.cancel()
            }
        }
    }

    @Synchronized private fun isCurrentConnection(target: PcProfile, generation: Long): Boolean =
        connectionAllowed && generation == connectionGeneration && target == profile() &&
            selectedKey == pcGateway.pairedHostKey(target)

    fun isConnected(): Boolean = state() == "connected"

    @Synchronized fun info(requestId: String) {
        retireConnectionChange()
        connectionAllowed = true
        connectionGeneration++
        adoptSelection()
        abandonCheck()
        ensureMonitor()
        startConnection(requestId)
    }

    fun exec(requestId: String, command: String) {
        if (command.isBlank()) {
            emitter.onPcError(requestId, "命令为空")
            return
        }
        val profile = profile()
        val generation = generation(profile)
        if (profile.syncOnly) { emitter.onPcError(requestId, "该账号只支持同步"); return }
        Logs.add("PC SSH exec length=${command.length}")
        emitter.onPcStatus(requestId, "执行中…")
        scope.launch(ioDispatcher) {
            runCatching { pcGateway.exec(profile, command) }
                .onSuccess {
                    emitter.onPcExec(requestId, it)
                }
                .onFailure {
                    if (it is com.mindtravel.reduction.hardware.pc.PcTransportException ||
                        it is com.mindtravel.reduction.core.NetworkException || it is java.io.IOException) {
                        requestFailed(profile, generation, it)
                    }
                    emitter.onPcError(requestId, it.message ?: "命令执行失败")
                }
        }
    }

    fun confirmHostKey(requestId: String, profile: PcProfile, expected: String) {
        scope.launch(Dispatchers.IO) {
            runCatching { pcGateway.confirmHostKey(profile, expected) }
                .onSuccess { emitter.onPcHostVerified(requestId) }
                .onFailure { emitter.onPcError(requestId, it.message ?: "主机指纹未能验证") }
        }
    }

    fun publicKey(): String = pcGateway.publicKey()

    @Synchronized fun close() {
        connectionAllowed = false
        retireConnectionChange()
        connectionGeneration++
        abandonCheck()
        monitor?.cancel()
        monitor = null
        stopWatch()
        try { pcGateway.close() } finally { setState("stopped") }
    }

    /** Everything that runs for as long as the computer is reachable. Safe to call again. */
    private var workProfile: PcProfile? = null

    @Synchronized
    private fun startConnectedWork() {
        val profile = profile()
        if (workProfile != profile) {
            stopWatch()
            workProfile = profile
        }
        if (profile.syncOnly) return
        startWatch(profile)
    }

    private fun startWatch(profile: PcProfile) {
        if (profile.host.isBlank() || profile.user.isBlank()) return
        synchronized(watchLock) {
            if (watch != null || watchStarting) return
            watchStarting = true
        }
        scope.launch(Dispatchers.IO) {
            try {
                val handle = pcGateway.watchUpdates(profile, updateManifestUrl) { line ->
                    val code = line.removePrefix("UPDATE ").trim()
                    if (line.startsWith("UPDATE ") && code.isNotEmpty()) {
                        Logs.add("PC update signal: $code")
                        onUpdateSignal()
                    }
                }
                synchronized(watchLock) {
                    if (connectionState == "connected" && profile() == profile) {
                        watch = handle
                    } else {
                        runCatching { handle.close() }
                    }
                }
            } catch (t: Throwable) {
                Logs.add("PC update watch failed: ${t.message}")
            } finally {
                synchronized(watchLock) { watchStarting = false }
                val selected = profile()
                if (connectionState == "connected" && selected != profile) startWatch(selected)
            }
        }
    }

    private fun stopWatch() {
        val current = synchronized(watchLock) {
            val active = watch
            watch = null
            active
        }
        runCatching { current?.close() }
    }


    private fun profile(): PcProfile = configuredProfile()
}
