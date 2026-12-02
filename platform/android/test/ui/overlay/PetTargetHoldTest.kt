package com.mindtravel.reduction.platform.android.ui.overlay

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PetTargetHoldTest {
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
