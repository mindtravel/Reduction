package com.mindtravel.reduction.platform.relaysupervisor

enum class Child { Listener, Tunnel }

sealed interface ChildObservation {
    data object Absent : ChildObservation

    /** The handle is alive, but a listener in this state has not been proven ready yet. */
    data class Running(val sinceMillis: Long) : ChildObservation

    /** A listener the supervisor launched owns the loopback port and can accept the tunnel. */
    data class Ready(val sinceMillis: Long) : ChildObservation
    data class Exited(val atMillis: Long) : ChildObservation
}

/** What the supervisor currently sees for the two children it launched itself. */
data class Observed(
    val listener: ChildObservation,
    val tunnel: ChildObservation,
    /** The preferred IPv4 source address, or null when the interface currently has none. */
    val sourceAddress: String? = DEFAULT_SOURCE_ADDRESS,
) {
    companion object {
        /** Keeps decision tests that do not care about the interface non-null by default. */
        const val DEFAULT_SOURCE_ADDRESS = "127.0.0.1"
    }
}

typealias ObservedChildren = Observed

sealed interface Action {
    data object StartListener : Action
    data object StartTunnel : Action
    data class Stop(val child: Child) : Action
    data class WaitUntil(val millis: Long) : Action
}

/**
 * Pure decision function ported from the loop in `supervise.ps1`. It never reads a clock,
 * a file or a process; [nowMillis], [observed] and the observed source address are supplied
 * by the caller on every tick.
 */
fun decide(
    intent: RelayIntent,
    observed: Observed,
    nowMillis: Long,
    settings: RelaySettings,
): List<Action> {
    if (!intent.isRunning) {
        val actions = mutableListOf<Action>()
        if (observed.listener !is ChildObservation.Absent) actions += Action.Stop(Child.Listener)
        if (observed.tunnel !is ChildObservation.Absent) actions += Action.Stop(Child.Tunnel)
        actions += Action.WaitUntil(nowMillis + settings.pollMillis)
        return actions
    }

    return when (observed.listener) {
        ChildObservation.Absent, is ChildObservation.Exited -> {
            val actions = mutableListOf<Action>()
            if (observed.tunnel !is ChildObservation.Absent) actions += Action.Stop(Child.Tunnel)
            actions += Action.StartListener
            actions += Action.WaitUntil(nowMillis + settings.pollMillis)
            actions
        }

        // A live handle is not ready until the loopback port is listening and belongs to it.
        is ChildObservation.Running -> listOf(Action.WaitUntil(nowMillis + settings.pollMillis))

        is ChildObservation.Ready -> when (val tunnel = observed.tunnel) {
            ChildObservation.Absent -> startTunnelOrWait(observed, nowMillis, settings)

            is ChildObservation.Exited -> {
                val readyAt = tunnel.atMillis + settings.restartBackoffMillis
                if (nowMillis < readyAt) {
                    listOf(Action.WaitUntil(readyAt))
                } else {
                    startTunnelOrWait(observed, nowMillis, settings)
                }
            }

            is ChildObservation.Ready, is ChildObservation.Running ->
                listOf(Action.WaitUntil(nowMillis + settings.pollMillis))
        }
    }
}

/** supervise.ps1 waits for a preferred IPv4 address before starting the tunnel. */
private fun startTunnelOrWait(
    observed: Observed,
    nowMillis: Long,
    settings: RelaySettings,
): List<Action> = if (observed.sourceAddress.isNullOrBlank()) {
    listOf(Action.WaitUntil(nowMillis + settings.pollMillis))
} else {
    listOf(
        Action.StartTunnel,
        Action.WaitUntil(nowMillis + settings.pollMillis),
    )
}
