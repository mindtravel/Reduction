package com.mindtravel.reduction.platform.relaysupervisor

import com.mindtravel.reduction.runtime.api.net.LoopbackHosts

enum class Child { Tunnel }

sealed interface ChildObservation {
    data object Absent : ChildObservation
    data class Running(val sinceMillis: Long) : ChildObservation
    data class Exited(val atMillis: Long) : ChildObservation
}

/** What the supervisor currently sees for the one child it launched itself. */
data class Observed(
    val tunnel: ChildObservation,
    /** The preferred IPv4 source address, or null when the interface currently has none. */
    val sourceAddress: String? = LoopbackHosts.ipv4,
)

typealias ObservedChildren = Observed

sealed interface Action {
    data object StartTunnel : Action
    data class Stop(val child: Child) : Action
    data class WaitUntil(val millis: Long) : Action
}

/**
 * The whole decision for the one SSH tunnel: keep it up, and after an exit wait for the
 * configured backoff before reconnecting. It never reads a clock, a file or a process.
 */
fun decide(
    intent: RelayIntent,
    observed: Observed,
    nowMillis: Long,
    settings: RelaySettings,
): List<Action> {
    if (!intent.isRunning) {
        val actions = mutableListOf<Action>()
        if (observed.tunnel !is ChildObservation.Absent) actions += Action.Stop(Child.Tunnel)
        actions += Action.WaitUntil(nowMillis + settings.pollMillis)
        return actions
    }

    return when (val tunnel = observed.tunnel) {
        ChildObservation.Absent -> startTunnelOrWait(observed, nowMillis, settings)
        is ChildObservation.Running -> listOf(Action.WaitUntil(nowMillis + settings.pollMillis))
        is ChildObservation.Exited -> {
            val readyAt = tunnel.atMillis + settings.restartBackoffMillis
            if (nowMillis < readyAt) listOf(Action.WaitUntil(readyAt))
            else startTunnelOrWait(observed, nowMillis, settings)
        }
    }
}

private fun startTunnelOrWait(
    observed: Observed,
    nowMillis: Long,
    settings: RelaySettings,
): List<Action> = if (observed.sourceAddress.isNullOrBlank()) {
    listOf(Action.WaitUntil(nowMillis + settings.pollMillis))
} else {
    listOf(Action.StartTunnel, Action.WaitUntil(nowMillis + settings.pollMillis))
}
