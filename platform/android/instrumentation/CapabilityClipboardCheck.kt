package com.mindtravel.reduction.platform.android

import android.app.Instrumentation
import android.content.ClipboardManager
import android.content.Intent
import android.view.ViewGroup
import android.webkit.WebView
import com.mindtravel.reduction.platform.android.ui.activity.MainActivity
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun verifyPackageClipboard(test: Instrumentation) {
    val activity = test.startActivitySync(Intent(test.targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
    lateinit var view: WebView
    test.runOnMainSync { view = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as WebView }
    fun evaluate(script: String): String {
        var result = ""
        val latch = CountDownLatch(1)
        test.runOnMainSync { view.evaluateJavascript(script) { result=it; latch.countDown() } }
        check(latch.await(5,TimeUnit.SECONDS)) { "WebView did not reply" }
        return result
    }
    fun until(stage: String, check: ()->Boolean) {
        repeat(450) { if (check()) return; Thread.sleep(100) }
        val page = evaluate("JSON.stringify({url:location.pathname, title:document.title, rows:document.querySelectorAll('#cardList .card-row').length, tab:!!document.getElementById('tabCards'), focused:document.hasFocus()})")
        error("Android clipboard fixture timed out during " + stage + ": " + page)
    }
    val suffix = UUID.randomUUID().toString().take(12)
    val id = "ext-copy-" + suffix
    val card = "Copy fixture " + suffix
    val public = "visible-" + suffix
    val secret = "private-" + suffix
    val pack = JSONObject().put("apiVersion",1).put("version",1).put("id",id).put("name","Copy policy").put("kind","privacy")
        .put("description","Fixture").put("provider",JSONObject().put("redact",org.json.JSONArray().put(secret)))
    fun command(payload: JSONObject) = evaluate("Android.capabilitySettings("+JSONObject.quote(payload.toString())+")")
    fun writeCard(fields: JSONObject): JSONObject {
        val scope = org.json.JSONTokener(evaluate("Android.cardWriteScope()")).nextValue() as String
        val request = fields.put("scope",scope).put("operationId",UUID.randomUUID().toString())
        val raw = evaluate("Android.submitCardWrite("+JSONObject.quote(request.toString())+")")
        return JSONObject(org.json.JSONTokener(raw).nextValue() as String)
    }
    var fixtureId: String? = null
    var previousPrivacy = JSONObject.quote("redact-private")
    try {
        until("WebView startup") { evaluate("!!window.Android && document.readyState === 'complete' && !!document.getElementById('cardCopy')") == "true" }
        previousPrivacy = evaluate("Android.publicCardPrivacy('')")
        evaluate("if (!document.getElementById('settingsSheet').classList.contains('hidden')) document.getElementById('closeSettings').click()")
        command(JSONObject().put("action","install").put("manifest",pack))
        command(JSONObject().put("id",id).put("enabled",true))
        check(evaluate("Android.publicCardPrivacy('')") == JSONObject.quote(id))
        val created = writeCard(JSONObject().put("action","create").put("path",card).put("content","$public $secret end"))
        check(created.getString("status") == "created")
        fixtureId = created.getString("cardId")
        check(evaluate("Android.readCard("+JSONObject.quote(card)+").includes("+JSONObject.quote(secret)+")") == "true")
        val idJson = evaluate("Android.resolveCardLink("+JSONObject.quote(card)+")")
        val row = "Array.from(document.querySelectorAll('#cardList .card-row')).find(el=>el.dataset.key==='card:'+" + idJson + " || el.title===" + JSONObject.quote(card) + ")"
        evaluate("document.getElementById('tabCards').click()")
        until("directory card") { evaluate("Boolean("+row+")") == "true" }
        evaluate("("+row+").click()")
        until("Copy button") { evaluate("document.getElementById('cardCopy').getClientRects().length > 0") == "true" }
        test.runOnMainSync {
            activity.window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            view.requestFocus()
        }
        until("foreground card window") { evaluate("document.hasFocus()") == "true" }
        evaluate("document.getElementById('cardCopy').click()")
        until("system clipboard") {
            var copied = ""
            test.runOnMainSync {
                val manager = activity.getSystemService(ClipboardManager::class.java)
                copied = manager.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            }
            copied.contains(public) && copied.contains("end") && !copied.contains(secret)
        }
        check(evaluate("Android.readCard("+JSONObject.quote(card)+").includes("+JSONObject.quote(secret)+")") == "true")
    } finally {
        val removal = command(JSONObject().put("action","uninstall").put("id",id))
        check(evaluate("(() => { try { Android.projectPublicCard('plain'); return false } catch { return true } })()") == "true")
        evaluate("Android.publicCardPrivacy("+previousPrivacy+")")
        runCatching {
            val rows = org.json.JSONArray(org.json.JSONTokener(removal).nextValue() as String)
            val row = (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == id }
            command(JSONObject().put("action","forget-shared").put("id",id).put("version",row.getInt("libraryVersion")).put("digest",row.getString("libraryDigest")))
        }
        fixtureId?.let { cardId ->
            val raw = evaluate("Android.cardEditorSnapshot(" + JSONObject.quote(cardId) + ")")
            val snapshot = JSONObject(org.json.JSONTokener(raw).nextValue() as String)
            check(writeCard(JSONObject().put("action","delete").put("cardId",cardId)
                .put("revision",snapshot.getString("revision"))).getString("status") == "deleted")
        }
        test.runOnMainSync { activity.finish() }
    }
}
