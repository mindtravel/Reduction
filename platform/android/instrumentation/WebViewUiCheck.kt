package com.mindtravel.reduction.platform.android

import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.ViewGroup
import android.webkit.WebView
import com.mindtravel.reduction.platform.android.app.AndroidLedger
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.platform.android.ui.activity.EXTRA_OPEN_FULL_APP
import com.mindtravel.reduction.platform.android.ui.activity.MainActivity
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.nio.file.Files
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal fun verifyWebViewUi(test: Instrumentation): String {
    fun <T> ui(action: () -> T): T {
        val task = FutureTask(action)
        test.runOnMainSync(task)
        return task.get()
    }
    val intent = Intent(test.targetContext, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_OPEN_FULL_APP, true)
    val activity = test.startActivitySync(intent) as MainActivity
    try {
        val web = ui { activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as WebView }
        fun evaluate(script: String): String {
            val result = CompletableFuture<String>()
            ui { web.evaluateJavascript(script) { result.complete(it) } }
            return result.get(5, TimeUnit.SECONDS)
        }
        fun awaitState(label: String, read: () -> Boolean) {
            val deadline = SystemClock.uptimeMillis() + 20_000
            do {
                if (read()) return
                SystemClock.sleep(80)
            } while (SystemClock.uptimeMillis() < deadline)
            error("Timed out waiting for $label")
        }
        awaitState("the packaged chat page and its native Android bridge") {
            evaluate("""location.pathname === '/assets/index.html' && document.readyState === 'complete'
                && typeof window.Android?.mikaPhoneSettings === 'function'
                && !!document.querySelector('#settingsBtn') && !document.querySelector('#splash')?.offsetWidth""") == "true"
        }
        val components = verifyCardComponents(test, ::evaluate)
        evaluate("if (!document.querySelector('#settingsSheet').offsetWidth) document.querySelector('#settingsBtn').click()")
        awaitState("the settings dialog") { evaluate("!!document.querySelector('#settingsSheet')?.offsetWidth") == "true" }
        evaluate("document.querySelector('#settings-page-tab-1').click()")
        awaitState("the native phone plugin settings") {
            evaluate("""!!document.querySelector('[data-tool-plugin="mika-phone"] summary')?.offsetWidth""") == "true"
        }
        check(evaluate("""document.querySelector('[data-tool-plugin="card"] h3')?.textContent === 'CARD'
            && !document.querySelector('[data-tool-plugin="card"] [role=switch]')""") == "true")
        val before = evaluate("visualViewport.scale").toDouble()
        val center = ui {
            val position = IntArray(2)
            web.getLocationOnScreen(position)
            Triple(position[0] + web.width / 2f, position[1] + web.height / 2f, web.width.toFloat())
        }
        pinchOut(test, center.first, center.second, center.third)
        awaitState("pinch zoom above 150% of the initial scale") {
            evaluate("visualViewport.scale").toDouble() > before * 1.5
        }
        return JSONObject().put("status", "passed").put("scaleBefore", before)
            .put("scaleAfter", evaluate("visualViewport.scale").toDouble())
            .put("cardComponents", components)
            .put("webView", WebView.getCurrentWebViewPackage()?.versionName).toString()
    } finally {
        ui { activity.finish() }
    }
}

private fun verifyCardComponents(test: Instrumentation, evaluate: (String) -> String): JSONObject {
    fun prepare(request: JSONObject): JSONObject {
        val script = "window.Android.cardComponents(${JSONObject.quote(request.toString())})"
        return JSONObject(JSONTokener(evaluate(script)).nextValue() as String)
    }

    val expense = "<!doctype html><html><head></head><body><table><caption>报销</caption>" +
        "<thead><tr><th>项目</th><th>金额</th></tr></thead>" +
        "<tbody><tr><td>打车</td><td>86</td></tr></tbody></table></body></html>"
    val ref = prepare(JSONObject().put("source", expense)).getJSONArray("blocks").getJSONObject(0).getString("ref")
    val change = JSONObject().put("table", "报销").put("row", "打车").put("column", "金额").put("text", "68")
    val updated = prepare(JSONObject().put("source", expense).put("change", change)).getString("source")
    check(updated == expense.replace(">86</td>", ">68</td>"))
    val stale = JSONObject().put("ref", ref).put("cell", JSONArray().put(1).put(2)).put("text", "99")
    check(prepare(JSONObject().put("source", updated).put("change", stale)).has("error"))

    val root = Files.createTempDirectory(test.targetContext.cacheDir.toPath(), "card-components").toFile()
    try {
        val cards = CardRepository(PersonalStore(AndroidLedger(root.resolve("personal.sqlite3"))), root.resolve("cards"))
        val id = cards.create("CARD component check", expense).value
        val snapshot = JSONObject(cards.cardEditorSnapshot(id))
        val write = JSONObject().put("action", "save").put("scope", snapshot.getString("scope"))
            .put("operationId", UUID.randomUUID().toString()).put("cardId", id)
            .put("revision", snapshot.getString("revision")).put("content", updated)
        check(JSONObject(cards.submitCardWrite(write.toString())).getString("status") == "saved")
        check(JSONObject(cards.cardEditorSnapshot(id)).getString("content") == updated)
        return JSONObject().put("namedEdit", true).put("staleRefRejected", true).put("savedAndReread", true)
    } finally {
        root.deleteRecursively()
    }
}

private fun pinchOut(test: Instrumentation, x: Float, y: Float, width: Float) {
    val down = SystemClock.uptimeMillis()
    val fingers = Array(2) { index ->
        MotionEvent.PointerProperties().apply { id = index; toolType = MotionEvent.TOOL_TYPE_FINGER }
    }
    fun send(action: Int, count: Int, spread: Float) {
        val points = Array(count) { index -> MotionEvent.PointerCoords().apply {
            this.x = x + (if (index == 0) -spread else spread)
            this.y = y
            pressure = 1f
            size = .1f
        } }
        val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, fingers, points,
            0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        try { check(test.uiAutomation.injectInputEvent(event, true)) } finally { event.recycle() }
    }
    val start = width * .08f
    val finish = width * .36f
    val second = 1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT
    send(MotionEvent.ACTION_DOWN, 1, start)
    send(MotionEvent.ACTION_POINTER_DOWN or second, 2, start)
    for (step in 1..12) {
        SystemClock.sleep(16)
        send(MotionEvent.ACTION_MOVE, 2, start + (finish - start) * step / 12)
    }
    send(MotionEvent.ACTION_POINTER_UP or second, 2, finish)
    send(MotionEvent.ACTION_UP, 1, finish)
}
