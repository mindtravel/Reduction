package com.mindtravel.reduction.platform.android.ui.overlay

internal enum class PetGesture { TAP, DOUBLE_TAP, LONG_PRESS }

internal enum class PetGestureAction { TOGGLE_INPUT, OPEN_CARD, HOLD_TALK }

internal class PetGestures {
    fun action(gesture: PetGesture): PetGestureAction = when (gesture) {
        PetGesture.TAP -> PetGestureAction.TOGGLE_INPUT
        PetGesture.DOUBLE_TAP -> PetGestureAction.OPEN_CARD
        PetGesture.LONG_PRESS -> PetGestureAction.HOLD_TALK
    }
}
