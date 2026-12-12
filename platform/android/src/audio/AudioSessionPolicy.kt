package com.mindtravel.reduction.platform.android.audio

/**
 * Pure rules for this app's audio resources.
 *
 * The three resources — microphone input, playback/output focus and the communication
 * route — are separate leases. Holding one never grants another, and there is no global
 * "busy" flag: an output stream or a communication route can be active while input is
 * waiting, and vice versa.
 *
 * The class touches no Android API, reads no clock and starts no thread. A caller feeds
 * facts in and carries out the returned [Effect]s; the same events always produce the
 * same decision. Every decision carries the resource's [Lease] so tests and logs can
 * inspect the actual request id, generation, handles and blocker set.
 *
 * The operations correspond to the documented AP01–AP19 edges in
 * `docs/platform/android/audio-session-priority.md`:
 *
 *  - a request only ever moves an idle/ended lease to checking (AP01/AP18);
 *  - checking becomes active only after a real acquisition receipt (AP02);
 *  - rejection with no handle waits (AP03); partial acquisition releases first (AP19);
 *  - an active lease is released on an observed conflict (AP04);
 *  - a confirmed release with a valid intent waits (AP05) and a confirmed independent
 *    clear re-checks it (AP06);
 *  - unrelated blocking keeps waiting (AP07);
 *  - cancellation while active releases (AP08) and ends the intent once released (AP09);
 *  - cancellation while waiting ends at once (AP10);
 *  - stale callbacks never change the current generation (AP11);
 *  - an unconfirmed release stays unreleased (AP12);
 *  - cancellation during checking releases whatever was requested (AP13);
 *  - a normal finish releases without reviving the intent (AP14);
 *  - foreground/permission denial waits (AP15);
 *  - an explicit user retry re-checks through the same guards (AP16);
 *  - an old unconﬁrmed release finally observed ends the old intent (AP17).
 */
class AudioSessionPolicy {

    enum class Resource { INPUT, OUTPUT, ROUTE }

    /** Who asked for a resource. Same-level owners never silently replace each other. */
    enum class Owner { WAKE, TURN, PUSH_TO_TALK, OVERLAY, SPEECH, CUE, REALTIME }

    enum class State { IDLE, CHECKING, ACTIVE, RELEASING, WAITING, ENDED, UNRELEASED }

    /** Independent reasons a resource is not usable. A set, never one overwriting another. */
    enum class Blocker {
        INPUT_SILENCED,
        ROUTE_LOST,
        READ_FAILURE,
        EXTERNAL_INPUT,
        OUTPUT_FOCUS_LOST,
        FOREGROUND,
        PERMISSION,
        RELEASE_TIMEOUT,
        UNKNOWN_INPUT
    }

    enum class Knowledge { KNOWN, UNKNOWN }

    data class Intent(
        val owner: Owner,
        val requestId: String,
        val generation: Long,
        val route: String? = null,
        /** Only a passive listening intent may be re-checked by a late clear. A take, a prompt or a reply never is. */
        val resumable: Boolean = true
    )

    data class BlockerEntry(
        val reason: Blocker,
        val generation: Long?,
        val knowledge: Knowledge = Knowledge.KNOWN
    )

    data class Lease(
        val resource: Resource,
        val state: State = State.IDLE,
        val intent: Intent? = null,
        val blockers: Map<Blocker, BlockerEntry> = emptyMap(),
        val handle: String? = null,
        val acquiredGeneration: Long? = null,
        val releaseGeneration: Long? = null,
        val partial: Boolean = false,
        val releaseTimedOut: Boolean = false,
        val revoked: Boolean = false,
        val pendingStart: Boolean = false
    ) {
        val knownBlockers: Set<Blocker>
            get() = blockers.values.filter { it.knowledge == Knowledge.KNOWN }.map { it.reason }.toSet()
        val unknownBlockers: Set<Blocker>
            get() = blockers.values.filter { it.knowledge == Knowledge.UNKNOWN }.map { it.reason }.toSet()
        fun hasKnownBlocker(): Boolean = knownBlockers.isNotEmpty()
        fun hasAnyBlocker(): Boolean = blockers.isNotEmpty()
    }

    data class SessionState(
        val leases: Map<Resource, Lease> = Resource.values().associateWith { Lease(it) }
    ) {
        operator fun get(resource: Resource): Lease = leases.getValue(resource)
        fun with(lease: Lease): SessionState = copy(leases = leases + (lease.resource to lease))

        /** Frame delivery is gated by the exact generation and the absence of a silence fact. */
        fun allowsFrames(resource: Resource, generation: Long): Boolean {
            val lease = this[resource]
            return lease.state == State.ACTIVE &&
                lease.acquiredGeneration == generation &&
                lease.intent?.generation == generation &&
                !lease.blockers.containsKey(Blocker.INPUT_SILENCED) &&
                !lease.blockers.containsKey(Blocker.UNKNOWN_INPUT)
        }
    }

    sealed interface Event {
        val resource: Resource

        /** A user or an active intent asks for the resource. [preconditions] are already-present blockers. */
        data class Request(
            override val resource: Resource,
            val intent: Intent,
            val preconditions: Set<Blocker> = emptySet()
        ) : Event

        /** The user cancelled, released, closed listening or the take ended. */
        data class Cancel(override val resource: Resource, val requestId: String? = null) : Event

        /** The actual resource was acquired: AudioRecord started, focus granted, route selected. */
        data class Acquired(
            override val resource: Resource,
            val requestId: String,
            val generation: Long,
            val handle: String
        ) : Event

        /** No resource was acquired. */
        data class AcquireRejected(
            override val resource: Resource,
            val requestId: String,
            val generation: Long,
            val reason: Blocker? = null
        ) : Event

        /** Part of the resource was acquired before the request failed (AP19). */
        data class PartialAcquire(
            override val resource: Resource,
            val requestId: String,
            val generation: Long,
            val handle: String
        ) : Event

        data class Silenced(override val resource: Resource, val generation: Long, val silenced: Boolean) : Event

        data class RouteChanged(override val resource: Resource, val generation: Long, val lost: Boolean) : Event

        data class ReadFailed(override val resource: Resource, val generation: Long) : Event

        data class ExternalChanged(
            override val resource: Resource,
            val blocker: Blocker,
            val active: Boolean,
            val generation: Long? = null
        ) : Event

        data class FocusResult(
            override val resource: Resource,
            val requestId: String,
            val generation: Long,
            val granted: Boolean
        ) : Event

        data class ReleaseObserved(override val resource: Resource, val generation: Long) : Event

        data class ReleaseTimedOut(override val resource: Resource, val generation: Long) : Event

        /** The user explicitly retried after a wait. Unknown old facts may be probed once. */
        data class Retry(
            override val resource: Resource,
            val intent: Intent,
            val preconditions: Set<Blocker> = emptySet()
        ) : Event

        /** A late completion for an old request; it may only close its own handle. */
        data class StaleStartCompleted(
            override val resource: Resource,
            val requestId: String,
            val generation: Long,
            val handle: String
        ) : Event

        /** An independent observation removed one named blocker. It never removes the others. */
        data class ClearBlocker(override val resource: Resource, val blocker: Blocker) : Event
    }

    sealed interface Effect {
        data class Acquire(val resource: Resource, val intent: Intent) : Effect
        data class Release(val resource: Resource, val generation: Long, val handle: String?) : Effect
        data class CloseWarmHardware(val resource: Resource) : Effect
        data class StopPlayback(val owner: Owner) : Effect
        data class Notify(val resource: Resource, val message: String) : Effect
    }

    data class Decision(val state: SessionState, val effects: List<Effect> = emptyList()) {
        /**
         * Whether frames from [generation] may reach wake, VAD, ASR or Realtime. A positive
         * read, a successful start or an old unsilenced callback is not enough: the lease
         * must be active for this exact generation and must not carry a silence fact.
         */
        fun allowsFrames(resource: Resource, generation: Long): Boolean = state.allowsFrames(resource, generation)
    }

    fun initial(): SessionState = SessionState()

    fun reduce(state: SessionState, event: Event): Decision = when (event) {
        is Event.Request -> request(state, event)
        is Event.Cancel -> cancel(state, event)
        is Event.Acquired -> acquired(state, event, stale = false)
        is Event.StaleStartCompleted -> acquired(state, Event.Acquired(event.resource, event.requestId, event.generation, event.handle), stale = true)
        is Event.AcquireRejected -> rejected(state, event)
        is Event.PartialAcquire -> partial(state, event)
        is Event.Silenced -> silenced(state, event)
        is Event.RouteChanged -> routeChanged(state, event)
        is Event.ReadFailed -> readFailed(state, event)
        is Event.ExternalChanged -> externalChanged(state, event)
        is Event.FocusResult -> focusResult(state, event)
        is Event.ReleaseObserved -> releaseObserved(state, event)
        is Event.ReleaseTimedOut -> releaseTimedOut(state, event)
        is Event.Retry -> retry(state.with(state[event.resource].copy(intent = event.intent)), event.resource, event.intent, event.preconditions)
        is Event.ClearBlocker -> clearBlocker(state, event)
    }

    // ── requests and cancellation ───────────────────────────────────────────

    private fun request(state: SessionState, event: Event.Request): Decision {
        val lease = state[event.resource]
        return when (lease.state) {
            State.IDLE, State.ENDED -> {
                val next = lease.copy(
                    state = State.CHECKING,
                    intent = event.intent,
                    blockers = blockedBy(event.preconditions, event.intent.generation),
                    handle = null,
                    acquiredGeneration = null,
                    releaseGeneration = null,
                    partial = false,
                    releaseTimedOut = false,
                    revoked = false,
                    pendingStart = false
                )
                if (event.preconditions.isEmpty()) {
                    Decision(state.with(next), listOf(Effect.Acquire(event.resource, event.intent)))
                } else {
                    Decision(state.with(next.copy(state = State.WAITING)), notifyBlocked(event.resource, event.preconditions))
                }
            }

            State.WAITING -> retry(state.with(lease.copy(intent = event.intent)), event.resource, event.intent, event.preconditions)

            State.ACTIVE -> if (lease.intent?.requestId == event.intent.requestId) {
                Decision(state)
            } else {
                // Same-level second entry gets an explicit result; it never displaces the owner.
                Decision(state, listOf(Effect.Notify(event.resource, "busy:${lease.intent?.owner?.name}")))
            }

            State.CHECKING -> Decision(state, listOf(Effect.Notify(event.resource, "checking")))

            State.RELEASING -> Decision(
                state.with(lease.copy(intent = event.intent, revoked = false, pendingStart = true)),
                listOf(Effect.Notify(event.resource, "waiting_for_release"))
            )

            State.UNRELEASED -> Decision(
                state.with(lease.copy(intent = event.intent, revoked = false, pendingStart = true)),
                listOf(Effect.Notify(event.resource, "release_unconfirmed"))
            )
        }
    }

    private fun retry(state: SessionState, resource: Resource, intent: Intent, preconditions: Set<Blocker>): Decision {
        val lease = state[resource]
        if (preconditions.isNotEmpty()) {
            return Decision(
                state.with(lease.copy(state = State.WAITING, blockers = lease.blockers + blockedBy(preconditions, intent.generation))),
                notifyBlocked(resource, preconditions)
            )
        }
        if (lease.hasKnownBlocker()) {
            return Decision(state.with(lease.copy(state = State.WAITING)), listOf(Effect.Notify(resource, "blocked:${lease.knownBlockers.joinToString()}")))
        }
        // Unknown old facts may be probed once by an explicit user retry.
        val next = lease.copy(state = State.CHECKING, intent = intent, revoked = false, pendingStart = false)
        return Decision(state.with(next), listOf(Effect.Acquire(resource, intent)))
    }

    private fun cancel(state: SessionState, event: Event.Cancel): Decision {
        val lease = state[event.resource]
        if (event.requestId != null && lease.intent?.requestId != event.requestId) return Decision(state)
        return when (lease.state) {
            State.ACTIVE -> {
                val generation = currentGeneration(lease)
                Decision(
                    state.with(lease.copy(state = State.RELEASING, revoked = true, releaseGeneration = generation, pendingStart = false)),
                    listOf(Effect.Release(event.resource, generation, lease.handle), Effect.CloseWarmHardware(event.resource))
                )
            }

            State.CHECKING -> {
                val generation = currentGeneration(lease)
                Decision(
                    state.with(lease.copy(state = State.RELEASING, revoked = true, releaseGeneration = generation, pendingStart = false)),
                    listOf(Effect.Release(event.resource, generation, lease.handle))
                )
            }

            State.WAITING -> Decision(state.with(lease.copy(state = State.ENDED, revoked = true, pendingStart = false)))
            State.RELEASING -> Decision(state.with(lease.copy(revoked = true, pendingStart = false)))
            State.UNRELEASED -> Decision(state.with(lease.copy(revoked = true, pendingStart = false)))
            State.IDLE, State.ENDED -> Decision(state)
        }
    }

    // ── acquisition receipts ────────────────────────────────────────────────

    private fun acquired(state: SessionState, event: Event.Acquired, stale: Boolean): Decision {
        val lease = state[event.resource]
        val intent = lease.intent
        val matches = !stale && intent != null &&
            event.requestId == intent.requestId && event.generation == intent.generation
        if (!matches) {
            // AP11/AP13/AP17: a late completion closes only the handle it created.
            return Decision(state, listOf(Effect.Release(event.resource, event.generation, event.handle)))
        }
        return when (lease.state) {
            State.CHECKING -> {
                val next = lease.copy(
                    state = State.ACTIVE,
                    handle = event.handle,
                    acquiredGeneration = event.generation,
                    partial = false,
                    releaseTimedOut = false,
                    revoked = false,
                    pendingStart = false,
                    // A real acquisition proves current availability; old unknowns are no longer blockers.
                    blockers = lease.blockers.filterValues { entry ->
                        entry.knowledge == Knowledge.KNOWN && entry.reason != Blocker.UNKNOWN_INPUT
                    }.filterKeys { it != Blocker.UNKNOWN_INPUT }
                )
                Decision(state.with(next))
            }

            State.ACTIVE -> if (lease.handle == event.handle) {
                Decision(state)
            } else {
                Decision(state, listOf(Effect.Release(event.resource, event.generation, event.handle)))
            }

            else -> Decision(state, listOf(Effect.Release(event.resource, event.generation, event.handle)))
        }
    }

    private fun rejected(state: SessionState, event: Event.AcquireRejected): Decision {
        val lease = state[event.resource]
        val intent = lease.intent
        if (intent == null || event.requestId != intent.requestId || event.generation != intent.generation) {
            return Decision(state)
        }
        if (lease.state != State.CHECKING) return Decision(state)
        val blocker = event.reason
        val next = if (blocker == null) lease.copy(state = State.WAITING)
        else lease.copy(state = State.WAITING, blockers = lease.blockers + (blocker to BlockerEntry(blocker, event.generation)))
        return Decision(state.with(next), listOf(Effect.Notify(event.resource, "rejected:${blocker?.name ?: "unknown"}")))
    }

    private fun partial(state: SessionState, event: Event.PartialAcquire): Decision {
        val lease = state[event.resource]
        val intent = lease.intent
        if (intent == null || event.requestId != intent.requestId || event.generation != intent.generation || lease.state != State.CHECKING) {
            return Decision(state, listOf(Effect.Release(event.resource, event.generation, event.handle)))
        }
        // AP19: never hide a live handle in Waiting; release first.
        val next = lease.copy(
            state = State.RELEASING,
            partial = true,
            handle = event.handle,
            releaseGeneration = event.generation,
            pendingStart = false
        )
        return Decision(
            state.with(next),
            listOf(Effect.Release(event.resource, event.generation, event.handle), Effect.CloseWarmHardware(event.resource))
        )
    }

    // ── observed conflicts and clears ───────────────────────────────────────

    private fun silenced(state: SessionState, event: Event.Silenced): Decision {
        val lease = state[event.resource]
        if (!event.silenced) {
            // After release there is no active configuration; an old instance's late
            // "unsilenced" callback is not evidence that a new capture can start.
            if (lease.state != State.ACTIVE && lease.state != State.CHECKING) return Decision(state)
            if (!sameGeneration(lease, event.generation)) return Decision(state)
            val cleared = lease.copy(blockers = lease.blockers - Blocker.INPUT_SILENCED - Blocker.UNKNOWN_INPUT)
            return maybeRecheck(state, cleared, auto = true)
        }
        val relevant = sameGeneration(lease, event.generation) || lease.state == State.WAITING && lease.intent?.generation == event.generation
        if (!relevant) return Decision(state)
        return conflict(state, lease, Blocker.INPUT_SILENCED, event.generation)
    }

    private fun routeChanged(state: SessionState, event: Event.RouteChanged): Decision {
        val lease = state[event.resource]
        if (!event.lost) {
            if (!sameGeneration(lease, event.generation)) return Decision(state)
            val cleared = lease.copy(blockers = lease.blockers - Blocker.ROUTE_LOST)
            return maybeRecheck(state, cleared, auto = true)
        }
        val relevant = sameGeneration(lease, event.generation) || lease.state == State.WAITING && lease.intent?.generation == event.generation
        if (!relevant) return Decision(state)
        return conflict(state, lease, Blocker.ROUTE_LOST, event.generation)
    }

    private fun readFailed(state: SessionState, event: Event.ReadFailed): Decision {
        val lease = state[event.resource]
        if (!sameGeneration(lease, event.generation)) return Decision(state)
        return conflict(state, lease, Blocker.READ_FAILURE, event.generation)
    }

    private fun externalChanged(state: SessionState, event: Event.ExternalChanged): Decision {
        val lease = state[event.resource]
        if (event.active) {
            val generation = event.generation ?: currentGeneration(lease)
            return conflict(state, lease, event.blocker, generation)
        }
        val cleared = lease.copy(blockers = lease.blockers - event.blocker)
        return maybeRecheck(state, cleared, auto = true)
    }

    private fun clearBlocker(state: SessionState, event: Event.ClearBlocker): Decision {
        val lease = state[event.resource]
        val cleared = lease.copy(blockers = lease.blockers - event.blocker)
        // A named clear never invents a new user intent. While waiting, the intent must
        // still be re-checked explicitly (AP06/AP16); this event only removes one reason.
        return Decision(state.with(cleared))
    }

    private fun conflict(state: SessionState, lease: Lease, blocker: Blocker, generation: Long): Decision {
        val withBlocker = lease.copy(blockers = lease.blockers + (blocker to BlockerEntry(blocker, generation)))
        return when (lease.state) {
            State.ACTIVE -> {
                val releaseGeneration = currentGeneration(lease)
                val effects = mutableListOf<Effect>(Effect.Release(lease.resource, releaseGeneration, lease.handle))
                when (lease.resource) {
                    Resource.INPUT -> effects += Effect.CloseWarmHardware(lease.resource)
                    // Output contention belongs to the output owner: stop it, never the microphone.
                    Resource.OUTPUT -> lease.intent?.owner?.let { effects += Effect.StopPlayback(it) }
                    Resource.ROUTE -> Unit
                }
                Decision(
                    state.with(withBlocker.copy(
                        state = State.RELEASING,
                        releaseGeneration = releaseGeneration,
                        // A take, a prompt or a reply is not resumed by a later clear.
                        revoked = lease.intent?.resumable != true,
                        pendingStart = false
                    )),
                    effects
                )
            }

            State.CHECKING -> Decision(state.with(withBlocker.copy(state = State.WAITING)), listOf(Effect.Notify(lease.resource, "blocked:${blocker.name}")))
            State.WAITING -> Decision(state.with(withBlocker))
            State.RELEASING -> Decision(state.with(withBlocker))
            State.UNRELEASED -> Decision(state.with(withBlocker))
            State.IDLE, State.ENDED -> Decision(state)
        }
    }

    private fun maybeRecheck(state: SessionState, lease: Lease, auto: Boolean): Decision {
        val waiting = lease.state == State.WAITING && lease.intent != null && !lease.revoked && lease.intent.resumable
        val ready = !lease.hasAnyBlocker()
        return if (auto && waiting && ready) {
            Decision(state.with(lease.copy(state = State.CHECKING)), listOf(Effect.Acquire(lease.resource, lease.intent!!)))
        } else {
            Decision(state.with(lease))
        }
    }

    // ── release confirmation ────────────────────────────────────────────────

    private fun releaseObserved(state: SessionState, event: Event.ReleaseObserved): Decision {
        val lease = state[event.resource]
        val relevant = lease.releaseGeneration == event.generation ||
            lease.acquiredGeneration == event.generation ||
            lease.intent?.generation == event.generation
        if (!relevant) return Decision(state)

        var next = lease.copy(
            handle = null,
            acquiredGeneration = null,
            releaseGeneration = null,
            partial = false,
            releaseTimedOut = false,
            pendingStart = false
        )
        // An old recorder's silence fact remains as Unknown: it is not an active blocker and
        // it does not fabricate an unsilenced event, but the user may probe it once.
        next = next.copy(blockers = next.blockers.mapValues { (reason, entry) ->
            if ((reason == Blocker.INPUT_SILENCED || reason == Blocker.UNKNOWN_INPUT) && entry.generation == event.generation) {
                entry.copy(knowledge = Knowledge.UNKNOWN)
            } else entry
        })
        return when (lease.state) {
            State.RELEASING -> when {
                lease.revoked -> Decision(state.with(next.copy(state = State.ENDED, intent = null, revoked = true)))
                lease.pendingStart && next.intent != null -> Decision(
                    state.with(next.copy(state = State.CHECKING)),
                    listOf(Effect.Acquire(event.resource, next.intent!!))
                )
                // AP05: release confirmed, intent still valid: wait for an independent clear.
                else -> Decision(state.with(next.copy(state = State.WAITING)))
            }

            State.UNRELEASED -> if (lease.revoked) {
                // AP17: the old, revoked resource is finally gone.
                Decision(state.with(next.copy(state = State.ENDED, intent = null, revoked = true)))
            } else {
                Decision(state.with(next.copy(state = State.WAITING)))
            }

            else -> Decision(state)
        }
    }

    private fun releaseTimedOut(state: SessionState, event: Event.ReleaseTimedOut): Decision {
        val lease = state[event.resource]
        if (lease.state != State.RELEASING || currentGeneration(lease) != event.generation) return Decision(state)
        val next = lease.copy(
            state = State.UNRELEASED,
            releaseTimedOut = true,
            blockers = lease.blockers + (Blocker.RELEASE_TIMEOUT to BlockerEntry(Blocker.RELEASE_TIMEOUT, event.generation))
        )
        return Decision(state.with(next), listOf(Effect.Notify(event.resource, "release_timeout")))
    }

    private fun focusResult(state: SessionState, event: Event.FocusResult): Decision {
        val lease = state[event.resource]
        return when {
            event.granted ->
                acquired(state, Event.Acquired(event.resource, event.requestId, event.generation, "focus:${event.requestId}"), stale = false)
            lease.state == State.ACTIVE && sameGeneration(lease, event.generation) ->
                conflict(state, lease, Blocker.OUTPUT_FOCUS_LOST, event.generation)
            else ->
                rejected(state, Event.AcquireRejected(event.resource, event.requestId, event.generation, Blocker.OUTPUT_FOCUS_LOST))
        }
    }

    // ── helpers ─────────────────────────────────────────────────────────────

    private fun currentGeneration(lease: Lease): Long = lease.acquiredGeneration ?: lease.intent?.generation ?: 0L

    private fun sameGeneration(lease: Lease, generation: Long): Boolean =
        lease.acquiredGeneration == generation || lease.intent?.generation == generation

    private fun blockedBy(reasons: Set<Blocker>, generation: Long): Map<Blocker, BlockerEntry> =
        reasons.associateWith { BlockerEntry(it, generation) }

    private fun notifyBlocked(resource: Resource, reasons: Set<Blocker>): List<Effect> =
        reasons.map { Effect.Notify(resource, "blocked:${it.name}") }
}
