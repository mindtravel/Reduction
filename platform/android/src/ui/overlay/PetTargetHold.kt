package com.mindtravel.reduction.platform.android.ui.overlay

import android.view.HapticFeedbackConstants
import kotlin.math.abs

internal enum class PetHaptic(val feedback: Int) {
    PULL_OUT(HapticFeedbackConstants.CLOCK_TICK),
    RECORDING_START(HapticFeedbackConstants.LONG_PRESS)
}

internal enum class HoldIntent(val mark: String, val word: String) {
    SEND("●", "发送"), CANCEL("↑", "取消"), SCREEN("↔", "附图"), TIDY("↓", "整理");

    val label get() = "$mark $word"
}

internal fun holdIntent(dx: Float, dy: Float, threshold: Int): HoldIntent {
    val ax = abs(dx)
    val ay = abs(dy)
    if (maxOf(ax, ay) < threshold) return HoldIntent.SEND
    if (ay >= ax) return if (dy < 0) HoldIntent.CANCEL else HoldIntent.TIDY
    return HoldIntent.SCREEN
}

internal enum class PetTouchPhase { IDLE, PRESS, DRAG, TALK }

/** One finger on the pet: pressing, pulling it out by dragging, or holding to talk. */
internal class PetTouch(private val slop: Float, private val haptic: (PetHaptic) -> Unit = {}) {
    var phase = PetTouchPhase.IDLE
        private set
    var parked = false
        private set
    var pulledOut = false
        private set
    var dx = 0f
        private set
    var dy = 0f
        private set
    private var downX = 0f
    private var downY = 0f

    val dragged get() = phase == PetTouchPhase.DRAG
    val holding get() = phase == PetTouchPhase.TALK

    /** Starts a touch. Returns true when long-press timing should start from this down. */
    fun down(x: Float, y: Float, parked: Boolean, armLongPress: Boolean): Boolean {
        phase = PetTouchPhase.PRESS
        this.parked = parked
        pulledOut = false
        dx = 0f
        dy = 0f
        downX = x
        downY = y
        return armLongPress
    }

    /** Records movement. Returns true when the long-press timer should restart after pulling out. */
    fun move(x: Float, y: Float, armLongPress: Boolean): Boolean {
        dx = x - downX
        dy = y - downY
        return when (phase) {
            PetTouchPhase.PRESS -> if (abs(dx) > slop || abs(dy) > slop) {
                phase = PetTouchPhase.DRAG
                if (parked) {
                    pulledOut = true
                    haptic(PetHaptic.PULL_OUT)
                    armLongPress
                } else false
            } else false
            PetTouchPhase.DRAG -> pulledOut && armLongPress
            else -> false
        }
    }

    /** The long-press delay elapsed. Starts talking when still pressing or after pulling out. */
    fun longPress(): Boolean {
        if (phase == PetTouchPhase.PRESS || (phase == PetTouchPhase.DRAG && pulledOut)) {
            phase = PetTouchPhase.TALK
            return true
        }
        return false
    }

    /** Ends the touch and returns the phase it was in. */
    fun up(): PetTouchPhase {
        val previous = phase
        phase = PetTouchPhase.IDLE
        dx = 0f
        dy = 0f
        return previous
    }

    fun cancel() {
        phase = PetTouchPhase.IDLE
        dx = 0f
        dy = 0f
    }
}
