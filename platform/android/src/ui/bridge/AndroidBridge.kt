package com.mindtravel.reduction.platform.android.ui.bridge

import android.webkit.JavascriptInterface
import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.plugin.standard.tasks.MemoView
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore

class AndroidBridge(
    private val onTaskRead: (String,String,String) -> Unit,
    private val settings: SettingsBridge,
    private val voice: VoiceBridge,
    private val chat: ChatBridge,
    private val cards: CardBridge,
    private val pc: PcBridge,
    private val readPcLibraryState: () -> String,
    private val readPcLibraryStatus: () -> String,
    private val update: UpdateBridge,
    private val cardJobs: com.mindtravel.reduction.plugin.standard.cards.model.CardModelJobs,
    private val system: SystemBridge,
    private val memos: MemoStore,
    private val alarms: com.mindtravel.reduction.plugin.standard.tasks.MemoReminders,
    private val manageCapabilities: (String) -> String,
    private val manageMika: (String) -> String,
    private val journal: PersonalLog
) {
    @JavascriptInterface
    fun loadAppearance(): String = settings.loadAppearance()
    @JavascriptInterface
    fun setAppearance(key: String, value: String): Boolean = settings.setAppearance(key, value)

    @JavascriptInterface
    fun loadSettings(): String = settings.loadSettings()

    @JavascriptInterface
    fun resolveModelProfile(role: String, draft: String): String = settings.resolveModelProfile(role, draft)

    @JavascriptInterface
    fun capabilitySettings(raw: String): String = manageCapabilities(raw)

    @JavascriptInterface
    fun mikaPhoneSettings(raw: String): String = manageMika(raw)

    @JavascriptInterface
    fun saveSettings(json: String): String = settings.saveSettings(json)

    @JavascriptInterface
    fun modelSettingsConflict(raw: String): String = settings.modelSettingsConflict(raw)

    @JavascriptInterface
    fun loadHistory(): String = settings.loadHistory()

    @JavascriptInterface
    fun chatPageState(raw: String): Boolean = settings.chatPageState(raw)

    @JavascriptInterface
    fun acknowledgeChatRender(raw: String): Boolean = settings.acknowledgeChatRender(raw)

    @JavascriptInterface
    fun recordChatDraft(raw: String): Boolean = settings.recordChatDraft(raw)

    @JavascriptInterface
    fun clearHistory(): Boolean = settings.clearHistory()

    @JavascriptInterface
    fun requestMicPermission(): Unit = voice.requestMicPermission()

    @JavascriptInterface
    fun hasMicPermission(): Boolean = voice.hasMicPermission()

    @JavascriptInterface
    fun beginCapture(id: String): Unit = voice.beginCapture(id)

    @JavascriptInterface
    fun submitCapture(id: String): Unit = voice.submitCapture(id)

    @JavascriptInterface
    fun discardCapture(id: String): Unit = voice.discardCapture(id)

    @JavascriptInterface
    fun voiceState(): String = voice.voiceState()

    @JavascriptInterface
    fun voiceFinish(): Unit = voice.voiceFinish()

    @JavascriptInterface
    fun voiceCancel(): Unit = voice.voiceCancel()

    @JavascriptInterface
    fun speak(id: String, text: String): Unit = voice.speak(id, text)

    @JavascriptInterface
    fun previewVoice(id: String, apiKey: String, voiceName: String): Unit = voice.previewVoice(id, apiKey, voiceName)

    @JavascriptInterface
    fun stopSpeaking(): Unit = voice.stopSpeaking()

    @JavascriptInterface
    fun clearAudioCache(): String = voice.clearAudioCache()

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
    fun listCards(): String = cards.list()

    @JavascriptInterface
    fun importCard(source: String): String = com.mindtravel.reduction.plugin.standard.cards.format.CardDocument.from(source)

    @JavascriptInterface
    fun cardComponents(request: String): String = com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge.prepare(request)

    @JavascriptInterface
    fun cardSuggestions(name: String): String = cards.suggestions(name)
    @JavascriptInterface
    fun addCardSuggestion(name: String, json: String): String = cards.suggest(name,json)
    @JavascriptInterface
    fun resolveCardSuggestion(name: String, id: String): Boolean = cards.resolve(name,id)

    @JavascriptInterface
    fun readCard(name: String): String = cards.read(name)

    @JavascriptInterface
    fun readCardForPhone(name: String): String = cards.readForPhone(name)

    @JavascriptInterface
    fun downloadCardAsset(card: String, assetId: String): String = cards.downloadAsset(card, assetId)

    @JavascriptInterface
    fun canShareCard(name: String): Boolean = cards.canShare(name)

    @JavascriptInterface
    fun cardPurpose(name: String): String = cards.purpose(name)

    @JavascriptInterface
    fun startPdfTranslation(blocks: String): String = cardJobs.startTranslation(blocks)
    @JavascriptInterface
    fun cancelPdfTranslation(id: String): Unit = cardJobs.cancel(id)
    @JavascriptInterface
    fun startCardRewrite(input: String): String = cardJobs.startRewrite(input)
    @JavascriptInterface
    fun cancelCardRewrite(id: String): Unit = cardJobs.cancel(id)
    @JavascriptInterface
    fun exportCard(name: String, format: String): String = cards.export(name,format)

    @JavascriptInterface
    fun cardExportFormats(): String = CardExportRoutes.menu(CardExportRoutes.Host.ANDROID).toString()

    @JavascriptInterface
    fun cardWriteScope(): String = cards.cardWriteScope()

    @JavascriptInterface
    fun cardEditorSnapshot(cardId: String): String = cards.cardEditorSnapshot(cardId)

    @JavascriptInterface
    fun cardEditDiagnostic(raw: String): Boolean = com.mindtravel.reduction.plugin.standard.cards.recordCardEditDiagnostic(raw)

    @JavascriptInterface
    fun submitCardWrite(request: String): String = cards.submitCardWrite(request)

    @JavascriptInterface
    fun renameCard(request: String): String = cards.renameCard(request)

    @JavascriptInterface
    fun undoCard(request: String): String = cards.undoCard(request)

    @JavascriptInterface
    fun resolveCardLink(reference: String): String = cards.resolveCardLink(reference)

    @JavascriptInterface
    fun deleteCardFolder(request: String): String = cards.deleteCardFolder(request)

    @JavascriptInterface
    fun listTrashedCards(): String = cards.listTrashedCards()

    @JavascriptInterface
    fun attachCardFile(card: String, name: String, base64: String): Boolean = cards.attachText(card,name,base64)

    @JavascriptInterface
    fun stageCardAttachment(name: String, type: String, base64: String): String = cards.stageAttachment(name, type, base64)

    @JavascriptInterface
    fun releaseCardAttachment(id: String): Boolean = cards.releaseAttachment(id)

    @JavascriptInterface
    fun attachTextFile(card: String, name: String, base64: String): Boolean = cards.attachText(card,name,base64)

    /** The article template and stylesheet in use: {template, style, problem}. */
    @JavascriptInterface
    fun articleTemplate(): String = cards.articleTemplate()

    @JavascriptInterface
    fun projectPublicCard(source: String): String = cards.projectPublicCard(source)

    @JavascriptInterface
    fun publicCardCopy(request: String): String = cards.publicCardCopy(request)

    @JavascriptInterface
    fun publicCardPrivacy(selection: String): String = cards.publicCardPrivacy(selection)

    /** One page of a PDF kept in a card, as the page drew it: a JPEG in base64. */
    @JavascriptInterface
    fun saveCardPage(pdfId: String, page: Int, base64: String): Boolean = cards.savePage(pdfId, page, base64)

    /** How many pages of a PDF have been kept as pictures; 0 when it has not been drawn yet. */
    @JavascriptInterface
    fun cardPages(pdfId: String): Int = cards.pages(pdfId)

    /** The to-dos in the review card's three blocks, and how well the reminders can work. */
    @JavascriptInterface
    fun memoView(): String = runCatching {
        MemoView.json(memos, alarms.capabilities())
    }.getOrDefault("{}")

    /** Ticking a to-do off on the card: a finished one leaves the reminders and stays in the record. */
    @JavascriptInterface
    fun setMemoDone(id: Int, done: Boolean): Boolean = runCatching { memos.setDone(id, done) != null }.getOrDefault(false)

    /** The system page where exact alarms are allowed, for a user who wants them to the minute. */
    @JavascriptInterface
    fun askForExactAlarms(): Boolean = system.askForExactAlarms()

    /** The system page where the user may pick Reduction as the default assistant. */
    @JavascriptInterface
    fun openAssistantSettings(): Boolean = system.openAssistantSettings()

    /** The runtime permission for notifications. */
    @JavascriptInterface
    fun askForNotifications(): Boolean = system.askForNotifications()

    @JavascriptInterface
    fun floatingCard(): String = cards.floating()

    @JavascriptInterface
    fun floatCard(name: String): Boolean = cards.float(name)

    @JavascriptInterface
    fun submitVoice(id: String, text: String, pictures: String): Boolean = chat.submitVoice(id, text, pictures)

    @JavascriptInterface
    fun taskRead(id:String,operation:String,args:String):Unit = onTaskRead(id,operation,args)

    @JavascriptInterface
    fun submitText(text: String): Boolean = chat.submit(text)

    /** What was typed, with pictures: a JSON list of {name, mediaType, base64}. */
    @JavascriptInterface
    fun submitPictures(text: String, picturesJson: String): Boolean = chat.submit(text, picturesJson)

    /** Answer a saved message whose turn failed, through the normal reply path. */
    @JavascriptInterface
    fun retryMessage(messageId: String): Boolean = chat.retry(messageId)

    @JavascriptInterface
    fun pcConnect(): Unit = pc.connect()

    @JavascriptInterface
    fun pcConnected(): Boolean = pc.isConnected()

    @JavascriptInterface
    fun pcState(): String = pc.state()

    @JavascriptInterface
    fun pcConnectionStatus(): String = pc.status()

    @JavascriptInterface
    fun pcLibraryState(): String = readPcLibraryState()

    @JavascriptInterface
    fun pcLibraryStatus(): String = readPcLibraryStatus()

    @JavascriptInterface
    fun pcInfo(id: String): Unit = pc.info(id)

    @JavascriptInterface
    fun pcPublicKey(): String = pc.publicKey()

    @JavascriptInterface
    fun pcConfirmHostKey(id: String, host: String, port: Int, user: String, expected: String): Unit =
        pc.confirmHostKey(id, host, port, user, expected)

    @JavascriptInterface
    fun checkUpdate(): Unit = update.check()

    @JavascriptInterface
    fun installUpdate(): Unit = update.install()

    @JavascriptInterface
    fun updateState(): String = update.state()

    @JavascriptInterface
    fun updateVersion(): String = update.version()

    @JavascriptInterface
    fun vibrate(ms: Int): Unit = system.vibrate(ms)

    @JavascriptInterface
    fun requestBluetoothPermission(): Unit = system.requestBluetoothPermission()

    @JavascriptInterface
    fun copyText(text: String): Unit = system.copyText(text)

    @JavascriptInterface
    fun getAppInfo(): String = system.appInfo()

    @JavascriptInterface
    fun shareDiagnostics(): Unit = system.shareDiagnostics()

    @JavascriptInterface
    fun setWakeWordEnabled(enabled: Boolean): Boolean = system.setWakeWordEnabled(enabled)

    fun onPause() = system.onPause()
}
