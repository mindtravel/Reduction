package com.mindtravel.reduction.platform.android.ui.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PetTargetHoldTest {
    @Test fun onlyReleaseCanAuthorizeTheMatchingTranscript() {
        val talk = PetTalk("one", hold = true)
        assertTrue(talk.holding)
        assertNull(talk.destinationFor("one"))
        assertTrue(talk.stop(HoldIntent.SCREEN))
        assertFalse(talk.holding)
        assertFalse(talk.stop(HoldIntent.SEND))
        assertNull(talk.destinationFor("old"))
        assertTrue(talk.destinationFor("one") == HoldIntent.SCREEN)
    }

    @Test fun cancellationCannotBeReversedByALateRelease() {
        val talk = PetTalk("one", hold = true)
        assertFalse(talk.stop(HoldIntent.CANCEL))
        assertFalse(talk.stop(HoldIntent.SEND))
        assertNull(talk.destinationFor("one"))
    }

    @Test fun menuRecordingWaitsForAnExplicitStop() {
        val talk = PetTalk("menu", hold = false)
        assertFalse(talk.holding)
        assertNull(talk.destinationFor("menu"))
        assertTrue(talk.stop(HoldIntent.SEND))
        assertTrue(talk.destinationFor("menu") == HoldIntent.SEND)
    }

    @Test fun releaseIntentUsesTheLastPointerPosition() {
        assertTrue(holdIntent(0f, 0f, 60) == HoldIntent.SEND)
        assertTrue(holdIntent(-60f, 0f, 60) == HoldIntent.SCREEN)
        assertTrue(holdIntent(60f, 0f, 60) == HoldIntent.SCREEN)
        assertTrue(holdIntent(-80f, -60f, 60) == HoldIntent.CANCEL)
        assertTrue(holdIntent(-59f, -59f, 60) == HoldIntent.SEND)
    }

    @Test fun aBriefPassCanNeverConfirmEitherAction() {
        for (action in listOf(PetAction.RECORD, PetAction.CAPTURE)) {
            val hold = PetTargetHold(8f)
            assertFalse(hold.update(action, 20f, 20f, 100)!!.ready)
            assertFalse(hold.update(action, 20f, 20f, 359)!!.ready)
            assertTrue(hold.update(action, 22f, 20f, 360)!!.ready)
        }
    }

    @Test fun leavingMovingOrChangingTargetsRestartsTheHold() {
        val hold = PetTargetHold(8f)
        hold.update(PetAction.RECORD, 20f, 20f, 100)
        assertFalse(hold.update(PetAction.RECORD, 27f, 27f, 361)!!.ready)
        assertFalse(hold.update(PetAction.CAPTURE, 27f, 27f, 700)!!.ready)
        assertNull(hold.update(null, 27f, 27f, 999))
        assertFalse(hold.update(PetAction.CAPTURE, 27f, 27f, 1_000)!!.ready)
        hold.reset()
        assertFalse(hold.update(PetAction.CAPTURE, 27f, 27f, 1_500)!!.ready)
    }
}
