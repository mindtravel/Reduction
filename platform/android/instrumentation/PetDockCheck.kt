package com.mindtravel.reduction.platform.android

import android.app.Instrumentation
import android.content.Intent
import android.graphics.PointF
import android.os.SystemClock
import android.provider.Settings
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.platform.android.ui.activity.EXTRA_OPEN_FULL_APP
import com.mindtravel.reduction.platform.android.ui.activity.MainActivity
import org.json.JSONArray
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.hypot

private data class Frame(val center: PointF, val scale: Float)

internal fun verifyPetDock(test: Instrumentation): String {
    val context = test.targetContext
    check(Settings.canDrawOverlays(context))
    check(Settings.Global.getFloat(context.contentResolver,Settings.Global.ANIMATOR_DURATION_SCALE,1f)>=3)
    fun <T> ui(action: () -> T): T {
        val task = FutureTask(action)
        test.runOnMainSync(task)
        return task.get()
    }
    fun <T:Any> until(label: String, read: () -> T?): T {
        val end = SystemClock.uptimeMillis()+15_000
        while(SystemClock.uptimeMillis()<end){
            read()?.let { return it }
            SystemClock.sleep(8)
        }
        error("Timed out waiting for $label")
    }
    fun frame(): Frame? = ui {
        val pet = WindowInspector.getGlobalWindowViews().firstOrNull { it.javaClass.simpleName=="PetView" }
        if(pet==null || !pet.isLaidOut || !pet.isShown || pet.alpha==0f) null else {
            val origin = IntArray(2)
            pet.getLocationOnScreen(origin)
            Frame(PointF(origin[0]+pet.width*pet.scaleX/2,origin[1]+pet.height*pet.scaleY/2),pet.scaleX)
        }
    }
    fun distance(a: PointF,b: PointF) = hypot(a.x-b.x,a.y-b.y)
    // Simulate a position saved by an older build below the current usable display.
    context.getSharedPreferences("pet_overlay", 0).edit().putInt("y", Int.MAX_VALUE).commit()
    val intent=Intent(context,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_OPEN_FULL_APP,true)
    val activity=test.startActivitySync(intent) as MainActivity
    val web=ui { activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as WebView }
    fun logo(): PointF? {
        val reply=CompletableFuture<String>()
        val origin=IntArray(2)
        ui {
            web.getLocationOnScreen(origin)
            web.evaluateJavascript("""(()=>{const r=document.querySelector('.topbar .logo')?.getBoundingClientRect();
                return document.readyState === 'complete' && r?.width ? [(r.left+r.width/2)*devicePixelRatio,(r.top+r.height/2)*devicePixelRatio] : null;})()"""){reply.complete(it)}
        }
        val array=runCatching { JSONArray(reply.get(3,TimeUnit.SECONDS)) }.getOrNull() ?: return null
        return PointF(origin[0]+array.getDouble(0).toFloat(),origin[1]+array.getDouble(1).toFloat())
    }
    val original=until("initial logo",::logo)
    SystemClock.sleep(1100)
    // Move the actual logo, then resize the WebView to exercise its native layout listener.
    val relocated = CompletableFuture<Int>()
    ui {
        web.evaluateJavascript("""(() => {
            const logo = document.querySelector('.topbar .logo');
            if (!logo) return false;
            logo.style.setProperty('transform', 'translateX(' + (220 / devicePixelRatio) + 'px)', 'important');
            return true;
        })()""") { result ->
            if (result != "true") {
                relocated.completeExceptionally(IllegalStateException("Could not move the header logo"))
            } else {
                val width = (web.width * .85f).toInt()
                web.layoutParams = web.layoutParams.apply { this.width = width }
                relocated.complete(width)
            }
        }
    }
    val resizedWidth = relocated.get(5, TimeUnit.SECONDS)
    until("resized native WebView") { ui { web.width.takeIf { it == resizedWidth } } }
    val anchor=until("relocated WebView logo"){logo()?.takeIf { abs(it.x-original.x)>100 }}
    SystemClock.sleep(350)
    check(frame()==null) { "Floating pet still present over the app" }
    ui { check(activity.moveTaskToBack(true)) }
    val early=until("outgoing pet frame"){frame()?.takeIf { it.scale in .36f.. .57f }}
    val home=until("full-size pet"){frame()?.takeIf { it.scale>=.999f }}.center
    val f=(early.scale-.35f)/.65f
    val inferred=PointF((early.center.x-f*home.x)/(1-f),(early.center.y-f*home.y)/(1-f))
    val density=context.resources.displayMetrics.density
    val errorDp=distance(inferred,anchor)/density
    val app = AppCore.get(context)
    val overlay = app.petOverlay
    val reversed=CompletableFuture<Pair<Float,Float>>()
    ui {
        val pet=WindowInspector.getGlobalWindowViews().first { it.javaClass.simpleName=="PetView" }
        val choreographer=Choreographer.getInstance()
        val end=SystemClock.uptimeMillis()+5000
        overlay.dock(anchor.x.toInt(),anchor.y.toInt())
        choreographer.postFrameCallback(object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                val current=pet.scaleX
                if(pet.isAttachedToWindow && current in .40f.. .85f){
                    overlay.undock()
                    choreographer.postFrameCallback { reversed.complete(current to pet.scaleX) }
                }else if(pet.isAttachedToWindow && SystemClock.uptimeMillis()<end){
                    choreographer.postFrameCallback(this)
                }else{
                    reversed.completeExceptionally(IllegalStateException("No displayed midpoint, scale=$current, attached=${pet.isAttachedToWindow}"))
                }
            }
        })
    }
    val (before,after)=reversed.get(8,TimeUnit.SECONDS)
    val restored=until("restored pet"){frame()?.takeIf { it.scale>=.999f }}
    val jump=abs(after-before)
    check(errorDp<=20 && jump<.12f && distance(home,restored.center)<4*density) {
        "Logo origin error=$errorDp dp, reversal scale jump=$jump, home drift=${distance(home,restored.center)} px"
    }
    val pet=ui { WindowInspector.getGlobalWindowViews().first { it.javaClass.simpleName=="PetView" } }
    val down=SystemClock.uptimeMillis()
    fun touch(action: Int, downAt: Long = down) = ui {
        val event=MotionEvent.obtain(downAt,SystemClock.uptimeMillis(),action,pet.width*.5f,pet.height*.5f,0)
        try { pet.dispatchTouchEvent(event) } finally { event.recycle() }
    }
    val savedGesture = org.json.JSONObject(app.petGestures.longPressSettings()).getString("selected")
    check(app.petGestures.setLongPress("show-tools"))
    try {
        touch(MotionEvent.ACTION_DOWN)
        val record=until("long-press actions") { ui {
            val menu=WindowInspector.getGlobalWindowViews().filterIsInstance<LinearLayout>().find { group ->
                (0 until group.childCount).map { (group.getChildAt(it) as? TextView)?.text.toString() }.toSet()==setOf("语音","截屏")
            }
            menu?.let { group -> (0 until group.childCount).map(group::getChildAt).filterIsInstance<TextView>().firstOrNull { it.text=="语音" && it.isLaidOut } }
        } }
        ui {
            val bounds=IntArray(2);record.getLocationOnScreen(bounds)
            val centerX=restored.center.x
            check(centerX > bounds[0]+4*density && centerX < bounds[0]+record.width-4*density &&
                bounds[1]+record.height <= restored.center.y) { "Straight upward slide missed the record button" }
        }
    } finally {
        touch(MotionEvent.ACTION_CANCEL)
        check(app.petGestures.setLongPress(savedGesture))
    }
    val metrics = context.getSystemService(android.view.WindowManager::class.java).currentWindowMetrics
    val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
        android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.systemGestures() or
            android.view.WindowInsets.Type.displayCutout())
    val right = metrics.bounds.right
    val bottom = metrics.bounds.bottom - insets.bottom
    check(home.y + 34*density <= bottom + density) { "The outgoing flight ended in the navigation area" }
    fun parked() = until("pet clipped at physical right edge") { ui {
        val location = IntArray(2)
        pet.getLocationOnScreen(location)
        if (pet.width in (pet.height*.37f).toInt()..(pet.height*.39f).toInt() &&
            abs(location[0]+pet.width-right)<=1 && location[1] + pet.height <= bottom)
            PointF(location[0]+pet.width/2f,location[1]+pet.height/2f) else null
    } }
    fun verifyPullMenu() {
        val exposed = parked()
        val dragStart = SystemClock.uptimeMillis()
        fun pointer(action: Int, x: Float) {
            val event = MotionEvent.obtain(dragStart, SystemClock.uptimeMillis(), action, x, exposed.y, 0)
            try { test.sendPointerSync(event) } finally { event.recycle() }
        }
        pointer(MotionEvent.ACTION_DOWN, exposed.x)
        pointer(MotionEvent.ACTION_MOVE, exposed.x - 24*density)
        pointer(MotionEvent.ACTION_UP, exposed.x - 24*density)
        until("leftward pull revealed both choices above the pet") { ui {
            val menu = WindowInspector.getGlobalWindowViews().filterIsInstance<LinearLayout>().find { group ->
                (0 until group.childCount).map { (group.getChildAt(it) as? TextView)?.text.toString() }.toSet() == setOf("语音", "截屏")
            } ?: return@ui null
            val origin = IntArray(2)
            menu.getLocationOnScreen(origin)
            val petOrigin = IntArray(2)
            pet.getLocationOnScreen(petOrigin)
            true.takeIf { pet.height == pet.width && petOrigin[0] < exposed.x && menu.height > 0 && origin[1] + menu.height <= petOrigin[1] }
        } }
        parked()
    }
    verifyPullMenu()
    val card = "Pet host fixture"
    val staleCard = "Missing pinned card fixture"
    val previousLongPress = org.json.JSONObject(app.petGestures.longPressSettings()).getString("selected")
    try {
        check(app.cardRepository.save(staleCard, "<p>Temporary card for the stale pin.</p>"))
        val staleId = app.cardRepository.idOf(staleCard).value
        ui { check(app.cardOverlay.pin(staleId)) }
        check(app.cardRepository.delete(staleId))
        check(app.cardRepository.read(staleId) == null && app.cardOverlay.pinned() == staleId) {
            "The pin should still refer to the deleted card"
        }

        check(app.cardRepository.save(card, "<p>Card opened by the pet gesture.</p>"))
        val cardId = app.cardRepository.idOf(card).value
        fun cardDisplayed(): Boolean? = ui {
            val titles = ArrayList<View>()
            for (view in WindowInspector.getGlobalWindowViews()) view.findViewsWithText(titles, card, View.FIND_VIEWS_WITH_TEXT)
            true.takeIf { app.cardOverlay.pinned() == cardId && titles.any { view -> (view as? TextView)?.text == card } }
        }
        ui {
            repeat(2) {
                val now = SystemClock.uptimeMillis()
                for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
                    val event = MotionEvent.obtain(now, now, action, pet.width * .5f, pet.height * .5f, 0)
                    try { pet.dispatchTouchEvent(event) } finally { event.recycle() }
                }
            }
        }
        until("double tap opened the newest card despite a stale pin", ::cardDisplayed)
        ui { app.cardOverlay.unpin() }
        parked()
        check(app.petGestures.setLongPress("open-card"))
        val heldAt = SystemClock.uptimeMillis()
        touch(MotionEvent.ACTION_DOWN, heldAt)
        try {
            until("long press used the saved mapping and displayed the card", ::cardDisplayed)
        } finally {
            touch(MotionEvent.ACTION_UP, heldAt)
        }
        ui { app.cardOverlay.unpin() }
        verifyPullMenu()
    } finally {
        check(app.petGestures.setLongPress(previousLongPress))
        ui { app.cardOverlay.unpin() }
        app.cardRepository.delete(staleCard)
        app.cardRepository.delete(card)
    }
    return "right docking, navigation clearance, left pull-to-menu, retraction, double-tap and remapped long-press card opening verified, logo error=${errorDp.toInt()} dp, reversal scale delta=$jump"
}
