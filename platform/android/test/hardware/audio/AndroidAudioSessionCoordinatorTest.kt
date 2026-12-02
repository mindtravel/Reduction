package com.mindtravel.reduction.platform.android.hardware.audio

import com.mindtravel.reduction.platform.android.audio.AndroidAudioSessionCoordinator
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Blocker
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Intent
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Owner
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.Resource
import com.mindtravel.reduction.platform.android.audio.AudioSessionPolicy.State
import com.mindtravel.reduction.platform.android.audio.AndroidAudioSessionCoordinator.AcquireOutcome
import com.mindtravel.reduction.platform.android.audio.AndroidAudioSessionCoordinator.OwnerHandler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

class AndroidAudioSessionCoordinatorTest {
    private class ManualTimeouts {
        val actions = ArrayList<() -> Unit>()
        fun schedule(@Suppress("UNUSED_PARAMETER") milliseconds: Long, action: () -> Unit): AutoCloseable {
            actions += action
            return AutoCloseable { actions.remove(action) }
        }
        fun fireAll() = actions.toList().also { actions.clear() }.forEach { it() }
    }

    private class Handler(
        private val name: String,
        private val result: (Intent) -> AcquireOutcome = { AcquireOutcome.Acquired("$name-${it.generation}") },
        private val releaseObserved: Boolean = false,
        private val coordinator: () -> AndroidAudioSessionCoordinator? = { null }
    ) : OwnerHandler {
        val opens = Collections.synchronizedList(ArrayList<Intent>())
        val closes = Collections.synchronizedList(ArrayList<Pair<Long, String?>>())
        val warmCloses = Collections.synchronizedList(ArrayList<Unit>())
        val stoppedOwners = Collections.synchronizedList(ArrayList<Owner>())
        val notices = Collections.synchronizedList(ArrayList<String>())

        override fun open(intent: Intent): AcquireOutcome {
            opens += intent
            return result(intent)
        }

        override fun close(generation: Long, handle: String?) {
            closes += generation to handle
            if (releaseObserved) coordinator()?.releaseObserved(Resource.INPUT, generation)
        }

        override fun closeWarmHardware() { warmCloses += Unit }
        override fun stopPlayback(owner: Owner) { stoppedOwners += owner }
        override fun notify(resource: Resource, message: String) { notices += message }
    }

    private fun intent(owner: Owner = Owner.WAKE, id: String = "wake-1", generation: Long = 1, resumable: Boolean = true) =
        Intent(owner, id, generation, "built-in", resumable)

    @Test
    fun partialAcquisitionIsReleasesTheRealHandleBeforeWaiting() {
        val timeouts = ManualTimeouts()
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = timeouts::schedule)
        val handler = Handler("partial", result = { AcquireOutcome.Partial("partial-1") })
        assertFalse(coordinator.requestInput(intent(), handler = handler))
        assertEquals(State.RELEASING, coordinator.snapshot()[Resource.INPUT].state)
        assertEquals(1, handler.opens.size)
        assertEquals(listOf(1L to "partial-1"), handler.closes)
        coordinator.releaseObserved(Resource.INPUT, 1)
        assertEquals(State.WAITING, coordinator.snapshot()[Resource.INPUT].state)
        assertEquals("a partial handle is never silently retried", 1, handler.opens.size)
    }

    @Test
    fun aReleaseThatIsNotObservedTimesOutIntoUnreleasedAndCannotHideANewRequest() {
        val timeouts = ManualTimeouts()
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = timeouts::schedule)
        val handler = Handler("record")
        assertTrue(coordinator.requestInput(intent(), handler = handler))
        coordinator.cancel(Resource.INPUT)
        assertEquals(1, handler.closes.size)
        timeouts.fireAll()
        assertEquals(State.UNRELEASED, coordinator.snapshot()[Resource.INPUT].state)
        assertTrue(Blocker.RELEASE_TIMEOUT in coordinator.snapshot()[Resource.INPUT].knownBlockers)

        val second = Handler("second")
        assertFalse(coordinator.requestInput(intent(Owner.TURN, "turn-2", 2), handler = second))
        assertEquals("the unreleased old handle is not hidden by a new request", 0, second.opens.size)
        assertEquals(State.UNRELEASED, coordinator.snapshot()[Resource.INPUT].state)
    }

    @Test
    fun foregroundDenialStaysWaitingUntilTheFactClearsAndTheUserRetries() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val handler = Handler("record")
        assertFalse(coordinator.requestInput(intent(), setOf(Blocker.FOREGROUND), handler))
        assertEquals(State.WAITING, coordinator.snapshot()[Resource.INPUT].state)
        assertEquals(0, handler.opens.size)
        coordinator.routeChanged(1, false)
        assertEquals("a late route callback is not a foreground grant", 0, handler.opens.size)
        coordinator.clearBlocker(Resource.INPUT, Blocker.FOREGROUND)
        assertEquals("clearing a fact alone does not invent a new request", 0, handler.opens.size)
        assertTrue(coordinator.retry(Resource.INPUT, intent(id = "wake-2", generation = 2), handler = handler))
        assertEquals(1, handler.opens.size)
        assertTrue(coordinator.allowsFrames(2))
    }

    @Test
    fun lateGainRouteAndMicReadyAfterUserCancelCannotOpenTheTakeOrDeliverFrames() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val handler = Handler("record")
        assertTrue(coordinator.requestInput(intent(), handler = handler))
        val oldHandle = coordinator.snapshot()[Resource.INPUT].handle
        coordinator.cancel(Resource.INPUT)
        coordinator.silenced(1, false)
        coordinator.routeChanged(1, false)
        coordinator.staleStartCompleted(Resource.INPUT, "wake-1", 1, "late-handle")
        assertEquals(State.RELEASING, coordinator.snapshot()[Resource.INPUT].state)
        assertFalse(coordinator.allowsFrames(1))
        assertEquals("the old handle was closed, not adopted", oldHandle, coordinator.snapshot()[Resource.INPUT].handle)
        coordinator.releaseObserved(Resource.INPUT, 1)
        assertEquals(State.ENDED, coordinator.snapshot()[Resource.INPUT].state)
        assertFalse(coordinator.allowsFrames(1))
    }

    @Test
    fun anOldEpochCompletionClosesOnlyItsOwnHandleAndNeverTheNewOwner() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val first = Handler("wake")
        assertTrue(coordinator.requestInput(intent(Owner.WAKE, "wake-1", 1), handler = first))
        coordinator.cancel(Resource.INPUT)
        coordinator.releaseObserved(Resource.INPUT, 1)
        val second = Handler("turn")
        assertTrue(coordinator.requestInput(intent(Owner.TURN, "turn-2", 2), handler = second))
        coordinator.staleStartCompleted(Resource.INPUT, "wake-1", 1, "wake-late")
        assertEquals(State.ACTIVE, coordinator.snapshot()[Resource.INPUT].state)
        assertEquals("turn-2", coordinator.snapshot()[Resource.INPUT].intent?.requestId)
        assertTrue(coordinator.allowsFrames(2))
        assertFalse(coordinator.allowsFrames(1))
        assertTrue("the late completion is closed", first.closes.any { it.second == "wake-late" })
    }

    @Test
    fun aLogicalDetachDoesNotCountAsWarmHardwareRelease() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val warm = Handler("warm")
        assertTrue(coordinator.requestInput(intent(Owner.WAKE, "wake-1", 1), handler = warm))
        coordinator.cancel(Resource.INPUT)
        assertEquals("logical detach asked for release", 1, warm.closes.size)
        assertTrue(warm.warmCloses.isNotEmpty())
        val next = Handler("turn")
        assertFalse(coordinator.requestInput(intent(Owner.TURN, "turn-2", 2, resumable = false), handler = next))
        assertEquals("the next owner cannot open before the shared hardware is really gone", 0, next.opens.size)
        coordinator.releaseObserved(Resource.INPUT, 1)
        assertEquals(State.ACTIVE, coordinator.snapshot()[Resource.INPUT].state)
        assertEquals("the valid original intent is re-checked once", 1, next.opens.size)
        assertTrue(coordinator.allowsFrames(2))
    }

    @Test
    fun ownTtsAndOwnCommunicationRouteDoNotLockTheMicrophoneOut() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val microphone = Handler("mic")
        assertTrue(coordinator.requestInput(intent(), handler = microphone))
        assertTrue(coordinator.requestOutput(intent(Owner.SPEECH, "speech-1", 11), handler = Handler("speech")))
        assertTrue(coordinator.requestRoute(intent(Owner.WAKE, "route-1", 31), handler = Handler("route")))
        assertTrue(coordinator.allowsFrames(1))
        assertTrue(coordinator.snapshot()[Resource.INPUT].blockers.isEmpty())
        coordinator.externalChanged(Resource.OUTPUT, Blocker.OUTPUT_FOCUS_LOST, true, 11)
        assertEquals(State.ACTIVE, coordinator.snapshot()[Resource.INPUT].state)
        assertTrue(coordinator.allowsFrames(1))
    }

    @Test
    fun outputFocusLossStopsOnlyTheOutputOwnerAndNeverBlocksMicrophoneFrames() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val microphone = Handler("mic")
        assertTrue(coordinator.requestInput(intent(), handler = microphone))
        val speech = Handler("speech")
        assertTrue(coordinator.requestOutput(intent(Owner.SPEECH, "speech-1", 11, resumable = false), handler = speech))

        coordinator.focusResult(Resource.OUTPUT, "speech-1", 11, granted = false)
        assertEquals(State.RELEASING, coordinator.snapshot()[Resource.OUTPUT].state)
        assertEquals(State.ACTIVE, coordinator.snapshot()[Resource.INPUT].state)
        assertTrue(coordinator.allowsFrames(1))
        assertTrue("the speaking owner is stopped", Owner.SPEECH in speech.stoppedOwners)
        assertTrue("the microphone was not opened again", microphone.opens.size == 1)
    }

    @Test
    fun onlyAPreemptionNotifiesTheActivePttOwnerWhileANormalReleaseDoesNot() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val interrupted = java.util.Collections.synchronizedList(ArrayList<Owner>())
        coordinator.onCaptureInterrupted = { interrupted += it }
        val ptt = Handler("ptt")
        assertTrue(coordinator.requestInput(intent(Owner.PUSH_TO_TALK, "ptt-1", 1, resumable = false), handler = ptt))
        coordinator.silenced(1, true)
        assertEquals(listOf(Owner.PUSH_TO_TALK), interrupted.toList())
        coordinator.releaseObserved(Resource.INPUT, 1)

        val second = Handler("ptt-2")
        assertTrue(coordinator.requestInput(intent(Owner.PUSH_TO_TALK, "ptt-2", 2, resumable = false), handler = second))
        coordinator.cancel(Resource.INPUT)
        assertEquals("a user release is not an interruption", listOf(Owner.PUSH_TO_TALK), interrupted.toList())
    }

    @Test
    fun wakeWaitsForAClearWhilePttIsEndedAndNeverResumesAfterPreemption() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        val wake = Handler("wake")
        assertTrue(coordinator.requestInput(intent(Owner.WAKE, "wake-1", 1, resumable = true), handler = wake))
        coordinator.silenced(1, true)
        coordinator.releaseObserved(Resource.INPUT, 1)
        assertEquals("a resumable wake intent waits", State.WAITING, coordinator.snapshot()[Resource.INPUT].state)
        coordinator.routeChanged(1, false)
        assertEquals("only the unknown old silence remains; no automatic reopen", 1, wake.opens.size)
        assertTrue(coordinator.retry(Resource.INPUT, intent(Owner.WAKE, "wake-probe", 3, resumable = true), handler = wake))
        assertEquals("an explicit user probe re-checks once", 2, wake.opens.size)
        assertEquals(State.ACTIVE, coordinator.snapshot()[Resource.INPUT].state)
        coordinator.cancel(Resource.INPUT)
        coordinator.releaseObserved(Resource.INPUT, 3)

        val ptt = Handler("ptt")
        assertTrue(coordinator.requestInput(intent(Owner.PUSH_TO_TALK, "ptt-1", 2, resumable = false), handler = ptt))
        coordinator.silenced(2, true)
        coordinator.releaseObserved(Resource.INPUT, 2)
        assertEquals("a released take ends", State.ENDED, coordinator.snapshot()[Resource.INPUT].state)
        coordinator.routeChanged(2, false)
        coordinator.externalChanged(Resource.INPUT, Blocker.EXTERNAL_INPUT, false, 2)
        assertEquals("a take is never auto-reopened", 1, ptt.opens.size)
        assertEquals(State.ENDED, coordinator.snapshot()[Resource.INPUT].state)
    }

    @Test
    fun normalPttSubmitsOnceWhileAnInterruptedTakeSubmitsZeroAndIsNotResumed() {
        val coordinator = AndroidAudioSessionCoordinator(scheduleTimeout = ManualTimeouts()::schedule)
        var submissions = 0
        fun newTake(id: String, generation: Long) = Handler("ptt", result = { AcquireOutcome.Acquired("$id-handle") })
        val normal = newTake("ptt-normal", 1)
        assertTrue(coordinator.requestInput(intent(Owner.PUSH_TO_TALK, "ptt-normal", 1, resumable = false), handler = normal))
        // Release-to-send happens once, after the real recorder owner is gone.
        coordinator.cancel(Resource.INPUT)
        coordinator.releaseObserved(Resource.INPUT, 1)
        submissions++
        assertEquals(1, submissions)

        val interrupted = newTake("ptt-interrupted", 2)
        assertTrue(coordinator.requestInput(intent(Owner.PUSH_TO_TALK, "ptt-interrupted", 2, resumable = false), handler = interrupted))
        coordinator.silenced(2, true)
        assertFalse(coordinator.allowsFrames(2))
        assertEquals(State.RELEASING, coordinator.snapshot()[Resource.INPUT].state)
        // Releasing the button after the interruption is not a send.
        coordinator.cancel(Resource.INPUT)
        coordinator.releaseObserved(Resource.INPUT, 2)
        assertEquals("an interrupted take never becomes a normal submit", 1, submissions)
        assertEquals(State.ENDED, coordinator.snapshot()[Resource.INPUT].state)

        // A new press gets a new identity and can submit once.
        val next = newTake("ptt-next", 3)
        assertTrue(coordinator.requestInput(intent(Owner.PUSH_TO_TALK, "ptt-next", 3, resumable = false), handler = next))
        assertTrue(coordinator.allowsFrames(3))
        coordinator.cancel(Resource.INPUT)
        coordinator.releaseObserved(Resource.INPUT, 3)
        submissions++
        assertEquals(2, submissions)
    }
}
