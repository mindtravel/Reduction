package com.mindtravel.reduction.platform.android.ui.overlay

internal enum class PetAction(val label: String) {
    RECORD("语音"), CAPTURE("截屏"), STOP("停止"), CANCEL("取消录音")
}

internal data class PetHeldTarget(val action: PetAction, val readyAt: Long, val ready: Boolean)

/** A target becomes eligible on release after the pointer settles inside it. */
internal class PetTargetHold(private val drift: Float, private val delayMs: Long = 260) {
    private var action: PetAction? = null
    private var anchorX = 0f
    private var anchorY = 0f
    private var readyAt = 0L

    fun update(target: PetAction?, x: Float, y: Float, whenMs: Long): PetHeldTarget? {
        if (target == null || target == PetAction.STOP || target == PetAction.CANCEL) {
            reset()
            return null
        }
        val dx = x - anchorX
        val dy = y - anchorY
        if (action != target || dx * dx + dy * dy > drift * drift) {
            action = target
            anchorX = x
            anchorY = y
            readyAt = whenMs + delayMs
        }
        return PetHeldTarget(target, readyAt, whenMs >= readyAt)
    }

    fun reset() {
        action = null
    }
}

internal enum class HoldIntent { SEND, CANCEL, SCREEN }

internal fun holdIntent(dx: Float, dy: Float, threshold: Int): HoldIntent = when {
    dy <= -threshold -> HoldIntent.CANCEL
    kotlin.math.abs(dx) >= threshold -> HoldIntent.SCREEN
    else -> HoldIntent.SEND
}

/** Only an explicit stop authorizes a transcript for this session. */
internal class PetTalk(val id: String, private val hold: Boolean) {
    private var destination: HoldIntent? = null
    val holding get() = hold && destination == null

    fun stop(choice: HoldIntent): Boolean {
        if (destination != null) return false
        destination = choice
        return choice != HoldIntent.CANCEL
    }

    fun destinationFor(resultId: String): HoldIntent? =
        destination?.takeIf { id == resultId && it != HoldIntent.CANCEL }
}
