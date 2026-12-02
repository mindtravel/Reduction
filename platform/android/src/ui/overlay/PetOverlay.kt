package com.mindtravel.reduction.ui.overlay

import com.mindtravel.reduction.core.events.NativeEvent

import android.animation.ValueAnimator
import androidx.core.view.doOnPreDraw
import androidx.core.graphics.PathParser
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.RadialGradient
import android.graphics.Rect
import android.graphics.Region
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.view.animation.LinearInterpolator
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.mindtravel.reduction.diagnostics.Logs
import com.mindtravel.reduction.core.events.EventSink
import com.mindtravel.reduction.settings.storage.InstalledSkins.PetAppearance
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class PetOverlay internal constructor(
    private val context: Context,
    private val host: PetHost,
    initialSkin: PetAppearance,
    private val gestureAction: (PetGesture) -> PetGestureAction
) : EventSink {

    private val main = Handler(Looper.getMainLooper())
    private val windows = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val prefs = context.getSharedPreferences("pet_overlay", Context.MODE_PRIVATE)

    private var pet: PetView? = null
    private var petParams: WindowManager.LayoutParams? = null

    private var input: LinearLayout? = null

    private var talkingId: String? = null
    private var releaseMicrophone: (() -> Unit)? = null
    private var recordingOwned = false
    private var recordingVisible = false
    private var recordingHomeY: Int? = null
    private var selectedSkin = initialSkin
    private var launchTimeout: Runnable? = null
    private var singleTap: Runnable? = null

    private val actions = PetActions(context, windows)
    private var inApp = false
    private var capturing = false
    private var flight: ValueAnimator? = null
    private var edgeFlight: ValueAnimator? = null
    private var touching = false
    private var windowOrigin: Point? = null
    private val parkAtEdge = Runnable {
        val view = pet ?: return@Runnable
        val layout = petParams ?: return@Runnable
        if (touching || inApp || capturing || flight != null || input != null || talkingId != null) return@Runnable
        actions.close()
        val size = layout.height
        val area = usableArea(view, layout)
        layout.y = layout.y.coerceIn(area.top, (area.bottom - size).coerceAtLeast(area.top))
        val exposed = (size * 0.38f).toInt().coerceAtLeast(1)
        val edge = displayArea(view, layout).right
        val target = (edge - exposed).coerceAtLeast(area.left)
        if (layout.x == target && layout.width == exposed) {
            windows.updateViewLayout(view,layout)
            return@Runnable
        }
        edgeFlight = ValueAnimator.ofInt(layout.x, target).apply {
            duration = 240
            addUpdateListener {
                layout.x = it.animatedValue as Int
                layout.width = (edge - layout.x).coerceIn(exposed, size)
                if (view.isAttachedToWindow) windows.updateViewLayout(view, layout)
            }
            start()
        }
    }

    private fun layoutOrigin(view: View, layout: WindowManager.LayoutParams): Point {
        windowOrigin?.let { return it }
        val screen = IntArray(2)
        val local = IntArray(2)
        view.getLocationOnScreen(screen)
        view.getLocationInWindow(local)
        // Cache the first laid-out position. During a flight, the requested x/y may be a frame ahead of the window.
        return Point(screen[0] - local[0] - layout.x, screen[1] - local[1] - layout.y).also { windowOrigin = it }
    }

    private fun usableArea(view: View, layout: WindowManager.LayoutParams): Rect {
        val origin = layoutOrigin(view, layout)
        val area = if (android.os.Build.VERSION.SDK_INT >= 30) {
            val metrics = windows.currentWindowMetrics
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.systemGestures() or
                    android.view.WindowInsets.Type.displayCutout())
            val bounds = metrics.bounds
            Rect(bounds.left + insets.left, bounds.top + insets.top,
                bounds.right - insets.right, bounds.bottom - insets.bottom)
        } else {
            Rect().also(view::getWindowVisibleDisplayFrame)
        }
        // Convert physical screen bounds to the coordinates of this overlay window.
        area.offset(-origin.x, -origin.y)
        return area
    }

    private fun displayArea(view: View, layout: WindowManager.LayoutParams): Rect {
        val origin = layoutOrigin(view, layout)
        val bounds = if (android.os.Build.VERSION.SDK_INT >= 30) Rect(windows.currentWindowMetrics.bounds)
            else android.util.DisplayMetrics().let {
                @Suppress("DEPRECATION")
                windows.defaultDisplay.getRealMetrics(it)
                Rect(0, 0, it.widthPixels, it.heightPixels)
            }
        bounds.offset(-origin.x, -origin.y)
        return bounds
    }

    private fun positionBeforeShowing(view: PetView, layout: WindowManager.LayoutParams, fromLogo: Boolean) {
        fun reveal() {
            if (pet !== view || inApp) return
            layout.alpha = 1f
            layout.flags = layout.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            windows.updateViewLayout(view, layout)
            if (fromLogo) fly(false, fromLogo = true)
            else {
                view.alpha = 1f
                scheduleParking()
            }
        }
        view.doOnPreDraw {
            if (pet !== view || inApp) return@doOnPreDraw
            val area = usableArea(view, layout)
            val safeX = (area.right - layout.width).coerceAtLeast(area.left)
            val safeY = layout.y.coerceIn(area.top, (area.bottom - layout.height).coerceAtLeast(area.top))
            if (layout.x == safeX && layout.y == safeY) {
                reveal()
            } else {
                layout.x = safeX
                layout.y = safeY
                windows.updateViewLayout(view, layout)
                view.doOnPreDraw { reveal() }
            }
        }
    }

    private fun repositionForDisplayChange() {
        val view = pet ?: return
        val layout = petParams ?: return
        if (inApp || capturing || input != null) return
        windowOrigin = null
        if (touching) {
            touching = false
            actions.clearTarget()
        }
        if (talkingId != null) {
            val area = usableArea(view, layout)
            layout.width = layout.height
            layout.x = layout.x.coerceIn(area.left, (area.right - layout.width).coerceAtLeast(area.left))
            layout.y = layout.y.coerceIn(area.top, (area.bottom - layout.height).coerceAtLeast(area.top))
            runCatching { windows.updateViewLayout(view, layout) }
            if (recordingVisible) showRecordingActions()
            return
        }
        cancelParking()
        val animation = flight
        flight = null
        animation?.cancel()
        view.alpha = 0f
        view.scaleX = 1f
        view.scaleY = 1f
        layout.alpha = 0f
        layout.flags = layout.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        actions.close()
        windows.updateViewLayout(view, layout)
        positionBeforeShowing(view, layout, fromLogo = false)
    }

    private fun expandPet(view: View, layout: WindowManager.LayoutParams) {
        if (layout.height == layout.width) return
        val area = usableArea(view, layout)
        layout.x = layout.x.coerceIn(area.left, (area.right - layout.height).coerceAtLeast(area.left))
        layout.y = layout.y.coerceIn(area.top, (area.bottom - layout.height).coerceAtLeast(area.top))
        layout.width = layout.height
        windows.updateViewLayout(view, layout)
    }

    private fun cancelParking() {
        main.removeCallbacks(parkAtEdge)
        edgeFlight?.cancel()
        edgeFlight = null
    }

    private fun scheduleParking(delayMs: Long = 1800L) {
        main.removeCallbacks(parkAtEdge)
        if (pet != null && !inApp && !capturing && !touching && talkingId == null && input == null) {
            main.postDelayed(parkAtEdge, delayMs)
        }
    }
    private var logo: Point? = null

    fun dock(x: Int, y: Int) {
        if (inApp && logo?.x == x && logo?.y == y) return
        logo = Point(x,y)
        if (!inApp) {
            touching = false
            closeInput()
            cancelTalk()
            actions.close()
        }
        inApp = true
        if (pet?.alpha == 0f) hidePet() else fly(true)
    }

    fun undock() {
        val departing = inApp && logo != null
        inApp = false
        if (capturing || !Settings.canDrawOverlays(context)) return
        if (pet != null) {
            if (departing) fly(false)
            return
        }
        showPet(fromLogo = departing)
    }

    private fun fly(entering: Boolean, fromLogo: Boolean = false) {
        cancelParking()
        val view = pet ?: return
        val layout = petParams ?: return
        if (view.isLaidOut) expandPet(view,layout)
        val currentFlight = flight
        flight = null
        currentFlight?.cancel()
        val metrics = context.resources.displayMetrics
        val area = if (view.isLaidOut) usableArea(view, layout) else Rect(0, 0, metrics.widthPixels, metrics.heightPixels)
        val homeX = (area.right - layout.width).coerceAtLeast(area.left)
        val homeY = prefs.getInt(KEY_Y, (metrics.heightPixels * 0.62f).toInt())
            .coerceIn(area.top, (area.bottom - layout.height).coerceAtLeast(area.top))
        val anchor = logo ?: return
        val origin = layoutOrigin(view, layout)
        val dockX = anchor.x - origin.x - layout.width / 2
        val dockY = anchor.y - origin.y - layout.height / 2
        val startX = if (fromLogo) dockX else layout.x
        val startY = if (fromLogo) dockY else layout.y
        val startScale = if (fromLogo) DOCK_SCALE else view.scaleX
        val endScale = if (entering) DOCK_SCALE else 1f
        val endX = if (entering) dockX else homeX
        val endY = if (entering) dockY else homeY
        val animation = ValueAnimator.ofFloat(0f, 1f)
        flight = animation
        animation.duration = 240
        animation.addUpdateListener {
            val t = it.animatedFraction
            layout.x = (startX + (endX - startX) * t).toInt()
            layout.y = (startY + (endY - startY) * t).toInt()
            val scale = startScale + (endScale - startScale) * t
            view.alpha = 1f
            view.scaleX = scale
            view.scaleY = scale
            if (view.isAttachedToWindow) windows.updateViewLayout(view, layout)
        }
        animation.addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animator: android.animation.Animator) {
                if (flight !== animation) return
                flight = null
                if (inApp) hidePet() else scheduleParking()
            }
        })
        animation.start()
    }

    fun finishCapture() {
        capturing = false
        sync()
    }

    private fun choose(action: PetAction) {
        actions.close()
        when (action) {
            PetAction.RECORD -> beginTalk()
            PetAction.STOP -> {
                setRecordingVisible(false)
                endTalk()
            }
            PetAction.CANCEL -> {
                cancelTalk()
                toast("已取消录音")
            }
            PetAction.CAPTURE -> {
                capturing = true
                closeInput()
                runCatching {
                    host.requestCapture()
                    hidePet()
                }.onFailure { finishCapture(); toast("无法打开系统截屏授权") }
            }
        }
    }

    internal fun setSkin(activeSkin: PetAppearance) {
        selectedSkin = activeSkin
        pet?.setSkin(activeSkin)
    }

    fun sync() {
        main.post {
            if (!Settings.canDrawOverlays(context)) {
                cancelTalk()
                closeInput()
                hidePet()
                return@post
            }
            if (!inApp && !capturing && pet == null) showPet()
        }
    }

    fun hide() {
        main.post {
            cancelTalk()
            closeInput()
            hidePet()
        }
    }

    override fun emit(event: NativeEvent) {
        main.post { handle(event) }
    }

    private fun setRecordingVisible(value: Boolean) {
        recordingVisible = value
        pet?.setRecording(value)
        if (!value) {
            val previousY = recordingHomeY
            recordingHomeY = null
            val view = pet
            val layout = petParams
            if (previousY != null && view != null && layout != null) {
                val area = usableArea(view, layout)
                layout.y = previousY.coerceIn(area.top, (area.bottom - layout.height).coerceAtLeast(area.top))
                runCatching { windows.updateViewLayout(view, layout) }
            }
        }
    }

    private fun showRecordingActions() {
        val view = pet ?: return
        val layout = petParams ?: return
        val area = usableArea(view, layout)
        val minimumY = actions.minimumRecordingY(area)
        if (layout.y < minimumY && minimumY + layout.height <= area.bottom) {
            val previousY = layout.y
            layout.y = minimumY
            if (runCatching { windows.updateViewLayout(view, layout) }.isSuccess) {
                if (recordingHomeY == null) recordingHomeY = previousY
            } else {
                layout.y = previousY
            }
        }
        actions.showRecording(layout, area) {
            if (recordingVisible) choose(PetAction.CANCEL)
        }
    }

    private fun handle(event: NativeEvent) {
        when (event) {
            is NativeEvent.RecordingStart -> if (event.id == talkingId) {
                setRecordingVisible(true)
                showRecordingActions()
            }
            is NativeEvent.RecordingLimit -> if (event.id == talkingId) { actions.close(); setRecordingVisible(false) }
            is NativeEvent.AsrResult -> {
                if (event.id != talkingId) return
                actions.close()
                releaseTalkMicrophone()
                talkingId = null
                setRecordingVisible(false)
                if (event.ok && event.text.isNotBlank()) {
                    if (!host.sendVoice(event.id, event.text)) toast("发送失败")
                } else toast(event.text.ifBlank { "没有识别到内容" })
            }
            is NativeEvent.Error -> {
                if (event.id != talkingId) return
                actions.close()
                releaseTalkMicrophone()
                talkingId = null
                setRecordingVisible(false)
                toast(event.message.ifBlank { "语音失败" })
            }
            is NativeEvent.MicPermission -> if (!event.granted && talkingId != null) {
                actions.close()
                releaseTalkMicrophone()
                talkingId = null
                setRecordingVisible(false)
                toast("请先在应用里允许麦克风权限")
            }
            is NativeEvent.VoiceState -> if (talkingId == null) pet?.setVoiceState(event.name)
            else -> Unit
        }
        if (event is NativeEvent.AsrResult || event is NativeEvent.Error || event is NativeEvent.MicPermission) scheduleParking()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showPet(fromLogo: Boolean = false) {
        val screen = context.resources.displayMetrics
        val size = dp(68)
        val view = PetView(context, selectedSkin, ::repositionForDisplayChange).apply {
            alpha = 0f
            contentDescription = "Reduction 桌宠"
        }
        val layout = WindowManager.LayoutParams(
            size, size,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.LEFT
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                setFitInsetsTypes(0)
            }
            alpha = 0f
            x = (screen.widthPixels - size - dp(10)).coerceAtLeast(0)
            y = prefs.getInt(KEY_Y, (screen.heightPixels * 0.62f).toInt())
                .coerceIn(0, (screen.heightPixels - size).coerceAtLeast(0))
        }

        val slop = ViewConfiguration.get(context).scaledTouchSlop
        val longPressDelay = ViewConfiguration.getLongPressTimeout().toLong().coerceAtLeast(400L)
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var dragArea = Rect()
        var moved = false
        var dragging = false
        var longPressed = false
        var stopSession: String? = null
        var fromRight = false
        var pulledMenu = false
        fun handlePress(gesture: PetGesture) {
            expandPet(view,layout)
            singleTap?.let { main.removeCallbacks(it); singleTap = null }
            longPressed = true
            performGesture(gesture)
        }
        val longPress = Runnable {
            if (touching && view.isAttachedToWindow && !inApp && !moved && !dragging && !longPressed && talkingId == null) {
                handlePress(PetGesture.LONG_PRESS)
            }
        }

        view.setOnClickListener {
            if (recordingVisible) choose(PetAction.STOP) else if (talkingId == null) tap()
        }
        view.setOnTouchListener { _, event ->
            if (event.actionMasked != MotionEvent.ACTION_DOWN && !touching) return@setOnTouchListener true
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (inApp || !view.acceptsPress(event.x, event.y)) return@setOnTouchListener true
                    cancelParking()
                    val activeFlight = flight
                    flight = null
                    activeFlight?.cancel()
                    view.scaleX = 1f
                    view.scaleY = 1f
                    view.alpha = 1f
                    touching = true
                    fromRight = layout.width < size
                    pulledMenu = false
                    if (talkingId == null) actions.close()
                    downX = event.rawX
                    downY = event.rawY
                    startX = layout.x
                    startY = layout.y
                    dragArea = usableArea(view, layout)
                    moved = false
                    dragging = false
                    longPressed = false
                    stopSession = talkingId.takeIf { recordingVisible }
                    main.removeCallbacks(longPress)
                    if (talkingId == null) main.postDelayed(longPress, longPressDelay)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (fromRight && !dragging && !longPressed && talkingId == null && dx < -slop && -dx >= abs(dy)) {
                        main.removeCallbacks(longPress)
                        pulledMenu = true
                        handlePress(PetGesture.EDGE_PULL)
                    }
                    if (longPressed) {
                        actions.follow(event.rawX, event.rawY, event.eventTime)
                        return@setOnTouchListener true
                    }
                    if (talkingId != null) {
                        if (abs(dx) > slop || abs(dy) > slop) moved = true
                        return@setOnTouchListener true
                    }
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) {
                        moved = true
                        main.removeCallbacks(longPress)
                        singleTap?.let { main.removeCallbacks(it); singleTap = null }
                    }
                    if (moved) {
                        if (layout.width < size) {
                            expandPet(view,layout)
                            startX = layout.x
                        }
                        dragging = true
                        layout.x = (startX + dx).toInt()
                            .coerceIn(dragArea.left, (dragArea.right - size).coerceAtLeast(dragArea.left))
                        layout.y = (startY + dy).toInt()
                            .coerceIn(dragArea.top, (dragArea.bottom - size).coerceAtLeast(dragArea.top))
                        runCatching { windows.updateViewLayout(view, layout) }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    touching = false
                    main.removeCallbacks(longPress)
                    if (longPressed) {
                        longPressed = false
                        val selection = actions.release(event.rawX, event.rawY, event.eventTime)
                        if (selection != null) choose(selection)
                        else if (pulledMenu) actions.clearTarget()
                        else actions.close()
                    } else if (dragging) {
                        prefs.edit().putInt(KEY_Y, layout.y).apply()
                    } else if (!moved && touchingTap(event, downX, downY, slop) && view.acceptsPress(event.x, event.y)) {
                        if (stopSession != null && stopSession == talkingId && recordingVisible) {
                            view.performClick()
                        } else if (talkingId == null) {
                            expandPet(view,layout)
                            view.performClick()
                        }
                    }
                    stopSession = null
                    moved = false
                    dragging = false
                    scheduleParking(if (pulledMenu) 4500L else 1800L)
                }
                MotionEvent.ACTION_CANCEL, MotionEvent.ACTION_POINTER_DOWN -> {
                    touching = false
                    main.removeCallbacks(longPress)
                    if (longPressed) actions.close()
                    stopSession = null
                    if (dragging) {
                        prefs.edit().putInt(KEY_Y, layout.y).apply()
                    }
                    longPressed = false
                    moved = false
                    dragging = false
                    scheduleParking()
                }
            }
            true
        }

        runCatching { windows.addView(view, layout) }
            .onFailure {
                Logs.add("Pet overlay failed: ${it.message}")
                return
            }
        pet = view
        petParams = layout
        windowOrigin = null
        positionBeforeShowing(view, layout, fromLogo)
        Logs.add("Pet overlay shown")
    }

    private fun touchingTap(event: MotionEvent, startX: Float, startY: Float, slop: Int): Boolean =
        abs(event.rawX - startX) <= slop && abs(event.rawY - startY) <= slop

    private fun hidePet() {
        touching = false
        cancelParking()
        val animation = flight
        flight = null
        animation?.cancel()
        actions.close()
        singleTap?.let { main.removeCallbacks(it); singleTap = null }
        val view = pet ?: return
        runCatching { windows.removeView(view) }
        pet = null
        petParams = null
        windowOrigin = null
    }

    private fun tap() {
        val pending = singleTap
        if (pending != null) {
            main.removeCallbacks(pending)
            singleTap = null
            performGesture(PetGesture.DOUBLE_TAP)
            return
        }
        val once = Runnable {
            singleTap = null
            performGesture(PetGesture.TAP)
        }
        singleTap = once
        main.postDelayed(once, DOUBLE_TAP_MS)
    }

    private fun toggleInput() {
        if (input != null) closeInput() else openInput()
    }

    private fun performGesture(gesture: PetGesture) {
        when (gestureAction(gesture)) {
            PetGestureAction.TOGGLE_INPUT -> toggleInput()
            PetGestureAction.OPEN_CARD -> openCardWindow()
            PetGestureAction.SHOW_TOOLS -> {
                val view = pet ?: return
                val layout = petParams ?: return
                actions.showTargets(layout, usableArea(view, layout))
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun openInput() {
        if (!Settings.canDrawOverlays(context)) {
            toast("请先允许显示在其他应用上层")
            openOverlaySettings()
            return
        }
        closeInput()
        val screen = context.resources.displayMetrics
        val width = (screen.widthPixels * 0.88f).toInt()

        val field = overlayTextField(context).apply {
            hint = "输入消息"
            setHintTextColor(Color.argb(130, 255, 255, 255))
            setTextColor(Color.WHITE)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            maxLines = 4
            minLines = 1
            background = null
            setPadding(dp(4), dp(10), dp(4), dp(10))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val send = TextView(context).apply {
            text = "发送"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(6), dp(10))
            isClickable = true
            setOnClickListener { submitInput(field) }
        }
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.argb(246, 16, 16, 16))
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), Color.argb(70, 255, 255, 255))
            }
            setPadding(dp(14), dp(2), dp(8), dp(2))
            addView(field)
            addView(send)
            isFocusableInTouchMode = true
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
                    closeInput()
                    true
                } else {
                    false
                }
            }
        }
        field.setOnEditorActionListener { _, actionId, event ->
            if (actionId == EditorInfo.IME_ACTION_SEND ||
                (event?.keyCode == android.view.KeyEvent.KEYCODE_ENTER && event?.action == android.view.KeyEvent.ACTION_DOWN)
            ) {
                submitInput(field)
                true
            } else {
                false
            }
        }

        val layout = WindowManager.LayoutParams(
            width, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (screen.widthPixels - width) / 2
            y = inputY(screen.heightPixels)
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
        }

        runCatching { windows.addView(row, layout) }
            .onFailure {
                toast("无法打开输入框")
                return
            }
        input = row
        main.postDelayed({
            field.requestFocus()
            (context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
                ?.showSoftInput(field, InputMethodManager.SHOW_IMPLICIT)
        }, 120)
    }

    private fun inputY(screenHeight: Int): Int {
        val petY = petParams?.y ?: (screenHeight * 0.62f).toInt()
        val above = petY - dp(84)
        val below = petY + dp(74)
        val y = if (above > dp(12)) above else below
        return y.coerceIn(dp(8), (screenHeight - dp(130)).coerceAtLeast(dp(8)))
    }

    private fun submitInput(field: EditText) {
        val text = field.text.toString().trim()
        if (text.isNotEmpty() && !host.sendText(text)) {
            toast("消息未发送")
            return
        }
        closeInput()
    }

    private fun closeInput() {
        val view = input
        if (view != null) {
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
            runCatching { windows.removeView(view) }
        }
        input = null
        scheduleParking()
    }

    private fun openCardWindow() {
        closeInput()
        when (host.openPinnedCard()) {
            PetCardAccess.OPENED -> Unit
            PetCardAccess.EMPTY -> toast("还没有卡片")
            PetCardAccess.NO_PERMISSION -> {
                toast("请先允许显示在其他应用上层")
                openOverlaySettings()
            }
        }
    }

    private fun beginTalk() {
        if (talkingId != null) return
        closeInput()
        val reason = when (host.microphoneAccess()) {
            PetMicrophoneAccess.MISSING_KEY -> "语音录入需要配置语音 API Key"
            PetMicrophoneAccess.NO_PERMISSION -> "请先在应用里允许麦克风权限"
            PetMicrophoneAccess.UNAVAILABLE -> "找不到手机内置麦克风"
            PetMicrophoneAccess.READY -> null
        }
        if (reason != null) {
            toast(reason)
            return
        }
        val id = "pet-${System.currentTimeMillis()}"
        talkingId = id
        val timeout=Runnable { interruptTalk(id) }
        launchTimeout=timeout
        main.postDelayed(timeout,7000)
        runCatching {
            host.requestMicrophone(id)
        }.onFailure { interruptTalk(id) }
    }

    fun hasTalkSession(id:String):Boolean = talkingId==id

    fun startForegroundTalk(id:String,release:()->Unit):Boolean {
        if(talkingId!=id || inApp)return false
        if(recordingOwned)return true
        launchTimeout?.let(main::removeCallbacks)
        launchTimeout=null
        releaseMicrophone=release
        recordingOwned = host.startRecording(id) {
            main.post { if (talkingId == id) releaseTalkMicrophone() }
        }
        return recordingOwned
    }

    fun interruptTalk(id:String) {
        if(talkingId!=id)return
        cancelTalk()
        toast("桌宠录音已停止")
    }

    private fun releaseTalkMicrophone() {
        launchTimeout?.let(main::removeCallbacks)
        launchTimeout=null
        recordingOwned=false
        val release=releaseMicrophone
        releaseMicrophone=null
        release?.invoke()
    }

    private fun endTalk() {
        val id = talkingId ?: return
        host.stopAndTranscribe(id)
    }

    private fun cancelTalk() {
        if(talkingId==null)return
        talkingId=null
        actions.close()
        setRecordingVisible(false)
        if(recordingOwned)host.cancelRecording()
        releaseTalkMicrophone()
        scheduleParking()
    }

    private fun openOverlaySettings() {
        runCatching {
            context.startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { Logs.add("Pet overlay settings unavailable: ${it.message}") }
    }

    private fun toast(message: String) {
        if (message.isNotBlank()) Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * context.resources.displayMetrics.density).toInt()

    private class PetView(context: Context, initialSkin: PetAppearance, private val reposition: () -> Unit) : View(context) {
        private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ring = Paint(Paint.ANTI_ALIAS_FLAG)
        private val halo = Paint(Paint.ANTI_ALIAS_FLAG)
        private val logo = requireNotNull(context.getDrawable(com.mindtravel.reduction.R.drawable.ic_launcher_foreground)).mutate()
        private var talking = false
        private var recordingGlow = false
        private var skin = initialSkin
        private var illustration: Bitmap? = null
        private val illustrationBounds = RectF()
        private val illustrationCover = RectF()
        private val illustrationBackground = Paint().apply { color = Color.rgb(255, 249, 233) }
        private val illustrationPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val illustrationStamp = requireNotNull(
            context.getDrawable(com.mindtravel.reduction.R.drawable.ic_launcher_foreground)
        ).mutate().apply { setTint(Color.rgb(37, 38, 36)) }
        private val paperHit = Region()
        private val paperOutline = requireNotNull(PathParser.createPathFromPathData(
            context.getString(com.mindtravel.reduction.R.string.pet_paper_outline)
        ))
        private val paperLogo = requireNotNull(context.getDrawable(com.mindtravel.reduction.R.drawable.pet_paper_logo))
        private var thinking = false
        private var phase = 0f

        private val ticker = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = CYCLE_MS
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                phase = it.animatedFraction
                invalidate()
            }
        }

        init {
            logo.setTint(skin.ink)
            illustration = loadIllustration(skin.illustration)
        }

        fun acceptsPress(x: Float, y: Float): Boolean =
            !skin.paper || paperHit.contains(x.toInt(), y.toInt())

        fun setSkin(next: PetAppearance) {
            if (skin == next) return
            if (next.illustration != skin.illustration) {
                illustration = loadIllustration(next.illustration)
                layoutIllustration(height)
            }
            skin = next
            logo.setTint(skin.ink)
            invalidate()
        }

        private fun loadIllustration(path: String?): Bitmap? = path?.let {
            runCatching { context.assets.open(it).use(BitmapFactory::decodeStream) }.getOrNull()
        }

        private fun layoutIllustration(height: Int) {
            val art = illustration ?: return
            val unit = height / PAPER_VIEWPORT
            val scale = minOf(51f / art.width, 35f / art.height)
            val halfWidth = art.width * scale / 2f
            val halfHeight = art.height * scale / 2f
            illustrationBounds.set((48.5f - halfWidth) * unit, (48.5f - halfHeight) * unit,
                (48.5f + halfWidth) * unit, (48.5f + halfHeight) * unit)
            illustrationCover.set(23f * unit, 30f * unit, 74f * unit, 80f * unit)
            illustrationStamp.setBounds((44f * unit).toInt(), (61f * unit).toInt(),
                (72f * unit).toInt(), (89f * unit).toInt())
        }

        fun setRecording(value: Boolean) {
            if (recordingGlow == value) return
            recordingGlow = value
            talking = value
            if (value) thinking = false
            contentDescription = if (value) "桌宠，录制中，点此停止" else "Reduction 桌宠"
            invalidate()
        }

        fun setVoiceState(name: String?) {
            val active = name == "LISTENING" || name == "REPLYING"
            val busy = name == "PREPARING" || name == "TURN_ACK"
            if (talking != active) talking = active
            if (thinking != busy) thinking = busy
            invalidate()
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            if (!ticker.isStarted) ticker.start()
        }

        override fun onDetachedFromWindow() {
            ticker.cancel()
            super.onDetachedFromWindow()
        }

        override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
            super.onConfigurationChanged(newConfig)
            if (isAttachedToWindow) reposition()
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            // The window shows the left slice of the full-size pet when parked.
            logo.setBounds(0, 0, h, h)
            paperLogo.setBounds(0, 0, h, h)
            layoutIllustration(h)
            val fit = h * PAPER_SCALE / PAPER_VIEWPORT
            val inset = h * (1f - PAPER_SCALE) / 2f
            val matrix = Matrix().apply {
                setScale(fit, fit)
                postTranslate(inset, inset)
            }
            val hitOutline = Path()
            paperOutline.transform(matrix, hitOutline)
            paperHit.setPath(hitOutline, Region(0, 0, w, h))
            val radius = h / 2f
            halo.shader = if (radius > 0f) RadialGradient(
                radius, radius, radius,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, Color.rgb(140, 232, 190), Color.TRANSPARENT),
                floatArrayOf(0f, .64f, .90f, 1f), Shader.TileMode.CLAMP
            ) else null
            if (android.os.Build.VERSION.SDK_INT >= 29) {
                systemGestureExclusionRects = if (w < h) listOf(Rect(0, 0, w, h)) else emptyList()
            }
        }

        override fun onDraw(canvas: Canvas) {
            val h = height.toFloat()
            val w = h
            val cx = w / 2f
            val cy = h / 2f
            val radius = minOf(w, h) / 2f
            val angle = phase * (2.0 * PI).toFloat()

            if (!skin.paper) {
                fill.style = Paint.Style.FILL
                fill.color = skin.surface
                canvas.drawCircle(cx, cy, radius - dp(1f), fill)
            }

            val pulse = (sin(angle * 5f) + 1f) / 2f
            if (recordingGlow) {
                halo.alpha = (142 + 86 * pulse).toInt()
                canvas.drawCircle(cx, cy, radius, halo)
            }
            val ringAlpha = when {
                thinking -> 150
                talking -> 255
                else -> (90f + sin(angle) * 5f).toInt()
            }

            ring.style = Paint.Style.STROKE
            ring.strokeWidth = dp(1.4f)
            ring.color = if (talking || thinking) skin.ink else skin.border
            ring.alpha = ringAlpha.coerceIn(0, 255)
            if (!skin.paper || recordingGlow) canvas.drawCircle(cx, cy, radius - dp(1.4f), ring)

            val saved = canvas.save()
            if (skin.paper) {
                canvas.scale(PAPER_SCALE, PAPER_SCALE, cx, cy)
                paperLogo.draw(canvas)
                illustration?.let { art ->
                    canvas.drawRect(illustrationCover, illustrationBackground)
                    canvas.drawBitmap(art, null, illustrationBounds, illustrationPaint)
                    illustrationStamp.draw(canvas)
                }
            } else {
                // Animate the whole launcher mark to keep the cutouts intact.
                val scale = 1.18f * (if (talking) 1f + 0.06f * pulse else 1f)
                canvas.scale(scale, scale, cx, cy)
                if (thinking) canvas.rotate(9f * sin(angle * 2f), cx, cy)
                logo.draw(canvas)
            }
            canvas.restoreToCount(saved)
            if (skin.paper && recordingGlow) {
                // The sheet corners can cover the soft glow. Keep its rim above the paper.
                ring.strokeWidth = dp(2.8f)
                ring.color = Color.argb(235, 62, 203, 130)
                canvas.drawCircle(cx, cy, radius - dp(3.5f), ring)
            }
        }

        private fun dp(value: Float): Float = value * resources.displayMetrics.density

        private companion object {
            const val CYCLE_MS = 6000L
            const val PAPER_SCALE = 1.18f
            const val PAPER_VIEWPORT = 96f
        }
    }

    private companion object {
        private const val DOCK_SCALE = .35f
        const val KEY_Y = "y"
        const val DOUBLE_TAP_MS = 260L
    }
}
