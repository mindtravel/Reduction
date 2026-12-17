package com.mindtravel.reduction.platform.android.pc.ui

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.pc.PcGateway
import com.mindtravel.reduction.runtime.api.pc.PcProfile
import kotlinx.coroutines.CoroutineDispatcher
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

/** The configured computer target and whether the relay transport is selected. */
data class PcConnectionConfig(val profile: PcProfile, val relay: Boolean)

class PcController(
    private val settingsRepository: SettingsGateway,
    private val pcGateway: PcGateway,
    private val emitter: EventSink,
    private val scope: CoroutineScope,
    private val verifyRelay: (PcProfile, CancelSignal) -> ComputerAccess,
    private val currentConfig: () -> PcConnectionConfig = {
        val settings = settingsRepository.load()
        PcConnectionConfig(PcProfile(settings.pcHost, settings.pcPort, settings.pcUser), false)
    },
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
    private val checkTimeoutMs: Long = 10_000,
    private val freshnessMs: Long = 15_000,
    private val retryDelayMs: Long = 5_000,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val monitorDispatcher: CoroutineDispatcher = Dispatchers.Default
) {
    /** Called whenever the paired computer has just been verified. */
    @Volatile
    var onVerified: () -> Unit = {}
    var onConnectionReady: () -> Unit = {}
    private var wasConnected = false


    private var connectionAllowed = true
    private var connectionGeneration = 0L
    class ConnectionChange internal constructor(internal val intent: Long, val cancellation: CancelSignal)
    @Volatile private var connectionIntent = 0L
    @Volatile private var pendingChange: ConnectionChange? = null
    private val initial = currentConfig()
    private var selectedProfile = initial.profile
    private var selectedRelay = initial.relay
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

    private data class Observation(val profile: PcProfile, val relay: Boolean, val key: String?, val now: Long)

    private fun observe(now: Long = clock()): Observation {
        val config = currentConfig()
        return Observation(config.profile, config.relay, pcGateway.pairedHostKey(config.profile), now)
    }

    private fun stateOf(observation: Observation, transport: (PcProfile) -> Boolean): String {
        if (!connectionAllowed) return "stopped"
        if (selectedProfile != observation.profile || selectedKey != observation.key) return "checking"
        if (connectionState == "connected") {
            if (!transport(selectedProfile)) return "unavailable"
            if (observation.now >= validUntil) return "checking"
        }
        return connectionState
    }

    @Synchronized fun state(): String {
        if (!connectionAllowed) return "stopped"
        return stateOf(observe()) { pcGateway.isConnectedTo(it) }
    }

    @Synchronized fun statusJson(): String {
        val observation = observe()
        var transportResult: Boolean? = null
        fun transport(profile: PcProfile): Boolean {
            transportResult?.let { return it }
            return pcGateway.isConnectedTo(profile).also { transportResult = it }
        }
        val sshConnected = if (!observation.relay) transport(observation.profile) else false
        val state = stateOf(observation, ::transport)
        return JSONObject().put("state", state)
            .put("transport", if (observation.relay) "relay" else "ssh")
            .put("sshConnected", sshConnected)
            .put("generation", connectionGeneration)
            .put("checkedAt", checkedAt ?: JSONObject.NULL)
            .put("validForMs", if (state == "connected") (validUntil - observation.now).coerceAtLeast(0) else 0)
            .put("message", failureMessage).toString()
    }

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
        if (connectionState == next) return
        // A routine re-check of a connection that was already up is not a new connection: only a
        // connection that had been lost, or never made, has anything waiting to be exchanged.
        val recheck = connectionState == "checking" && wasConnected
        connectionState = next
        if (next == "connected") {
            wasConnected = true
            if (!recheck) onConnectionReady()
            onVerified()
        } else if (next != "checking") wasConnected = false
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
        val config = currentConfig()
        val current = config.profile
        val key = pcGateway.pairedHostKey(current)
        retireConnectionChange()
        abandonCheck()
        connectionGeneration++
        selectedProfile = current
        selectedRelay = config.relay
        selectedKey = key
        checkedAt = null
        failureMessage = ""
        setState(if (connectionAllowed) "checking" else "stopped")
        if (connectionAllowed) { ensureMonitor(); startConnection() }
    }

    @Synchronized internal fun retryPairedConnection(target: PcProfile) {
        if (connectionAllowed && target == selectedProfile && selectedKey != null) refresh()
    }

    private fun abandonCheck() {
        activeCheck?.signal?.cancel()
        activeCheck = null
        validUntil = 0
        nextCheckAt = 0
    }

    private fun adoptSelection() {
        val config = currentConfig()
        val current = config.profile
        val key = pcGateway.pairedHostKey(current)
        if (current == selectedProfile && key == selectedKey && config.relay == selectedRelay) return
        abandonCheck()
        connectionGeneration++
        selectedProfile = current
        selectedKey = key
        selectedRelay = config.relay
        checkedAt = null
        failureMessage = ""
        setState(if (connectionAllowed) "checking" else "stopped")
    }

    private fun checkIdentity() {
        val key = pcGateway.pairedHostKey(selectedProfile)
        if (key == selectedKey) return
        abandonCheck()
        connectionGeneration++
        selectedKey = key
        checkedAt = null
        failureMessage = ""
        setState(if (connectionAllowed) "checking" else "stopped")
    }

    private fun ensureMonitor() {
        if (monitor?.isActive == true) return
        monitor = scope.launch(monitorDispatcher) {
            while (isActive) { delay(500); refresh() }
        }
    }

    @Synchronized internal fun refresh() {
        checkIdentity()
        if (!connectionAllowed || activeCheck != null || pendingChange != null) return
        val now = clock()
        if (connectionState == "connected" && (!pcGateway.isConnectedTo(selectedProfile) || now >= validUntil)) {
            validUntil = 0
            nextCheckAt = 0
            setState("checking")
        }
        if (now >= nextCheckAt) startConnection()
    }

    @Synchronized private fun startConnection(requestId: String? = null) {
        if (!connectionAllowed || activeCheck != null || pendingChange != null) return
        val target = selectedProfile
        if ((target.host.isBlank() || target.user.isBlank()) && selectedKey == null) {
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
                            com.mindtravel.reduction.runtime.api.pc.PcInfo(
                                hostname = if (selectedRelay) "电脑" else target.host,
                                user = if (selectedRelay) "" else target.user,
                                hostKey = selectedKey.orEmpty(),
                                relay = com.mindtravel.reduction.runtime.api.pc.RelayCheck(checkedAt!!)).toJson().toString())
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
        connectionAllowed && generation == connectionGeneration && target == selectedProfile &&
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
        try { pcGateway.close() } finally { setState("stopped") }
    }
}
