package com.mindtravel.reduction.platform.android.ui.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal class PetActions(private val context: Context, private val windows: WindowManager) {
    private var bar: LinearLayout? = null
    private val main = Handler(Looper.getMainLooper())
    private val hold = PetTargetHold(dp(8).toFloat())
    private var point: Pair<Float, Float>? = null
    private var shown: PetHeldTarget? = null
    private var selecting = false
    private val checkHold = Runnable {
        point?.let { (x, y) -> follow(x, y, SystemClock.uptimeMillis()) }
    }

    private fun dp(value: Int) = (context.resources.displayMetrics.density * value).roundToInt()

    fun showTargets(anchor: WindowManager.LayoutParams, area: Rect) {
        close()
        selecting = true
        val group = newBar()
        val middle = anchor.x + anchor.width / 2
        val nearRight = middle > area.centerX()
        val ordered = if (nearRight) listOf(PetAction.CAPTURE, PetAction.RECORD) else listOf(PetAction.RECORD, PetAction.CAPTURE)
        val cellWidth = minOf(dp(84), area.width() / ordered.size).coerceAtLeast(1)
        val height = dp(54)
        for (action in ordered) {
            group.addView(newLabel(action.label).apply { tag = action }, cellWidth, height)
        }
        val recordIndex = ordered.indexOf(PetAction.RECORD)
        attach(group, anchor, area, cellWidth * ordered.size, height, recordIndex * cellWidth + cellWidth / 2)
    }

    private val recordingHeight get() = dp(48)

    fun minimumRecordingY(area: Rect): Int = area.top + recordingHeight + dp(8)

    fun showHold(anchor: WindowManager.LayoutParams, area: Rect) {
        close()
        val group = newBar()
        val width = minOf(dp(240), area.width())
        group.addView(newLabel("松开发送 · 上滑取消 · 横滑附图"), width, recordingHeight)
        attach(group, anchor, area, width, recordingHeight, width / 2)
    }

    fun highlight(intent: HoldIntent) {
        val label = bar?.getChildAt(0) as? TextView ?: return
        val next = when (intent) {
            HoldIntent.SEND -> "松开发送 · 上滑取消 · 横滑附图"
            HoldIntent.CANCEL -> "松手取消"
            HoldIntent.SCREEN -> "松手后授权截屏并发送"
        }
        if (label.text == next) return
        label.text = next
        label.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    fun showRecording(anchor: WindowManager.LayoutParams, area: Rect, cancel: () -> Unit) {
        close()
        val group = newBar()
        val width = minOf(dp(168), area.width()).coerceAtLeast(2)
        val cancelWidth = minOf(dp(76), width / 2).coerceAtLeast(1)
        val height = recordingHeight
        group.addView(newLabel("录制中").apply { accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE }, width - cancelWidth, height)
        group.addView(newLabel(PetAction.CANCEL.label).apply {
            background = panel(Color.rgb(72, 47, 49))
            setOnClickListener { cancel() }
        }, cancelWidth, height)
        attach(group, anchor, area, width, height, width / 2)
    }

    private fun newBar() = LinearLayout(context).apply { background = panel(Color.rgb(34, 35, 39)) }

    private fun newLabel(label: String) = TextView(context).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
    }

    private fun panel(color: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(12).toFloat()
    }

    private fun attach(group: LinearLayout, anchor: WindowManager.LayoutParams, area: Rect, width: Int, height: Int, pivot: Int) {
        val touchability = if (selecting) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0
        val layout = WindowManager.LayoutParams(
            width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or touchability,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (android.os.Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            x = (anchor.x + anchor.width / 2 - pivot).coerceIn(area.left, (area.right - width).coerceAtLeast(area.left))
            val above = anchor.y - height - dp(8)
            val below = anchor.y + anchor.height + dp(8)
            y = (if (above >= area.top) above else below).coerceIn(area.top, (area.bottom - height).coerceAtLeast(area.top))
        }
        runCatching { windows.addView(group, layout) }
            .onSuccess { bar = group }
            .onFailure { selecting = false }
    }

    private fun hit(x: Float, y: Float): PetAction? {
        val group = bar ?: return null
        val location = IntArray(2)
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            child.getLocationOnScreen(location)
            if (x >= location[0] && x < location[0] + child.width &&
                y >= location[1] && y < location[1] + child.height) return child.tag as? PetAction
        }
        return null
    }

    fun follow(x: Float, y: Float, whenMs: Long) {
        if (!selecting) return
        point = x to y
        val target = hold.update(hit(x, y), x, y, whenMs)
        paintTarget(target)
        main.removeCallbacks(checkHold)
        if (target != null && !target.ready) main.postAtTime(checkHold, target.readyAt)
    }

    fun release(x: Float, y: Float, whenMs: Long): PetAction? =
        if (selecting) hold.update(hit(x, y), x, y, whenMs)?.takeIf { it.ready }?.action else null

    private fun paintTarget(target: PetHeldTarget?) {
        if (shown?.action == target?.action && shown?.ready == target?.ready) return
        val group = bar ?: return
        if (target?.ready == true) group.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        shown = target
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i) as TextView
            val action = child.tag as? PetAction ?: continue
            val active = action == target?.action
            val ready = active && target?.ready == true
            child.text = when {
                ready -> action.label + "\n松手确认"
                active -> action.label + "\n停稳后松手"
                else -> action.label
            }
            child.background = when {
                ready -> panel(Color.rgb(219, 237, 221))
                active -> panel(Color.rgb(67, 91, 107))
                else -> null
            }
            child.setTextColor(if (ready) Color.rgb(21, 45, 28) else Color.WHITE)
        }
    }

    fun clearTarget() {
        main.removeCallbacks(checkHold)
        point = null
        hold.reset()
        paintTarget(null)
    }

    fun close() {
        main.removeCallbacks(checkHold)
        point = null
        hold.reset()
        shown = null
        selecting = false
        val group = bar
        bar = null
        group?.let { runCatching { windows.removeViewImmediate(it) } }
    }
}
