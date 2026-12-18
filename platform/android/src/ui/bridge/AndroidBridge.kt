package com.mindtravel.reduction.platform.android.ui.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.webkit.JavascriptInterface
import com.mindtravel.reduction.BuildConfig
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.platform.android.app.AppCore
import com.mindtravel.reduction.platform.android.cards.PhoneCardAssets
import com.mindtravel.reduction.platform.android.ui.activity.MainActivity
import com.mindtravel.reduction.platform.android.update.ui.UpdateController
import com.mindtravel.reduction.plugin.standard.cards.attachFile
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.plugin.standard.settings.SettingsSaveReceipt
import com.mindtravel.reduction.plugin.standard.tasks.MemoView
import org.json.JSONObject
import java.util.Base64

/**
 * The page's `window.Android`. Each method is the whole bridge for its name: it calls the core
 * directly, with no second bridge object in between. Names and signatures follow the web
 * bridge contract.
 */
class AndroidBridge(
    private val activity: MainActivity,
    private val core: AppCore,
    private val update: UpdateController,
    /** Starts exporting a card in the background and returns the message to show meanwhile. */
    private val startCardExport: (String, String) -> String,
) {
    private val settings get() = core.settingsRepository
    private val conversation get() = core.conversation
    private val cards get() = core.cardRepository
    private val journal get() = core.personalLog

    @JavascriptInterface
    fun loadAppearance(): String = core.appearance.export().toString()
    @JavascriptInterface
    fun setAppearance(key: String, value: String): Boolean = runCatching { core.appearance.set(key, value) }.getOrElse {
        Logs.add("Appearance save failed: ${it.javaClass.simpleName}")
        false
    }

    @JavascriptInterface
    fun loadSettings(): String = settings.loadForUi()

    @JavascriptInterface
    fun resolveModelProfile(role: String, draft: String): String = run {
        val paired = try { core.pairedModelAvailability() } catch (_: Exception) { null }
        val preview = com.mindtravel.reduction.runtime.model.TaskModelRoles.preview(role, draft, paired)
        val taskRole = paired?.let { com.mindtravel.reduction.runtime.model.TaskModelRoles.parse(it.optJSONObject("taskRoles")) }
            ?.optJSONObject(role) ?: return@run preview
        JSONObject(preview).put("taskRole", taskRole).toString()
    }

    @JavascriptInterface
    fun capabilitySettings(raw: String): String = core.capabilitySettings(raw)

    @JavascriptInterface
    fun mikaPhoneSettings(raw: String): String = core.mikaPhoneSettings(raw)

    @JavascriptInterface
    fun saveSettings(json: String): String = run {
        val result = try { settings.saveEdit(json) } catch (failure: Exception) {
            SettingsSaveReceipt.capture { throw failure }
        }
        val receipt = JSONObject(result)
        if (receipt.opt("ok") == true) journal.action("settings.save")
        else Logs.add("saveSettings failed: " + receipt.optString("code", "unavailable"))
        result
    }

    @JavascriptInterface
    fun modelSettingsConflict(raw: String): String = run {
        val result = try { settings.modelSettingsConflict(raw) } catch (failure: Exception) {
            SettingsSaveReceipt.capture { throw failure }
        }
        if (JSONObject(result).opt("ok") == true && JSONObject(raw).optString("mode") == "resolve")
            journal.action("settings.model_conflict.resolve")
        result
    }

    @JavascriptInterface
    fun loadHistory(): String = conversation.historyJson()

    @JavascriptInterface
    fun chatPageState(raw: String): Boolean = conversation.chatPageState(raw)

    @JavascriptInterface
    fun acknowledgeChatRender(raw: String): Boolean = conversation.acknowledgeChatRender(raw)

    @JavascriptInterface
    fun recordChatDraft(raw: String): Boolean = conversation.recordChatDraft(raw)

    @JavascriptInterface
    fun clearHistory(): Boolean = conversation.clear()

    @JavascriptInterface
    fun requestMicPermission(): Unit = core.recording.requestMicPermission()

    @JavascriptInterface
    fun hasMicPermission(): Boolean = core.recording.hasMicPermission()

    @JavascriptInterface
    fun beginCapture(id: String): Unit = run {
        journal.action("voice.start", "", id)
        core.recording.startRecording(id)
    }

    @JavascriptInterface
    fun submitCapture(id: String): Unit = run {
        journal.action("voice.stop", "", id)
        core.recording.stopAndTranscribe(id)
    }

    @JavascriptInterface
    fun discardCapture(id: String): Unit = run {
        journal.action("voice.cancel", "", id)
        core.recording.cancelRecording(id)
    }

    @JavascriptInterface
    fun voiceState(): String = core.voice.snapshot()

    @JavascriptInterface
    fun voiceFinish(): Unit = core.voice.finishTurn()

    @JavascriptInterface
    fun voiceCancel(): Unit = core.voice.cancel()

    @JavascriptInterface
    fun speak(id: String, text: String): Unit = run {
        journal.action("tts.speak", "chars=${text.length}", id)
        core.speech.speak(id, text)
    }

    @JavascriptInterface
    fun previewVoice(id: String, apiKey: String, voiceName: String): Unit = core.speech.previewVoice(id, apiKey, voiceName)

    @JavascriptInterface
    fun stopSpeaking(): Unit = run {
        journal.action("tts.stop")
        core.speech.stop(notify = true)
    }

    @JavascriptInterface
    fun clearAudioCache(): String = core.speech.clearCache()

    /** The author's private log for one exchange: its messages, raw audio and app actions. */
    @JavascriptInterface
    fun personalLog(session: String): String = journal.entries(session)

    /** Which exchanges the private log holds, and how much each one has. */
    @JavascriptInterface
    fun personalLogSessions(): String = journal.sessions()

    /** The exchange the app is in now. */
    @JavascriptInterface
    fun personalLogCurrent(): String = journal.session()

    /** Where the private files are kept on this device. */
    @JavascriptInterface
    fun personalLogLocation(): String = journal.location()

    @JavascriptInterface
    fun listCards(): String = cards.directoryJson()

    @JavascriptInterface
    fun importCard(source: String): String = com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(source)

    @JavascriptInterface
    fun cardComponents(request: String): String = com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge.prepare(request)

    @JavascriptInterface
    fun cardSuggestions(name: String): String = cards.suggestions.list(name).toString()
    @JavascriptInterface
    fun addCardSuggestion(name: String, json: String): String = cards.addSuggestion(name, JSONObject(json))
    @JavascriptInterface
    fun resolveCardSuggestion(name: String, id: String): Boolean = cards.resolveSuggestion(name, id)

    @JavascriptInterface
    fun readCard(name: String): String = run {
        journal.action("card.read", name)
        cards.openDocument(name)?.text.orEmpty()
    }

    /**
     * The phone reads the same card body, and adds a display body where attachment and workspace
     * assets become placeholders because their bytes live on the paired computer. `content` stays
     * the raw source for editing and writing.
     */
    @JavascriptInterface
    fun readCardForPhone(name: String): String = run {
        journal.action("card.read", name)
        val id = runCatching { cards.resolve(name)?.id?.value }.getOrNull() ?: name
        val raw = cards.cardEditorSnapshot(id)
        if (raw.isEmpty()) return@run raw
        val snapshot = JSONObject(raw)
        snapshot.put("display", PhoneCardAssets.present(cards.listAttachments(id), snapshot.getString("content")).source)
        snapshot.toString()
    }

    /** An explicit tap on one attachment. Reports an unsupported protocol instead of faking a file. */
    @JavascriptInterface
    fun downloadCardAsset(card: String, assetId: String): String = run {
        val result = PhoneCardAssets.download(cards.listAttachments(card), assetId)
        journal.action("card.asset.download", "$card/$assetId/${result.status}")
        result.toJson().toString()
    }

    @JavascriptInterface
    fun canShareCard(name: String): Boolean = !cards.privateForSharing(name)

    @JavascriptInterface
    fun cardPurpose(name: String): String = cards.purpose(name)

    @JavascriptInterface
    fun startPdfTranslation(blocks: String): String = core.cardJobs.startTranslation(blocks)
    @JavascriptInterface
    fun cancelPdfTranslation(id: String): Unit = core.cardJobs.cancel(id)
    @JavascriptInterface
    fun startCardRewrite(input: String): String = core.cardJobs.startRewrite(input)
    @JavascriptInterface
    fun cancelCardRewrite(id: String): Unit = core.cardJobs.cancel(id)
    @JavascriptInterface
    fun exportCard(name: String, format: String): String = startCardExport(name, format)

    @JavascriptInterface
    fun cardExportFormats(): String = CardExportRoutes.menu(CardExportRoutes.Host.ANDROID).toString()

    @JavascriptInterface
    fun cardWriteScope(): String = cards.cardWriteScope()

    @JavascriptInterface
    fun cardEditorSnapshot(cardId: String): String = cards.cardEditorSnapshot(cardId)

    @JavascriptInterface
    fun cardEditDiagnostic(raw: String): Boolean = com.mindtravel.reduction.plugin.standard.cards.recordCardEditDiagnostic(raw)

    @JavascriptInterface
    fun submitCardWrite(request: String): String = cards.submitCardWrite(request).also { result ->
        when (JSONObject(result).optString("status")) {
            "created", "saved" -> journal.action("card.save")
            "moved" -> journal.action("card.move")
            "deleted" -> journal.action("card.delete")
            "restored" -> journal.action("card.restore")
        }
    }

    @JavascriptInterface
    fun renameCard(request: String): String = cards.renameCard(request).also { result ->
        if (JSONObject(result).optString("status") == "renamed") journal.action("card.rename")
    }

    @JavascriptInterface
    fun undoCard(request: String): String = cards.undoCard(request).also { result ->
        if (JSONObject(result).optString("status") == "saved") journal.action("card.undo")
    }

    @JavascriptInterface
    fun resolveCardLink(reference: String): String = cards.resolveLink(reference)

    @JavascriptInterface
    fun deleteCardFolder(request: String): String = cards.deleteFolderRequest(request)

    @JavascriptInterface
    fun listTrashedCards(): String = cards.trashListJson()

    @JavascriptInterface
    fun attachCardFile(card: String, name: String, base64: String): Boolean = attachText(card, name, base64)

    @JavascriptInterface
    fun stageCardAttachment(name: String, type: String, base64: String): String =
        cards.stageAttachment(name, type, Base64.getDecoder().decode(base64))

    @JavascriptInterface
    fun releaseCardAttachment(id: String): Boolean = cards.releaseStagedAttachment(id)

    @JavascriptInterface
    fun attachTextFile(card: String, name: String, base64: String): Boolean = attachText(card, name, base64)

    private fun attachText(card: String, name: String, base64: String): Boolean {
        cards.attachFile(card, name, Base64.getDecoder().decode(base64))
        journal.action("card.attach", "$card/$name")
        return true
    }

    /** The article template and stylesheet in use: {template, style, problem}. */
    @JavascriptInterface
    fun articleTemplate(): String = JSONObject().put("template", core.articles.template()).put("style", core.articles.style())
        .put("problem", core.articles.templateProblem() ?: JSONObject.NULL).toString()

    @JavascriptInterface
    fun projectPublicCard(source: String): String = core.articles.publicSource(source)

    @JavascriptInterface
    fun publicCardCopy(request: String): String = core.articles.publicClipboard(request, cards::requireShareable)

    @JavascriptInterface
    fun publicCardPrivacy(selection: String): String = core.publicCardPrivacy(selection)

    /** One page of a PDF kept in a card, as the page drew it: a JPEG in base64. */
    @JavascriptInterface
    fun saveCardPage(pdfId: String, page: Int, base64: String): Boolean =
        runCatching { cards.savePage(pdfId, page, Base64.getDecoder().decode(base64)) }.getOrDefault(false)

    /** How many pages of a PDF have been kept as pictures; 0 when it has not been drawn yet. */
    @JavascriptInterface
    fun cardPages(pdfId: String): Int = cards.pages(pdfId).size

    /** The to-dos in the review card's three blocks, and how well the reminders can work. */
    @JavascriptInterface
    fun memoView(): String = runCatching {
        MemoView.json(core.memoStore, core.alarms.capabilities())
    }.getOrDefault("{}")

    /** Ticking a to-do off on the card: a finished one leaves the reminders and stays in the record. */
    @JavascriptInterface
    fun setMemoDone(id: Int, done: Boolean): Boolean = runCatching { core.memoStore.setDone(id, done) != null }.getOrDefault(false)

    /** The system page where exact alarms are allowed, for a user who wants them to the minute. */
    @JavascriptInterface
    fun askForExactAlarms(): Boolean = run { activity.askForExactAlarms(); true }

    /** The system page where the user may pick Reduction as the default assistant. The user makes the choice there. */
    @JavascriptInterface
    fun openAssistantSettings(): Boolean = run { activity.runOnUiThread { activity.openAssistantSettings() }; true }

    /** The runtime permission for notifications, where the system asks the user for it. */
    @JavascriptInterface
    fun askForNotifications(): Boolean = run { activity.askForNotifications(); true }

    /** The card that floats over other apps, or blank. */
    @JavascriptInterface
    fun floatingCard(): String = core.cardOverlay.pinned()

    /** Floats [name]; a blank name puts the floating card away. False: the user has to allow it first, and was shown where. */
    @JavascriptInterface
    fun floatCard(name: String): Boolean = run {
        if (name.isBlank()) {
            core.cardOverlay.unpin()
            journal.action("card.float.off")
            return@run true
        }
        val shown = core.cardOverlay.pin(name)
        if (!shown) activity.askToAllowOverlay()
        if (shown) journal.action("card.float", name)
        shown
    }

    @JavascriptInterface
    fun submitVoice(id: String, text: String, pictures: String): Boolean =
        conversation.submitVoice(id, text, pictures, null, core.voiceTraceFor(id))

    @JavascriptInterface
    fun taskRead(id: String, operation: String, args: String): Unit = core.taskRead(id, operation, args)

    @JavascriptInterface
    fun submitText(text: String): Boolean = conversation.submit(text)

    /** What was typed, with pictures: a JSON list of {name, mediaType, base64}. */
    @JavascriptInterface
    fun submitPictures(text: String, picturesJson: String): Boolean = conversation.submitWithPictures(text, picturesJson)

    /** Answer a saved message whose turn failed, through the normal reply path. */
    @JavascriptInterface
    fun retryMessage(messageId: String): Boolean = conversation.retry(messageId)

    @JavascriptInterface
    fun pcConnect(): Unit = run {
        journal.action("pc.connect")
        core.pc.connect()
    }

    @JavascriptInterface
    fun pcConnected(): Boolean = core.pc.isConnected()

    @JavascriptInterface
    fun pcState(): String = core.pc.state()

    @JavascriptInterface
    fun pcConnectionStatus(): String = core.pc.statusJson()

    @JavascriptInterface
    fun pcLibraryState(): String = core.phoneSync.libraryState()

    @JavascriptInterface
    fun pcLibraryStatus(): String = core.phoneSync.libraryStatusJson()

    @JavascriptInterface
    fun pcInfo(id: String): Unit = run {
        journal.action("pc.info", "", id)
        core.pc.info(id)
    }

    @JavascriptInterface
    fun pcPublicKey(): String = core.pc.publicKey()

    @JavascriptInterface
    fun pcConfirmHostKey(id: String, host: String, port: Int, user: String, expected: String): Unit =
        core.pc.confirmHostKey(id, com.mindtravel.reduction.runtime.api.pc.PcProfile(host, port, user), expected)

    @JavascriptInterface
    fun checkUpdate(): Unit = update.check(userInitiated = true)

    @JavascriptInterface
    fun installUpdate(): Unit = update.install()

    @JavascriptInterface
    fun updateState(): String = update.state()

    @JavascriptInterface
    fun updateVersion(): String = update.version()

    @JavascriptInterface
    fun vibrate(ms: Int): Unit = activity.runOnUiThread {
        val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (activity.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            activity.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        } ?: return@runOnUiThread
        vibrator.vibrate(VibrationEffect.createOneShot(ms.coerceIn(5, 100).toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
    }

    @JavascriptInterface
    fun requestBluetoothPermission(): Unit = activity.requestBluetoothPermission()

    @JavascriptInterface
    fun copyText(text: String): Unit = activity.runOnUiThread {
        val clipboard = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Reduction", text))
        android.widget.Toast.makeText(activity, "已复制", android.widget.Toast.LENGTH_SHORT).show()
    }

    @JavascriptInterface
    fun getAppInfo(): String = run {
        val current = settings.load()
        JSONObject().apply {
            put("version", BuildConfig.VERSION_NAME)
            put("android", Build.VERSION.RELEASE)
            put("sdk", Build.VERSION.SDK_INT)
            put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
            put("model", current.assistantModel)
            put("voice", current.voice)
            put("hasKey", current.apiKey.isNotBlank())
            put("pcHost", current.pcHost)
            put("pcPort", current.pcPort)
            put("pcUser", current.pcUser)
            put("cacheMb", core.speech.cacheSizeMb())
        }.toString()
    }

    @JavascriptInterface
    fun shareDiagnostics(): Unit = run {
        val current = settings.load()
        val info = buildString {
            appendLine("Reduction v${BuildConfig.VERSION_NAME}")
            appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Model: ${current.assistantModel}")
            appendLine("Voice: ${current.voice}")
            appendLine("Key set: ${current.apiKey.isNotBlank()}")
            appendLine("PC SSH: ${current.pcUser}@${current.pcHost}:${current.pcPort}")
            appendLine("TTS cache: %.1f MB".format(core.speech.cacheSizeMb()))
            appendLine("--- logs ---")
            append(Logs.dump())
            com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current?.let { log ->
                appendLine()
                appendLine("--- persistent diagnostics ---")
                append(log.status().toString())
            }
        }
        activity.runOnUiThread {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, info)
            }
            activity.startActivity(Intent.createChooser(intent, "分享诊断信息"))
        }
    }

    @JavascriptInterface
    fun setWakeWordEnabled(enabled: Boolean): Boolean = run {
        settings.update { it.copy(wakeWordEnabled = enabled) }
        if (!enabled) core.voice.cancel()
        activity.runOnUiThread { activity.setWakeWordEnabled(enabled, byUser = true) }
        true
    }

    fun onPause() {
        journal.action("voice.cancel.active")
        core.recording.cancelActiveRecording()
    }
}
