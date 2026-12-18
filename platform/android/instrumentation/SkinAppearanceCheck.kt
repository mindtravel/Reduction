package com.mindtravel.reduction.platform.android

import android.app.Instrumentation
import android.content.Intent
import android.content.pm.LauncherApps
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.view.PixelCopy
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import android.webkit.WebView
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.plugin.standard.settings.InstalledSkins
import com.mindtravel.reduction.platform.android.ui.activity.EXTRA_OPEN_FULL_APP
import com.mindtravel.reduction.platform.android.ui.activity.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Runs only against the debug app. Captures its top bar and native marks in their own surfaces. */
internal fun verifySkinAppearance(test: Instrumentation, afterRestart: Boolean): String {
    val context = test.targetContext
    check(com.mindtravel.reduction.BuildConfig.DEBUG && Settings.canDrawOverlays(context))
    fun <T> ui(block: () -> T): T {
        val result = FutureTask(block)
        test.runOnMainSync(result)
        return result.get()
    }
    fun <T : Any> await(label: String, read: () -> T?): T {
        val end = SystemClock.elapsedRealtime() + 25_000
        do {
            read()?.let { return it }
            SystemClock.sleep(80)
        } while (SystemClock.elapsedRealtime() < end)
        error("Timed out waiting for $label")
    }
    val launch = Intent(context, MainActivity::class.java)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra(EXTRA_OPEN_FULL_APP, true)
    val pm = context.packageManager
    val launcherApps = context.getSystemService(LauncherApps::class.java)
    val catalog = context.assets.open("skin-catalog.json").use { InstalledSkins.read(it) }
    val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(context.packageName)
    val rows = JSONArray()
    fun capture(skin: String, name: String, change: Boolean) {
        val activity = test.startActivitySync(launch) as MainActivity
        val launcherMark = try {
            val web = ui { activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as WebView }
            fun evaluate(code: String): String {
                val result = CompletableFuture<String>()
                ui { web.evaluateJavascript(code) { result.complete(it) } }
                return result.get(5, TimeUnit.SECONDS)
            }
            fun awaitPresentedFrame() {
                val frameReady = CompletableFuture<Unit>()
                ui {
                    web.postVisualStateCallback(0, object : WebView.VisualStateCallback() {
                        override fun onComplete(requestId: Long) {
                            web.postOnAnimation { web.postOnAnimation { frameReady.complete(Unit) } }
                        }
                    })
                }
                frameReady.get(8, TimeUnit.SECONDS)
            }
            await("the packaged skin selector") {
                true.takeIf { evaluate("document.readyState === 'complete' && !!document.querySelector('#skinSelect option') && !document.querySelector('#splash')?.offsetWidth") == "true" }
            }
            fun region(selector: String): Rect {
                val geometry = JSONObject(evaluate("""
                    (() => {
                      const target = document.querySelector(${JSONObject.quote(selector)});
                      const rect = target.getBoundingClientRect();
                      const viewport = window.visualViewport || {offsetLeft: 0, offsetTop: 0, width: window.innerWidth};
                      return { left: rect.left - viewport.offsetLeft, top: rect.top - viewport.offsetTop,
                        right: rect.right - viewport.offsetLeft, bottom: rect.bottom - viewport.offsetTop,
                        viewportWidth: viewport.width };
                    })()
                """.trimIndent()))
                return ui {
                    val offset = IntArray(2)
                    web.getLocationInWindow(offset)
                    val scale = web.width / geometry.getDouble("viewportWidth")
                    val left = kotlin.math.floor(geometry.getDouble("left") * scale).toInt()
                    val top = kotlin.math.floor(geometry.getDouble("top") * scale).toInt()
                    val right = kotlin.math.ceil(geometry.getDouble("right") * scale).toInt()
                    val bottom = kotlin.math.ceil(geometry.getDouble("bottom") * scale).toInt()
                    check(left >= 0 && top >= 0 && right <= web.width && bottom <= web.height &&
                        right - left >= 12 && bottom - top >= 12) { "$selector is outside the app's visible WebView" }
                    Rect(left + offset[0], top + offset[1], right + offset[0], bottom + offset[1])
                }
            }
            fun clickVisible(selector: String) {
                val target = JSONObject.quote(selector)
                await("the visible WebView control $selector") {
                    true.takeIf { evaluate("""
                        (() => {
                          const target = document.querySelector($target);
                          if (!target || target.disabled) return false;
                          const bounds = target.getBoundingClientRect();
                          const hit = document.elementFromPoint((bounds.left + bounds.right) / 2, (bounds.top + bounds.bottom) / 2);
                          if (!bounds.width || !bounds.height || !hit || !target.contains(hit)) return false;
                          target.click();
                          return true;
                        })()
                    """.trimIndent()) == "true" }
                }
            }
            val settingsVisible = "!!document.getElementById('settingsSheet').offsetWidth"
            // A fresh library can open model setup on its own. Begin with the normal top bar visible.
            if (evaluate(settingsVisible) == "true") {
                clickVisible("#closeSettings")
                await("the closed setup sheet") { true.takeIf { evaluate(settingsVisible) == "false" } }
            }
            clickVisible("#settingsBtn")
            await("the opened settings sheet") {
                true.takeIf { evaluate(settingsVisible) == "true" }
            }
            // Use the packaged settings handlers to prepare each skin sample.
            clickVisible("#settings-page-tab-1")
            await("the skin control in the Plugins settings tab") {
                true.takeIf { evaluate("!!document.querySelector('#skinSelect').offsetWidth") == "true" }
            }
            if (change) {
                val requested = JSONObject.quote(skin)
                check(evaluate("""
                    (() => {
                      const select = document.querySelector('#skinSelect');
                      if (![...select.options].some(option => !option.disabled && option.value === $requested)) return false;
                      select.value = $requested;
                      select.dispatchEvent(new Event('change', {bubbles:true}));
                      return true;
                    })()
                """.trimIndent()) == "true")
            } else {
                check(evaluate("document.querySelector('#skinSelect').value") == JSONObject.quote(skin))
            }
            clickVisible("#closeSettings")
            await("persisted and displayed skin $skin") {
                true.takeIf { evaluate(settingsVisible) == "false" &&
                    evaluate("document.documentElement.dataset.skin") == JSONObject.quote(skin) &&
                    AppCore.get(context).appearance.export().optJSONObject("skin")?.optString("value") == skin }
            }
            check(evaluate("document.querySelector('.topbar .logo').getAttribute('aria-label')") == "\"Reduction\"")
            val artwork = evaluate("getComputedStyle(document.querySelector('.topbar .logo .logo-art')).backgroundImage")
            if (skin == "handwritten_letter") {
                check(artwork.contains("/assets/skin-logos/handwritten_letter.svg")) { "The top bar omitted the packaged letter artwork" }
            } else {
                check(artwork == "\"none\"") { "Unexpected artwork for the circular mark in $skin" }
            }
            awaitPresentedFrame()
            val logo = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
            val logoBounds = region(".topbar .logo")
            val copied = CompletableFuture<Int>()
            ui {
                PixelCopy.request(activity.window, logoBounds, logo, { copied.complete(it) }, Handler(Looper.getMainLooper()))
            }
            check(copied.get(8, TimeUnit.SECONDS) == PixelCopy.SUCCESS) { "Cannot copy the visible top-bar logo for $skin" }
            val launcherMark = await("the unique system launcher icon for $skin") {
                val entry = pm.queryIntentActivities(launcher, 0).singleOrNull() ?: return@await null
                if (context.resources.getResourceEntryName(entry.iconResource) != "launcher_skin_" + skin.replace('-', '_')) return@await null
                val systemEntry = launcherApps.getActivityList(context.packageName, Process.myUserHandle()).singleOrNull()
                    ?: return@await null
                if (systemEntry.componentName.className != entry.activityInfo.name) return@await null
                val icon = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                val drawable = systemEntry.getIcon(context.resources.displayMetrics.densityDpi)
                drawable.setBounds(0, 0, icon.width, icon.height)
                drawable.draw(Canvas(icon))
                entry.activityInfo.name to icon
            }
            Triple(launcherMark.first, launcherMark.second, logo)
        } finally {
            // MainActivity.onStop undocks the pet. A foreground layout pass must not re-dock it mid-sample.
            ui { activity.finish() }
        }
        val petMark = await("the full visible floating pet after leaving $skin") {
            ui {
                val pet = WindowInspector.getGlobalWindowViews().find {
                    it.javaClass.simpleName == "PetView" && it.isShown && it.alpha > .95f &&
                        it.width > 0 && it.width == it.height
                } ?: return@ui null
                val image = Bitmap.createBitmap(128, 128, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(image)
                canvas.scale(128f / pet.width, 128f / pet.height)
                pet.draw(canvas)
                image
            }
        }
        val row = JSONObject().put("skin", skin).put("label", name).put("launcher", launcherMark.first)
            .put("settingsOpenDriver", "visible-webview-click").put("settingsCloseDriver", "visible-webview-click")
        val style = catalog.petAppearance(skin)
        for ((kind, bitmap) in listOf("logo" to launcherMark.third, "icon" to launcherMark.second, "pet" to petMark)) {
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
            if (skin == "handwritten_letter") {
                check(pixels.count { it == Color.rgb(255, 249, 233) } > 12) {
                    "The $kind does not show the native letter paper fill"
                }
            } else if (!style.paper) {
                check(pixels.count { it == style.ink } > 4 && pixels.count { it == style.surface } > 40) {
                    "The $kind does not show the packaged foreground and surface colors for $skin"
                }
            }
            val file = File(context.cacheDir, "skin-$name-$kind.png")
            file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
            val reduced = Bitmap.createScaledBitmap(bitmap, 12, 12, true)
            val samples = java.nio.ByteBuffer.allocate(12 * 12 * 4)
            for (y in 0 until 12) for (x in 0 until 12) samples.putInt(reduced.getPixel(x, y))
            row.put(kind, android.util.Base64.encodeToString(samples.array(), android.util.Base64.NO_WRAP))
            reduced.recycle()
            bitmap.recycle()
        }
        rows.put(row)
    }
    if (afterRestart) {
        capture("black_minimal", "restart-classic", false)
        capture("handwritten_letter", "restored-paper", true)
        writeSkinComparison(context.cacheDir)
    } else {
        capture("handwritten_letter", "paper", true)
        capture("white_minimal", "white_minimal", true)
        capture("black_minimal", "black_minimal", true)
    }
    return JSONObject().put("status", "passed").put("pid", Process.myPid()).put("samples", rows).toString()
}

private fun writeSkinComparison(cache: File) {
    val preview = Bitmap.createBitmap(715, 550, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(preview)
    canvas.drawColor(Color.rgb(244, 245, 247))
    val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(28, 31, 36)
        textSize = 23f
    }
    canvas.drawText("手机顶栏", 190f, 40f, text)
    canvas.drawText("桌面图标", 365f, 40f, text)
    canvas.drawText("悬浮桌宠", 540f, 40f, text)
    val samples = listOf("paper" to "手写信笺", "white_minimal" to "白色主题", "black_minimal" to "黑色主题")
    samples.forEachIndexed { row, (name, title) ->
        val top = 64f + 160f * row
        canvas.drawText(title, 20f, top + 75f, text)
        for ((col, kind) in listOf("logo", "icon", "pet").withIndex()) {
            val bitmap = checkNotNull(BitmapFactory.decodeFile(File(cache, "skin-$name-$kind.png").path))
            canvas.drawBitmap(bitmap, 172f + col * 175f, top, null)
            bitmap.recycle()
        }
    }
    File(cache, "skin-comparison.png").outputStream().use { check(preview.compress(Bitmap.CompressFormat.PNG, 100, it)) }
    preview.recycle()
}
