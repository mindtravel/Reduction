package com.mindtravel.reduction.platform.android.ui.di

import android.webkit.WebView
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.platform.android.update.ui.UpdateController
import com.mindtravel.reduction.platform.android.update.AssetUpdater
import com.mindtravel.reduction.platform.android.update.UpdateClient
import com.mindtravel.reduction.platform.android.ui.activity.MainActivity
import com.mindtravel.reduction.platform.android.ui.bridge.AndroidBridge
import com.mindtravel.reduction.platform.android.ui.bridge.CardBridge
import com.mindtravel.reduction.platform.android.ui.bridge.ChatBridge
import com.mindtravel.reduction.platform.android.ui.bridge.JsEmitter
import com.mindtravel.reduction.platform.android.ui.bridge.PcBridge
import com.mindtravel.reduction.platform.android.ui.bridge.SettingsBridge
import com.mindtravel.reduction.platform.android.ui.bridge.SystemBridge
import com.mindtravel.reduction.platform.android.ui.bridge.UpdateBridge
import com.mindtravel.reduction.platform.android.ui.bridge.VoiceBridge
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

    private val updateClient = UpdateClient()
    private val updateController = UpdateController(
        host = activity,
        client = updateClient,
        updateAssets = AssetUpdater(activity, updateClient, emitter)::updateIfNeeded,
        emitter = emitter,
        scope = scope
    )

    private val voiceBridge = VoiceBridge(core.recording, core.speech, core.voice, core.personalLog)

    val bridge = AndroidBridge(
        onTaskRead = core::taskRead,
        settings = SettingsBridge(core.settingsRepository, core.conversation, core.personalLog, core.appearance, core::pairedModelAvailability),
        voice = voiceBridge,
        chat = ChatBridge(core.conversation),
        cards = CardBridge(core.cardRepository, core.cardOverlay, { activity.askToAllowOverlay() }, { name, format ->
            scope.launch(Dispatchers.IO) {
                val result = runCatching { com.mindtravel.reduction.platform.android.web.CardExport(activity,core.cardRepository,core.articles::publicSource).save(name,format) }
                emitter.onCardExport(result.fold({ "已导出到 $it" },{ "导出失败 "+it.message }))
            }
            "正在导出"
        }, core.articles, core::publicCardPrivacy, core.personalLog),
        pc = PcBridge(core.pc, core.personalLog),
        readPcLibraryState = core.phoneSync::libraryState,
        readPcLibraryStatus = core.phoneSync::libraryStatusJson,
        pdfTranslation = core.pdfTranslation,
        conflictReview = core::reviewCardConflict,
        update = UpdateBridge(updateController),
        system = SystemBridge(activity, core.settingsRepository, voiceBridge),
        memos = core.memoStore,
        alarms = core.alarms,
        manageCapabilities = core::capabilitySettings,
        manageMika = core::mikaPhoneSettings,
        modelProviders = core::installedModelProviders,
        journal = core.personalLog,
        petLongPressSettings = core.petGestures::longPressSettings,
        savePetLongPress = core.petGestures::setLongPress
    )

    init {
        core.ui.attach(events = emitter, permissions = activity, approvals = activity)
        core.pc.onUpdateSignal = { updateController.check() }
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
        core.pc.onUpdateSignal = {}
        core.ui.detach(emitter)
    }
}
