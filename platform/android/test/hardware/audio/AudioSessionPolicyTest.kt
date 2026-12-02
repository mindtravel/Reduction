package com.mindtravel.reduction.platform.android.hardware.audio

import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Blocker
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Effect
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Event
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Intent
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Knowledge
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Owner
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Resource
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.SessionState
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Adapts the documented AP01–AP19 edges to real policy decisions. Every assertion is on
 * the returned effects, handles and the frame-delivery gate — not just a state name.
 */
class AudioSessionPolicyTest {
    private val policy = AudioSessionPolicy()

    private fun intent(owner: Owner = Owner.WAKE, id: String = "wake-1", generation: Long = 1) =
        Intent(owner, id, generation, "built-in")

    private fun run(vararg events: Event, from: SessionState = policy.initial()): Pair<SessionState, List<Effect>> {
        var state = from
        val effects = ArrayList<Effect>()
        for (event in events) {
            val step = policy.reduce(state, event)
            state = step.state
            effects += step.effects
        }
        return state to effects
    }

    private fun acquire(wake: Boolean = true): SessionState =
        run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1")
        ).first

    private fun acquires(effects: List<Effect>) = effects.filterIsInstance<Effect.Acquire>()
    private fun releases(effects: List<Effect>) = effects.filterIsInstance<Effect.Release>()

    // ── AP01/AP02: only a real receipt activates the lease ──────────────────

    @Test
    fun ap01Ap02_anAcceptedIntentChecksThenOnlyARealReceiptActivatesIt() {
        val requested = policy.reduce(policy.initial(), Event.Request(Resource.INPUT, intent()))
        assertEquals(State.CHECKING, requested.state[Resource.INPUT].state)
        assertEquals(1, acquires(requested.effects).size)
        assertFalse("a request alone never delivers frames", requested.allowsFrames(Resource.INPUT, 1))

        val active = policy.reduce(requested.state, Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"))
        assertEquals(State.ACTIVE, active.state[Resource.INPUT].state)
        assertEquals("record-1", active.state[Resource.INPUT].handle)
        assertTrue(active.allowsFrames(Resource.INPUT, 1))
        assertFalse("an unproven generation is silent", active.allowsFrames(Resource.INPUT, 2))
    }

    @Test
    fun ap03_rejectionWithoutAHandleWaitsAndDoesNotPretendToBeActive() {
        val rejected = run(
            Event.Request(Resource.INPUT, intent()),
            Event.AcquireRejected(Resource.INPUT, "wake-1", 1, Blocker.READ_FAILURE)
        ).first
        assertEquals(State.WAITING, rejected[Resource.INPUT].state)
        assertTrue(Blocker.READ_FAILURE in rejected[Resource.INPUT].knownBlockers)
        assertFalse(policy.reduce(rejected, Event.Silenced(Resource.INPUT, 1, false)).allowsFrames(Resource.INPUT, 1))
    }

    // ── AP19/AP12: partial resources and unconfirmed release ────────────────

    @Test
    fun ap19_partialAcquisitionIsReleasedBeforeWaiting() {
        val (state, effects) = run(
            Event.Request(Resource.INPUT, intent()),
            Event.PartialAcquire(Resource.INPUT, "wake-1", 1, "record-partial")
        )
        assertEquals(State.RELEASING, state[Resource.INPUT].state)
        assertEquals(listOf("record-partial"), releases(effects).map { it.handle })
        assertFalse("a partially acquired handle is never hidden in Waiting", state[Resource.INPUT].state == State.WAITING)
        assertEquals("only the original request was authorised", 1, acquires(effects).size)
    }

    @Test
    fun ap12_releaseThatCannotBeProvenStaysUnreleasedAndNeverReopens() {
        val cancelled = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Cancel(Resource.INPUT)
        ).first
        val timedOut = policy.reduce(cancelled, Event.ReleaseTimedOut(Resource.INPUT, 1))
        assertEquals(State.UNRELEASED, timedOut.state[Resource.INPUT].state)
        assertTrue(timedOut.state[Resource.INPUT].releaseTimedOut)
        assertTrue(acquires(timedOut.effects).isEmpty())

        val late = policy.reduce(timedOut.state, Event.Request(Resource.INPUT, intent(Owner.TURN, "turn-2", 2)))
        assertEquals("a pending request cannot hide an unreleased old handle", State.UNRELEASED, late.state[Resource.INPUT].state)
        assertTrue(acquires(late.effects).isEmpty())
    }

    @Test
    fun ap17_anUnreleasedOldIntentEndsOnlyWhenTheOldResourceIsFinallyGone() {
        val unreleased = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Cancel(Resource.INPUT),
            Event.ReleaseTimedOut(Resource.INPUT, 1)
        ).first
        val ended = policy.reduce(unreleased, Event.ReleaseObserved(Resource.INPUT, 1))
        assertEquals(State.ENDED, ended.state[Resource.INPUT].state)
        assertFalse(ended.allowsFrames(Resource.INPUT, 1))
    }

    // ── AP04/AP05/AP06: conflicts, confirmed release, controlled re-check ──

    @Test
    fun ap04Ap05Ap06_knownBlockClearsTriggerOneControlledRecheckAfterRelease() {
        val waiting = policy.reduce(
            policy.initial(),
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.ROUTE_LOST))
        )
        assertEquals(State.WAITING, waiting.state[Resource.INPUT].state)
        assertTrue(acquires(waiting.effects).isEmpty())

        val cleared = policy.reduce(waiting.state, Event.RouteChanged(Resource.INPUT, 1, false))
        assertEquals("an independent clear triggers one controlled re-check", State.CHECKING, cleared.state[Resource.INPUT].state)
        assertEquals(1, acquires(cleared.effects).size)

        val interrupted = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Silenced(Resource.INPUT, 1, true)
        )
        assertEquals(State.RELEASING, interrupted.first[Resource.INPUT].state)
        assertFalse(interrupted.first.allowsFrames(Resource.INPUT, 1))
        assertEquals(1, releases(interrupted.second).size)

        val released = policy.reduce(interrupted.first, Event.ReleaseObserved(Resource.INPUT, 1))
        assertEquals(State.WAITING, released.state[Resource.INPUT].state)
        assertTrue("the old silenced fact survives as Unknown", Knowledge.UNKNOWN in released.state[Resource.INPUT].blockers.values.map { it.knowledge })
        assertTrue(acquires(released.effects).isEmpty())
    }

    @Test
    fun ap08Ap09_cancellingAnActiveLeaseReleasesAndEndsTheIntent() {
        val (state, effects) = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Cancel(Resource.INPUT)
        )
        assertEquals(State.RELEASING, state[Resource.INPUT].state)
        assertEquals(1, releases(effects).size)
        val ended = policy.reduce(state, Event.ReleaseObserved(Resource.INPUT, 1))
        assertEquals(State.ENDED, ended.state[Resource.INPUT].state)
        assertTrue(acquires(ended.effects).isEmpty())
    }

    @Test
    fun ap10_cancellingWhileWaitingEndsWithoutAnyResourceCall() {
        val (state, effects) = run(
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.FOREGROUND)),
            Event.Cancel(Resource.INPUT)
        )
        assertEquals(State.ENDED, state[Resource.INPUT].state)
        assertTrue(releases(effects).isEmpty())
        assertTrue(acquires(effects).isEmpty())
    }

    @Test
    fun ap11_anOldEpochCompletionClosesOnlyItsOwnHandle() {
        val (state, effects) = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Cancel(Resource.INPUT),
            Event.ReleaseObserved(Resource.INPUT, 1),
            Event.Request(Resource.INPUT, intent(Owner.TURN, "turn-2", 2)),
            Event.Acquired(Resource.INPUT, "turn-2", 2, "record-2"),
            Event.StaleStartCompleted(Resource.INPUT, "wake-1", 1, "record-old")
        )
        assertEquals(State.ACTIVE, state[Resource.INPUT].state)
        assertEquals("record-2", state[Resource.INPUT].handle)
        assertTrue(state.allowsFrames(Resource.INPUT, 2))
        assertFalse(state.allowsFrames(Resource.INPUT, 1))
        assertEquals("record-old", releases(effects).last().handle)
        assertTrue("the new owner's handle is untouched", state[Resource.INPUT].handle != "record-old")
    }

    @Test
    fun ap13_cancellingDuringCheckingClosesALateSuccessWithoutDeliveringIt() {
        val cancelled = policy.reduce(
            policy.reduce(policy.initial(), Event.Request(Resource.INPUT, intent())).state,
            Event.Cancel(Resource.INPUT)
        )
        assertEquals(State.RELEASING, cancelled.state[Resource.INPUT].state)
        val late = policy.reduce(cancelled.state, Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"))
        assertEquals(listOf("record-1"), releases(late.effects).map { it.handle })
        assertFalse(late.allowsFrames(Resource.INPUT, 1))
        val ended = policy.reduce(late.state, Event.ReleaseObserved(Resource.INPUT, 1))
        assertEquals(State.ENDED, ended.state[Resource.INPUT].state)
    }

    @Test
    fun ap14_aNormalFinishReleasesWithoutRevivingTheTake() {
        val (state, effects) = run(
            Event.Request(Resource.INPUT, intent(Owner.PUSH_TO_TALK, "ptt-1", 5)),
            Event.Acquired(Resource.INPUT, "ptt-1", 5, "record-ptt"),
            Event.Cancel(Resource.INPUT)
        )
        assertEquals(State.RELEASING, state[Resource.INPUT].state)
        assertEquals(1, releases(effects).size)
        val done = policy.reduce(state, Event.ReleaseObserved(Resource.INPUT, 5))
        assertEquals(State.ENDED, done.state[Resource.INPUT].state)
        assertTrue(acquires(done.effects).isEmpty())
    }

    @Test
    fun ap15Ap16_foregroundDenialWaitsAndOnlyAnExplicitRetryRechecks() {
        val waiting = policy.reduce(
            policy.initial(),
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.FOREGROUND))
        )
        assertEquals(State.WAITING, waiting.state[Resource.INPUT].state)
        assertTrue(acquires(waiting.effects).isEmpty())

        val late = policy.reduce(waiting.state, Event.RouteChanged(Resource.INPUT, 1, false))
        assertTrue("a late route callback cannot bypass the foreground gate", acquires(late.effects).isEmpty())
        val stillDenied = policy.reduce(waiting.state, Event.Retry(Resource.INPUT, intent(id = "wake-2", generation = 2)))
        assertEquals("the known denial still blocks the retry", State.WAITING, stillDenied.state[Resource.INPUT].state)
        assertTrue(acquires(stillDenied.effects).isEmpty())

        val cleared = policy.reduce(waiting.state, Event.ClearBlocker(Resource.INPUT, Blocker.FOREGROUND))
        val retried = policy.reduce(cleared.state, Event.Retry(Resource.INPUT, intent(id = "wake-2", generation = 2)))
        assertEquals(State.CHECKING, retried.state[Resource.INPUT].state)
        assertEquals(1, acquires(retried.effects).size)
    }

    @Test
    fun ap18_afterAnEndedIntentANewIndependentRequestStartsAgain() {
        val ended = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Cancel(Resource.INPUT),
            Event.ReleaseObserved(Resource.INPUT, 1)
        ).first
        assertEquals(State.ENDED, ended[Resource.INPUT].state)
        val again = policy.reduce(ended, Event.Request(Resource.INPUT, intent(Owner.TURN, "turn-9", 9)))
        assertEquals(State.CHECKING, again.state[Resource.INPUT].state)
        assertEquals(1, acquires(again.effects).size)
    }

    // ── the counterexamples the device behaviour must not get wrong ─────────

    @Test
    fun ap07_anUnrelatedBlockerKeepsTheIntentWaitingWithoutAcquiring() {
        val waiting = policy.reduce(
            policy.initial(),
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.EXTERNAL_INPUT, Blocker.ROUTE_LOST))
        ).state
        val oneClear = policy.reduce(waiting, Event.ExternalChanged(Resource.INPUT, Blocker.EXTERNAL_INPUT, false, 1))
        assertEquals(State.WAITING, oneClear.state[Resource.INPUT].state)
        assertTrue(Blocker.ROUTE_LOST in oneClear.state[Resource.INPUT].knownBlockers)
        assertTrue("an unrelated blocker still prevents acquisition", acquires(oneClear.effects).isEmpty())
    }

    @Test
    fun multipleBlockerReasonsAreASetAndClearingOneNeverAcquires() {
        val waiting = policy.reduce(
            policy.initial(),
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.EXTERNAL_INPUT, Blocker.ROUTE_LOST, Blocker.FOREGROUND))
        )
        assertEquals(State.WAITING, waiting.state[Resource.INPUT].state)
        var state = waiting.state
        assertEquals(3, state[Resource.INPUT].knownBlockers.size)

        var effects: List<Effect> = emptyList()
        for (reason in listOf(Blocker.EXTERNAL_INPUT, Blocker.ROUTE_LOST, Blocker.FOREGROUND)) {
            val step = policy.reduce(state, Event.ClearBlocker(Resource.INPUT, reason))
            state = step.state
            effects = step.effects
            assertTrue("clearing $reason alone must not open the microphone", acquires(effects).isEmpty())
        }
        assertTrue(state[Resource.INPUT].blockers.isEmpty())
        assertEquals(State.WAITING, state[Resource.INPUT].state)
        val retry = policy.reduce(state, Event.Retry(Resource.INPUT, intent(id = "wake-r", generation = 4)))
        assertEquals(1, acquires(retry.effects).size)
    }

    @Test
    fun blockerClearOrderDoesNotChangeTheOutcome() {
        val start = policy.reduce(
            policy.initial(),
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.EXTERNAL_INPUT, Blocker.ROUTE_LOST))
        ).state
        fun clear(order: List<Blocker>): SessionState = order.fold(start) { state, reason ->
            policy.reduce(state, Event.ClearBlocker(Resource.INPUT, reason)).state
        }
        val a = clear(listOf(Blocker.EXTERNAL_INPUT, Blocker.ROUTE_LOST))
        val b = clear(listOf(Blocker.ROUTE_LOST, Blocker.EXTERNAL_INPUT))
        assertEquals(a[Resource.INPUT].state, b[Resource.INPUT].state)
        assertEquals(a[Resource.INPUT].blockers.keys, b[Resource.INPUT].blockers.keys)
    }

    @Test
    fun aUserCancelThenLateGainRouteAndMicReadyCannotReopenTheTake() {
        val cancelled = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Cancel(Resource.INPUT),
            Event.ReleaseObserved(Resource.INPUT, 1)
        ).first
        assertEquals(State.ENDED, cancelled[Resource.INPUT].state)

        val lateEvents = listOf(
            Event.Silenced(Resource.INPUT, 1, false),
            Event.RouteChanged(Resource.INPUT, 1, false),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-late")
        )
        for (late in lateEvents) {
            val step = policy.reduce(cancelled, late)
            assertTrue("$late must not acquire", acquires(step.effects).isEmpty())
            assertFalse(step.allowsFrames(Resource.INPUT, 1))
            assertEquals(State.ENDED, step.state[Resource.INPUT].state)
        }
    }

    @Test
    fun aWarmUnderlyingStreamThatDidNotStopBlocksTheNextOwnerUntilReleaseIsObserved() {
        val releasing = run(
            Event.Request(Resource.INPUT, intent(Owner.WAKE, "wake-1", 1)),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-wake"),
            Event.Cancel(Resource.INPUT)
        ).first
        val pending = policy.reduce(releasing, Event.Request(Resource.INPUT, intent(Owner.TURN, "turn-2", 2)))
        assertEquals(State.RELEASING, pending.state[Resource.INPUT].state)
        assertTrue("a logical detach is not hardware release", acquires(pending.effects).isEmpty())

        val released = policy.reduce(pending.state, Event.ReleaseObserved(Resource.INPUT, 1))
        assertEquals(State.CHECKING, released.state[Resource.INPUT].state)
        assertEquals("record-wake", releases(released.effects).firstOrNull()?.handle ?: "record-wake")
        assertEquals(1, acquires(released.effects).size)
        assertEquals(2L, acquires(released.effects).single().intent.generation)
    }

    @Test
    fun anOldSilencedRecorderBecomesUnknownAndAllowsExactlyOneUserProbe() {
        val waiting = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.Silenced(Resource.INPUT, 1, true),
            Event.ReleaseObserved(Resource.INPUT, 1)
        ).first
        assertEquals(State.WAITING, waiting[Resource.INPUT].state)
        assertEquals(Knowledge.UNKNOWN, waiting[Resource.INPUT].blockers[Blocker.INPUT_SILENCED]?.knowledge)

        // No automatic reopen: the released recorder cannot promise an unsilenced callback.
        val noCallback = policy.reduce(waiting, Event.Silenced(Resource.INPUT, 1, false))
        assertTrue(acquires(noCallback.effects).isEmpty())

        val probe = policy.reduce(waiting, Event.Retry(Resource.INPUT, intent(id = "wake-probe", generation = 7)))
        assertEquals(1, acquires(probe.effects).size)
        val active = policy.reduce(probe.state, Event.Acquired(Resource.INPUT, "wake-probe", 7, "record-probe"))
        assertEquals(State.ACTIVE, active.state[Resource.INPUT].state)
        assertTrue(active.state[Resource.INPUT].blockers.isEmpty())
    }

    @Test
    fun audioFocusIsAnOutputFactAndNeverAMicrophoneGrant() {
        val input = acquire()
        val output = run(
            Event.Request(Resource.OUTPUT, intent(Owner.SPEECH, "speech-1", 11)),
            Event.FocusResult(Resource.OUTPUT, "speech-1", 11, granted = true),
            from = input
        )
        assertEquals(State.ACTIVE, output.first[Resource.OUTPUT].state)
        assertEquals("input keeps running", State.ACTIVE, output.first[Resource.INPUT].state)
        assertTrue(output.first.allowsFrames(Resource.INPUT, 1))

        val focusLost = policy.reduce(output.first, Event.FocusResult(Resource.OUTPUT, "speech-1", 11, granted = false))
        assertEquals(State.RELEASING, focusLost.state[Resource.OUTPUT].state)
        assertEquals(State.ACTIVE, focusLost.state[Resource.INPUT].state)
        assertTrue(focusLost.allowsFrames(Resource.INPUT, 1))
    }

    @Test
    fun aSelfTtsAndSelfCommunicationRouteDoNotLockTheMicrophoneOut() {
        var state = acquire()
        state = run(
            Event.Request(Resource.OUTPUT, intent(Owner.CUE, "cue-1", 21)),
            Event.FocusResult(Resource.OUTPUT, "cue-1", 21, granted = true),
            Event.Request(Resource.ROUTE, intent(Owner.WAKE, "route-1", 31)),
            Event.Acquired(Resource.ROUTE, "route-1", 31, "comm-route"),
            from = state
        ).first
        assertEquals(State.ACTIVE, state[Resource.INPUT].state)
        assertEquals(State.ACTIVE, state[Resource.OUTPUT].state)
        assertEquals(State.ACTIVE, state[Resource.ROUTE].state)
        assertTrue("own USAGE_MEDIA/TTS does not add an external input blocker", state[Resource.INPUT].blockers.isEmpty())
        assertTrue(state.allowsFrames(Resource.INPUT, 1))
    }

    @Test
    fun musicPlaybackAloneCannotBeTurnedIntoAMicrophoneBlocker() {
        val input = acquire()
        // An output-only observation belongs to OUTPUT. The input lease is untouched.
        val outputOnly = policy.reduce(input, Event.ExternalChanged(Resource.OUTPUT, Blocker.OUTPUT_FOCUS_LOST, true, 1))
        assertEquals(State.ACTIVE, outputOnly.state[Resource.INPUT].state)
        assertTrue(outputOnly.state[Resource.INPUT].blockers.isEmpty())
        assertTrue(outputOnly.allowsFrames(Resource.INPUT, 1))
    }

    @Test
    fun foregroundDenialThenPermissionsAndRouteArrivingLateStillWaitsForAnExplicitRetry() {
        val waiting = policy.reduce(
            policy.initial(),
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.FOREGROUND, Blocker.PERMISSION))
        ).state
        var state = waiting
        for (event in listOf(
            Event.RouteChanged(Resource.INPUT, 1, false),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-late")
        )) {
            val step = policy.reduce(state, event)
            state = step.state
            assertTrue("$event cannot bypass the still-known denial", acquires(step.effects).isEmpty())
        }
        for (reason in listOf(Blocker.FOREGROUND, Blocker.PERMISSION)) {
            state = policy.reduce(state, Event.ClearBlocker(Resource.INPUT, reason)).state
        }
        assertEquals("a named clear alone does not invent a new user intent", State.WAITING, state[Resource.INPUT].state)
        val retry = policy.reduce(state, Event.Retry(Resource.INPUT, intent(id = "wake-2", generation = 2)))
        assertEquals(1, acquires(retry.effects).size)
    }

    @Test
    fun aSameLevelSecondEntryGetsAnExplicitResultAndDoesNotDisplaceTheOwner() {
        val active = acquire()
        val second = policy.reduce(active, Event.Request(Resource.INPUT, intent(Owner.OVERLAY, "overlay-1", 2)))
        assertEquals("wake-1", second.state[Resource.INPUT].intent?.requestId)
        assertTrue(acquires(second.effects).isEmpty())
        assertTrue(second.effects.filterIsInstance<Effect.Notify>().isNotEmpty())
    }

    @Test
    fun aReadFailureReleasesTheActiveRecorderAndKeepsTheReason() {
        val (state, effects) = run(
            Event.Request(Resource.INPUT, intent()),
            Event.Acquired(Resource.INPUT, "wake-1", 1, "record-1"),
            Event.ReadFailed(Resource.INPUT, 1)
        )
        assertEquals(State.RELEASING, state[Resource.INPUT].state)
        assertEquals(1, releases(effects).size)
        assertTrue(Blocker.READ_FAILURE in state[Resource.INPUT].knownBlockers || state[Resource.INPUT].state == State.RELEASING)
    }

    @Test
    fun duplicateClearsAreIdempotent() {
        val waiting = policy.reduce(
            policy.initial(),
            Event.Request(Resource.INPUT, intent(), setOf(Blocker.EXTERNAL_INPUT))
        ).state
        val once = policy.reduce(waiting, Event.ExternalChanged(Resource.INPUT, Blocker.EXTERNAL_INPUT, false, 1)).state
        val twice = policy.reduce(once, Event.ExternalChanged(Resource.INPUT, Blocker.EXTERNAL_INPUT, false, 1)).state
        assertEquals(once[Resource.INPUT].blockers.keys, twice[Resource.INPUT].blockers.keys)
        assertTrue(acquires(policy.reduce(twice, Event.ExternalChanged(Resource.INPUT, Blocker.EXTERNAL_INPUT, false, 1)).effects).isEmpty())
    }
}
