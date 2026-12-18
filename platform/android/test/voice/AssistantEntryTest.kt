package com.mindtravel.reduction.platform.android.voice

import com.mindtravel.reduction.platform.android.voice.VoiceMachine.Effect
import com.mindtravel.reduction.platform.android.voice.VoiceMachine.Event
import com.mindtravel.reduction.platform.android.voice.VoiceMachine.State
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistantEntryTest {

    /** 把认出的意图喂给状态机，就像 MainActivity 交给 VoiceRuntime.onHeadsetGesture 那样。 */
    private fun routeFrom(state: State, action: String?): Pair<Boolean, VoiceMachine.Step?> {
        var step: VoiceMachine.Step? = null
        val routed = AssistantEntry.route(action) { step = VoiceMachine.next(state, Event.HeadsetGesture) }
        return routed to step
    }

    @Test
    fun everyAssistantIntentTakesTheHeadsetTapPath() {
        for (action in listOf(
            "android.intent.action.ASSIST",
            "android.intent.action.VOICE_COMMAND",
            "android.speech.action.VOICE_SEARCH_HANDS_FREE"
        )) {
            val (routed, step) = routeFrom(State(), action)
            assertTrue(action, routed)
            val tap = VoiceMachine.next(State(), Event.HeadsetGesture)
            assertEquals(action, tap.state, step!!.state)
            assertEquals(action, tap.effects, step.effects)
            assertEquals(action, VoiceState.PREPARING, step.state.phase)
            assertTrue(action, step.effects.any { it is Effect.PrepareMic && it.headsetMic })
        }
    }

    @Test
    fun otherIntentsDoNotStartAConversation() {
        for (action in listOf(null, "", "android.intent.action.MAIN", "android.intent.action.VIEW",
            "android.speech.action.WEB_SEARCH", "android.intent.action.SEARCH_LONG_PRESS")) {
            val (routed, step) = routeFrom(State(), action)
            assertFalse("$action", routed)
            assertEquals("$action", null, step)
        }
    }

    @Test
    fun theSettingsPageIsOnlyOpenedNeverChanged() {
        assertEquals("android.settings.VOICE_INPUT_SETTINGS", AssistantEntry.SETTINGS_PAGES.first())
        assertTrue(AssistantEntry.SETTINGS_PAGES.all { it.startsWith("android.settings.") })
    }
}
