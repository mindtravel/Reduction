package com.mindtravel.reduction.platform.android.ui.overlay

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.roundToInt

internal class PetActions(private val context: Context, private val windows: WindowManager) {
    private var bar: LinearLayout? = null
    private var label: TextView? = null

    private fun dp(value: Int) = (context.resources.displayMetrics.density * value).roundToInt()

    private val hintHeight get() = dp(48)

    fun minimumRecordingY(area: Rect): Int = area.top + hintHeight + dp(8)

    fun showHold(anchor: WindowManager.LayoutParams, area: Rect) {
        close()
        val group = newBar()
        val width = minOf(dp(300), area.width()).coerceAtLeast(2)
        val text = newLabel("松手：● 发送 · ↑ 取消 · ↔ 附图 · ↓ 整理")
        group.addView(text, width, hintHeight)
        attach(group, anchor, area, width, hintHeight) { bar = group; label = text }
    }

    fun highlight(intent: HoldIntent) {
        val text = label ?: return
        val next = intent.label
        if (text.text == next) return
        text.text = next
        text.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
    }

    fun showNotice(anchor: WindowManager.LayoutParams, area: Rect, notice: String) {
        close()
        val group = newBar()
        val width = minOf(dp(280), area.width()).coerceAtLeast(2)
        val height = dp(64)
        val text = newLabel(notice).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(8), 0, dp(8), 0)
        }
        group.addView(text, width, height)
        attach(group, anchor, area, width, height) { bar = group; label = text }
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

    private fun attach(group: LinearLayout, anchor: WindowManager.LayoutParams, area: Rect,
                       width: Int, height: Int, onAttached: () -> Unit) {
        val layout = WindowManager.LayoutParams(
            width, height, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (android.os.Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
            x = (anchor.x + anchor.width / 2 - width / 2).coerceIn(area.left, (area.right - width).coerceAtLeast(area.left))
            val above = anchor.y - height - dp(8)
            val below = anchor.y + anchor.height + dp(8)
            y = (if (above >= area.top) above else below).coerceIn(area.top, (area.bottom - height).coerceAtLeast(area.top))
        }
        runCatching { windows.addView(group, layout) }
            .onSuccess { onAttached() }
    }

    fun close() {
        label = null
        val group = bar
        bar = null
        group?.let { runCatching { windows.removeViewImmediate(it) } }
    }
}
