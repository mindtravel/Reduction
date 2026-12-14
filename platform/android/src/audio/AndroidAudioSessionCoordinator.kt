package com.mindtravel.reduction.platform.android.audio

import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Blocker
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Decision
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Effect
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Event
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Intent
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Owner
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Resource
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.SessionState
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.State
import java.util.Timer
import java.util.TimerTask

/**
 * Executes [AudioSessionPolicy] against the three real resource owners.
 *
 * Callers hand in an [OwnerHandler] for each request. The coordinator calls [OwnerHandler.open]
 * only when the policy asks to acquire, and [OwnerHandler.close] when it asks to release. The
 * handler reports back the actual handle, or that no resource was produced. Requests and facts
 * are serialized, but input, output focus and the communication route remain independent leases:
 * an active output never blocks a microphone request.
 *
 * A release is not confirmed by `stop()` returning. The owner must call [releaseObserved] after
 * the real worker/AudioRecord/focus/route owner is gone. If that does not arrive before
 * [releaseTimeoutMillis], the lease stays [AudioSessionPolicy.State.UNRELEASED] (AP12).
 *
 * This class deliberately contains no Android imports; the Android-specific observers live in
 * the capture and playback adapters. That keeps the policy and its tests executable on the JVM.
 *
 * Android Realtime is deliberately not implemented in this change. Its future input/output
 * leases must use this same [request] boundary with [Owner.REALTIME], not a second scheduler.
 */
class AndroidAudioSessionCoordinator(
    private val policy: AudioSessionPolicy = AudioSessionPolicy(),
    private val releaseTimeoutMillis: Long = 2_000L,
    private val scheduleTimeout: (Long, () -> Unit) -> AutoCloseable = ::timer
) {
    interface OwnerHandler {
        /** Open the real resource. Return a handle only after it is actually owned. */
        fun open(intent: Intent): AcquireOutcome

        /** Request release. The coordinator still waits for [releaseObserved]. */
        fun close(generation: Long, handle: String?) {}

        /** Close shared/warm hardware that must not outlive a logical detach. */
        fun closeWarmHardware() {}

        /** Stop playback belonging to [owner], without replaying an abandoned queue. */
        fun stopPlayback(owner: Owner) {}

        /** A visible/typed status: blocked reason, busy owner, released timeout. */
        fun notify(resource: Resource, message: String) {}
    }

    sealed interface AcquireOutcome {
        data class Acquired(val handle: String) : AcquireOutcome
        data class Rejected(val reason: Blocker? = null) : AcquireOutcome
        data class Partial(val handle: String) : AcquireOutcome
    }

    private val lock = Any()
    private var state: SessionState = policy.initial()
    private val handlers = HashMap<Resource, OwnerHandler>()
    private val handlersByGeneration = HashMap<Pair<Resource, Long>, OwnerHandler>()
    private val timeouts = HashMap<Pair<Resource, Long>, AutoCloseable>()
    private var routeGeneration = 0L

    /** Host facts for AP15. They are observations, not a grant to open hardware. */
    @Volatile var foregroundAllowed = true
    @Volatile var permissionAllowed = true

    /** Called when an active input lease is preempted, so PTT/turn can end without submitting. */
    @Volatile var onCaptureInterrupted: ((Owner) -> Unit)? = null

    // WavRecorder and the wake service share this handoff. Never wait for a
    // recorder thread while holding the policy lock that thread needs to exit.
    @Volatile internal var onManualInput: ((Boolean) -> Unit)? = null
    private val manual = java.util.concurrent.atomic.AtomicBoolean()
    internal val manualActive get() = manual.get()

    internal fun beginManualInput(): AutoCloseable? {
        if (!manual.compareAndSet(false, true)) return null
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        val release = AutoCloseable {
            if (closed.compareAndSet(false, true)) {
                manual.set(false)
                onManualInput?.invoke(false)
            }
        }
        try { onManualInput?.invoke(true) }
        catch (error: Throwable) { release.close(); throw error }
        return release
    }

    fun denials(): Set<Blocker> = buildSet {
        if (!foregroundAllowed) add(Blocker.FOREGROUND)
        if (!permissionAllowed) add(Blocker.PERMISSION)
    }

    fun snapshot(): SessionState = synchronized(lock) { state }

    // ── manual capture boundary used by PcmCapture ──────────────────────────
    // The recorder itself is the resource; it reports a real receipt after
    // AudioRecord.startRecording() and a real release after stop/release.

    /** Authorise an input start. No handler is opened here; the recorder reports [inputStarted]. */
    fun grantInput(intent: Intent, preconditions: Set<Blocker> = denials()): Boolean = synchronized(lock) {
        if (intent.owner == Owner.WAKE && manualActive) return false
        // A synchronous caller that got false will not open a queued request later.
        if (state[Resource.INPUT].state !in setOf(State.IDLE, State.ENDED, State.WAITING)) return false
        val decision = policy.reduce(state, Event.Request(Resource.INPUT, intent, preconditions))
        state = decision.state
        val lease = state[Resource.INPUT]
        lease.state == State.CHECKING && lease.intent == intent
    }

    fun inputStarted(requestId: String, generation: Long, handle: String): Boolean = synchronized(lock) {
        dispatch(Event.Acquired(Resource.INPUT, requestId, generation, handle))
        val lease = state[Resource.INPUT]
        lease.state == State.ACTIVE && lease.intent?.requestId == requestId && lease.acquiredGeneration == generation
    }

    fun inputRejected(requestId: String, generation: Long, reason: Blocker? = null) = synchronized(lock) {
        dispatch(Event.AcquireRejected(Resource.INPUT, requestId, generation, reason))
    }

    fun inputPartial(requestId: String, generation: Long, handle: String) = synchronized(lock) {
        dispatch(Event.PartialAcquire(Resource.INPUT, requestId, generation, handle))
    }

    /** Once the real worker has exited, even a failed start is a finished attempt. */
    internal fun finishInput(requestId: String, generation: Long) = synchronized(lock) {
        val intent = state[Resource.INPUT].intent
        if (intent?.requestId != requestId || intent.generation != generation) return@synchronized
        cancelInput(requestId)
        releaseObserved(Resource.INPUT, generation)
    }

    fun inputSilenced(generation: Long, silenced: Boolean) = silenced(generation, silenced)

    fun inputRouteChanged(generation: Long, lost: Boolean) = routeChanged(generation, lost)

    fun inputReadFailed(generation: Long) = readFailed(generation)

    fun cancelInput(requestId: String? = null) = synchronized(lock) {
        dispatch(Event.Cancel(Resource.INPUT, requestId))
    }

    /** Output focus was lost while this owner was playing: stop that owner only. */
    fun outputFocusLost(generation: Long) = synchronized(lock) {
        dispatch(Event.ExternalChanged(Resource.OUTPUT, Blocker.OUTPUT_FOCUS_LOST, true, generation))
    }

    /** Normal end of one spoken stretch: release focus without reviving its queue. */
    fun outputFinished(generation: Long) = synchronized(lock) {
        val lease = state[Resource.OUTPUT]
        if (lease.state == State.ACTIVE && lease.acquiredGeneration == generation) {
            dispatch(Event.Cancel(Resource.OUTPUT))
            dispatch(Event.ReleaseObserved(Resource.OUTPUT, generation))
        }
    }

    // ── communication route boundary used by HeadsetMicController ──────────

    /** Marks the one shared communication route active for the current headset owner. */
    fun routeActive(handle: String): Boolean = synchronized(lock) {
        val lease = state[Resource.ROUTE]
        if (lease.state == State.ACTIVE) return true
        if (lease.state == State.RELEASING || lease.state == State.UNRELEASED) return false
        routeGeneration += 1
        val intent = Intent(Owner.WAKE, "headset-route", routeGeneration, "communication")
        state = policy.reduce(state, Event.Request(Resource.ROUTE, intent)).state
        if (state[Resource.ROUTE].state != State.CHECKING) return false
        state = policy.reduce(state, Event.Acquired(Resource.ROUTE, intent.requestId, intent.generation, handle)).state
        state[Resource.ROUTE].state == State.ACTIVE
    }

    fun routeInactive() = synchronized(lock) {
        val lease = state[Resource.ROUTE]
        if (lease.state != State.ACTIVE) return@synchronized
        val generation = lease.acquiredGeneration ?: lease.intent?.generation ?: return@synchronized
        state = policy.reduce(state, Event.Cancel(Resource.ROUTE)).state
        state = policy.reduce(state, Event.ReleaseObserved(Resource.ROUTE, generation)).state
    }

    fun allowsFrames(generation: Long): Boolean = synchronized(lock) {
        val lease = state[Resource.INPUT]
        lease.state == AudioSessionPolicy.State.ACTIVE &&
            lease.acquiredGeneration == generation &&
            lease.intent?.generation == generation &&
            lease.blockers.keys.none { it == Blocker.INPUT_SILENCED || it == Blocker.UNKNOWN_INPUT }
    }

    fun requestInput(intent: Intent, preconditions: Set<Blocker> = emptySet(), handler: OwnerHandler): Boolean =
        request(Resource.INPUT, intent, preconditions, handler)

    fun requestOutput(intent: Intent, preconditions: Set<Blocker> = emptySet(), handler: OwnerHandler): Boolean =
        request(Resource.OUTPUT, intent, preconditions, handler)

    fun requestRoute(intent: Intent, preconditions: Set<Blocker> = emptySet(), handler: OwnerHandler): Boolean =
        request(Resource.ROUTE, intent, preconditions, handler)

    fun request(resource: Resource, intent: Intent, preconditions: Set<Blocker> = emptySet(), handler: OwnerHandler): Boolean =
        synchronized(lock) {
            handlers[resource] = handler
            handlersByGeneration[resource to intent.generation] = handler
            dispatch(Event.Request(resource, intent, preconditions))
            state[resource].state == AudioSessionPolicy.State.ACTIVE
        }

    fun cancel(resource: Resource, requestId: String? = null) = synchronized(lock) {
        dispatch(Event.Cancel(resource, requestId))
    }

    fun retry(resource: Resource, intent: Intent, preconditions: Set<Blocker> = emptySet(), handler: OwnerHandler): Boolean =
        synchronized(lock) {
            handlers[resource] = handler
            handlersByGeneration[resource to intent.generation] = handler
            dispatch(Event.Retry(resource, intent, preconditions))
            state[resource].state == AudioSessionPolicy.State.ACTIVE
        }

    fun acquired(resource: Resource, requestId: String, generation: Long, handle: String) = synchronized(lock) {
        dispatch(Event.Acquired(resource, requestId, generation, handle))
    }

    fun rejected(resource: Resource, requestId: String, generation: Long, reason: Blocker? = null) = synchronized(lock) {
        dispatch(Event.AcquireRejected(resource, requestId, generation, reason))
    }

    fun partialAcquire(resource: Resource, requestId: String, generation: Long, handle: String) = synchronized(lock) {
        dispatch(Event.PartialAcquire(resource, requestId, generation, handle))
    }

    fun staleStartCompleted(resource: Resource, requestId: String, generation: Long, handle: String) = synchronized(lock) {
        dispatch(Event.StaleStartCompleted(resource, requestId, generation, handle))
    }

    fun silenced(generation: Long, silenced: Boolean) = synchronized(lock) {
        dispatch(Event.Silenced(Resource.INPUT, generation, silenced))
    }

    fun routeChanged(generation: Long, lost: Boolean) = synchronized(lock) {
        dispatch(Event.RouteChanged(Resource.INPUT, generation, lost))
    }

    fun readFailed(generation: Long) = synchronized(lock) {
        dispatch(Event.ReadFailed(Resource.INPUT, generation))
    }

    fun externalChanged(resource: Resource, blocker: Blocker, active: Boolean, generation: Long? = null) = synchronized(lock) {
        dispatch(Event.ExternalChanged(resource, blocker, active, generation))
    }

    fun focusResult(resource: Resource, requestId: String, generation: Long, granted: Boolean) = synchronized(lock) {
        dispatch(Event.FocusResult(resource, requestId, generation, granted))
    }

    fun releaseObserved(resource: Resource, generation: Long) = synchronized(lock) {
        timeouts.remove(resource to generation)?.close()
        dispatch(Event.ReleaseObserved(resource, generation))
    }

    fun releaseTimedOut(resource: Resource, generation: Long) = synchronized(lock) {
        timeouts.remove(resource to generation)?.close()
        dispatch(Event.ReleaseTimedOut(resource, generation))
    }

    fun clearBlocker(resource: Resource, blocker: Blocker) = synchronized(lock) {
        dispatch(Event.ClearBlocker(resource, blocker))
    }

    private fun dispatch(event: Event): Decision {
        val before = state[Resource.INPUT]
        val owner = before.intent?.owner
        val conflict = (event is Event.Silenced && event.silenced) ||
            (event is Event.RouteChanged && event.lost) ||
            event is Event.ReadFailed ||
            (event is Event.ExternalChanged && event.active)
        val decision = policy.reduce(state, event)
        state = decision.state
        decision.effects.forEach(::execute)
        val after = state[Resource.INPUT]
        if (conflict && before.state == State.ACTIVE && after.state == State.RELEASING && owner != null) {
            runCatching { onCaptureInterrupted?.invoke(owner) }
        }
        return decision
    }

    private fun execute(effect: Effect) = when (effect) {
        is Effect.Acquire -> {
            val intent = effect.intent
            handlers[effect.resource] = handlers[effect.resource] ?: MissingHandler
            handlersByGeneration[effect.resource to intent.generation] = handlers.getValue(effect.resource)
            val outcome = runCatching { handlers.getValue(effect.resource).open(intent) }.getOrElse {
                AcquireOutcome.Rejected(Blocker.UNKNOWN_INPUT)
            }
            when (outcome) {
                is AcquireOutcome.Acquired ->
                    dispatch(Event.Acquired(effect.resource, intent.requestId, intent.generation, outcome.handle))
                is AcquireOutcome.Rejected ->
                    dispatch(Event.AcquireRejected(effect.resource, intent.requestId, intent.generation, outcome.reason))
                is AcquireOutcome.Partial ->
                    dispatch(Event.PartialAcquire(effect.resource, intent.requestId, intent.generation, outcome.handle))
            }
        }

        is Effect.Release -> {
            val handler = handlersByGeneration[effect.resource to effect.generation] ?: handlers[effect.resource] ?: MissingHandler
            handler.close(effect.generation, effect.handle)
            scheduleReleaseTimeout(effect.resource, effect.generation)
        }

        is Effect.CloseWarmHardware ->
            (handlers[effect.resource] ?: MissingHandler).closeWarmHardware()

        is Effect.StopPlayback ->
            (handlers[Resource.OUTPUT] ?: MissingHandler).stopPlayback(effect.owner)

        is Effect.Notify ->
            (handlers[effect.resource] ?: MissingHandler).notify(effect.resource, effect.message)
    }

    private fun scheduleReleaseTimeout(resource: Resource, generation: Long) {
        val key = resource to generation
        timeouts.remove(key)?.close()
        timeouts[key] = scheduleTimeout(releaseTimeoutMillis) {
            releaseTimedOut(resource, generation)
        }
    }

    private object MissingHandler : OwnerHandler {
        override fun open(intent: Intent): AcquireOutcome = AcquireOutcome.Rejected(Blocker.UNKNOWN_INPUT)
    }

    private companion object {
        fun timer(delayMillis: Long, action: () -> Unit): AutoCloseable {
            val timer = Timer("audio-session-release-timeout", true)
            timer.schedule(object : TimerTask() {
                override fun run() {
                    runCatching(action)
                }
            }, delayMillis)
            return AutoCloseable { timer.cancel() }
        }
    }
}
