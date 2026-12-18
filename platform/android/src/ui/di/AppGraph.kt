package com.mindtravel.reduction.platform.android.ui.di

import android.webkit.WebView
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.platform.android.update.ui.UpdateController
import com.mindtravel.reduction.platform.android.update.AssetUpdater
import com.mindtravel.reduction.platform.android.ui.activity.MainActivity
import com.mindtravel.reduction.platform.android.ui.bridge.AndroidBridge
import com.mindtravel.reduction.platform.android.ui.bridge.JsEmitter
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope

/**
 * The screen's own wiring: the bridge the web page talks to, and the things only a
 * screen can do — install an update, ask for a permission. The conversation itself lives
 * in [AppCore]; this attaches to it and detaches again when the screen goes away.
 */
class AppGraph(
    activity: MainActivity,
    webView: WebView,
    scope: CoroutineScope
) {
    val core = AppCore.get(activity)
    private val emitter = JsEmitter(webView)

    private val updateController = UpdateController(
        host = activity,
        source = core.updateSource,
        updateAssets = AssetUpdater(activity, core.updateSource, emitter)::updateIfNeeded,
        emitter = emitter,
        scope = scope
    )

    val bridge = AndroidBridge(activity, core, updateController) { name, format ->
        scope.launch(Dispatchers.IO) {
            val result = runCatching { com.mindtravel.reduction.platform.android.web.CardExport(activity,core.cardRepository,core.articles::publicSource).save(name,format) }
            emitter.onCardExport(result.fold({ "已导出到 $it" },{ "导出失败 "+it.message }))
        }
        "正在导出"
    }

    init {
        core.ui.attach(events = emitter, permissions = activity, approvals = activity)
        core.pc.onVerified = { updateController.onComputerVerified() }
    }

    fun onStartup() {
        core.connectSavedComputer()
    }

    fun onResume() {
        updateController.onForeground()
        core.connectSavedComputer()
    }

    fun onPause() = updateController.onBackground()

    fun onUpdateInstallerReturned() = updateController.onInstallerReturned()

    /** The screen is going away; the conversation carries on without it. */
    fun dispose() {
        core.pc.onVerified = {}
        core.ui.detach(emitter)
    }
}
