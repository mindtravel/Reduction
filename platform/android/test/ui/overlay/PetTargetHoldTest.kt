package com.mindtravel.reduction.platform.android.ui.overlay

import com.mindtravel.reduction.runtime.api.events.NativeEvent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PetTargetHoldTest {
    @Test fun petVoiceMatchesDocumentedTransitions() {
        val screen = PetScreen()
        val observed = JSONArray()
        var talk = PetTalk("early", hold = true)
        fun record(event: String) {
            val state = if (screen.pending) "capture" else talk.phase.name.lowercase()
            observed.put(JSONObject().put("event", event).put("state", state))
        }
        record("PV01")
        assertFalse("PV02 early release cannot transcribe", talk.stop(HoldIntent.SEND))
        assertFalse(talk.started("early"))
        record("PV02")
        fun speaking(id: String) {
            talk = PetTalk(id, hold = true)
            record("PV01")
            assertTrue(talk.started(id))
            record("PV03")
        }
        speaking("cancel")
        assertFalse(talk.failed("old"))
        record("PV11")
        assertFalse(talk.stop(HoldIntent.CANCEL))
        record("PV04")
        speaking("interrupted")
        assertTrue(talk.failed("interrupted"))
        record("PV14")
        speaking("plain")
        assertTrue(talk.stop(HoldIntent.SEND))
        record("PV05")
        assertFalse(talk.started("plain"))
        assertNull(talk.destinationFor("old"))
        record("PV12")
        assertEquals(HoldIntent.SEND, talk.destinationFor("plain"))
        assertNull(talk.destinationFor("plain"))
        record("PV06")
        speaking("voice")
        assertTrue(talk.stop(HoldIntent.SCREEN))
        record("PV05")
        val voice = NativeEvent.AsrResult("voice", true, "附图")
        assertEquals(HoldIntent.SCREEN, talk.destinationFor(voice.id))
        val denied = screen.begin(voice)
        record("PV07")
        assertTrue(screen.finish(denied))
        assertFalse(screen.deliver(denied) { error("PV10 rejected capture cannot send") })
        record("PV10")
        val standalone = screen.begin(null)
        record("PV08")
        assertFalse(screen.finish(denied))
        assertFalse(screen.deliver(denied) { error("PV13 old frame cannot send") })
        record("PV13")
        assertTrue(screen.deliver(standalone) { assertNull(it); true })
        assertFalse(screen.deliver(standalone) { error("PV09 duplicate submission") })
        record("PV09")
        val accepted = screen.begin(voice)
        assertFalse(screen.deliver(accepted) { assertEquals(voice, it); false })
        assertFalse(screen.deliver(accepted) { error("PV09 rejected submission must not retry") })

        val verifier = ProcessBuilder("node", System.getProperty("reduction.petVoiceCheck"), observed.toString())
            .redirectErrorStream(true).start()
        val output = verifier.inputStream.bufferedReader().use { it.readText() }
        assertEquals("docs/platform/android/pet-voice.md $output", 0, verifier.waitFor())
    }

    @Test fun onlyReleaseCanAuthorizeTheMatchingTranscript() {
        val talk = PetTalk("one", hold = true)
        assertTrue(talk.holding)
        assertNull(talk.destinationFor("one"))
        assertTrue(talk.started("one"))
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
        assertTrue(talk.started("menu"))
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
