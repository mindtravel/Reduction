package com.mindtravel.reduction.platform.relaysupervisor

enum class Child { Listener, Tunnel }

sealed interface ChildObservation {
    data object Absent : ChildObservation
    data class Running(val sinceMillis: Long) : ChildObservation
    data class Exited(val atMillis: Long) : ChildObservation
}

/** What the supervisor currently sees for the two children it launched itself. */
data class Observed(
    val listener: ChildObservation,
    val tunnel: ChildObservation,
)

typealias ObservedChildren = Observed

sealed interface Action {
    data object StartListener : Action
    data object StartTunnel : Action
    data class Stop(val child: Child) : Action
    data class WaitUntil(val millis: Long) : Action
}

/**
 * Pure decision function ported from the loop in `supervise.ps1`. It never reads a clock,
 * a file or a process; [nowMillis] and [observed] are supplied by the caller.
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

        is ChildObservation.Running -> when (val tunnel = observed.tunnel) {
            ChildObservation.Absent -> listOf(
                Action.StartTunnel,
                Action.WaitUntil(nowMillis + settings.pollMillis),
            )

            is ChildObservation.Exited -> {
                val readyAt = tunnel.atMillis + settings.restartBackoffMillis
                if (nowMillis < readyAt) {
                    listOf(Action.WaitUntil(readyAt))
                } else {
                    listOf(
                        Action.StartTunnel,
                        Action.WaitUntil(nowMillis + settings.pollMillis),
                    )
                }
            }

            is ChildObservation.Running -> listOf(Action.WaitUntil(nowMillis + settings.pollMillis))
        }
    }
}
