package com.mindtravel.reduction.app.desktophost.http

import com.mindtravel.reduction.app.desktopcommon.host.DesktopRuntime
import com.mindtravel.reduction.app.desktophost.desktopDisplayVersion
import com.mindtravel.reduction.app.desktophost.host.DesktopSettings
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.CardFiles
import com.mindtravel.reduction.plugin.standard.cards.tools.CardExportResult



import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.standard.cards.format.CardExportRoutes
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.plugin.standard.cards.format.CardDocument
import com.mindtravel.reduction.plugin.standard.cards.attachFile
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.export.ArticleBuilder
import com.mindtravel.reduction.plugin.standard.tasks.MemoView
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.app.desktophost.host.activity.ActivityTarget
import com.mindtravel.reduction.plugin.standard.chat.conversation.Conversation
import com.mindtravel.reduction.plugin.standard.voice.SpeechController
import com.sun.net.httpserver.HttpExchange
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import com.mindtravel.reduction.logging.audit.VoiceTrace
import com.mindtravel.reduction.plugin.standard.settings.LibraryAppearance
import com.mindtravel.reduction.plugin.standard.cards.model.CardModelSessionFactory
import com.mindtravel.reduction.plugin.standard.cards.model.CardModelJobs
import com.mindtravel.reduction.plugin.standard.cards.model.reviewCardConflict
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.model.openModelSession

private class UnknownBridgeMethod : Exception()

/** Native page calls, their private audit trail and HTTP result/error mapping. */
internal class DesktopBridge(
    private val settings: DesktopSettings,
    private val toolPlugins: ToolPlugins,
    private val appearance: LibraryAppearance,
    private val conversation: Conversation,
    private val scope: CoroutineScope,
    private val cardFiles: CardFiles,
    private val cardJobs: CardModelJobs,
    private val routingGateway: ChatGateway,
    private val page: PageLink,
    private val cardSources: CardSources,
    private val activity: (Int) -> String,
    private val activityDetail: (ActivityTarget) -> String,
    private val personalLog: PersonalLog,
    private val cards: CardRepository,
    private val articles: ArticleBuilder,
    private val speech: SpeechController,
    private val nativeAudio: () -> Boolean,
    private val memos: MemoStore,
    private val saveSettings: (() -> String) -> String,
    private val modelSettingsConflict: (() -> String) -> String,
    private val resourceText: (String) -> String,
    private val captureTrace: (String) -> String? = { null }
) {
    private val cardSessions = CardModelSessionFactory { cfg ->
        routingGateway.openModelSession(ChatRequest(
            apiKey = cfg.assistantApi?.key.orEmpty(), model = cfg.assistantModel, messages = emptyList(), tools = emptyList(),
            modelPlugin = cfg.assistantProfile, apiBase = cfg.assistantApi?.baseUrl.orEmpty(),
            pluginOptions = cfg.assistantApi?.pluginOptions ?: ModelPluginOptions()))
    }

    fun handle(exchange: HttpExchange, body: ByteArray) {
        val path = exchange.requestURI.path
        val method = path.removePrefix("/bridge/")
        val args = try {
            bridgeArguments(body)
        } catch (_: Exception) {
            return replyJson(exchange, 400, """{"error":"invalid_arguments"}""")
        }
        val result = try {
            dispatchBridge(method, args)
        } catch (_: UnknownBridgeMethod) {
            return replyJson(exchange, 404, """{"error":"unknown_method"}""")
        } catch (e: Exception) {
            Logs.add("bridge $method failed: ${e.javaClass.simpleName}")
            return replyJson(exchange, 500, """{"error":"execution_failed"}""")
        }
        replyJson(exchange, 200, JSONObject().put("result", if (result == null || result === Unit) JSONObject.NULL else result).toString())
    }

    /** The calls the phone's page makes to its app, answered here. */
    private fun revealCardPath(path: String): Boolean {
        if (path.any { it.code < 32 } || path.startsWith("//") || path.startsWith("\\\\")) return false
        val local = DesktopRuntime.platform.paths.localPath(path)
        if (!local.isAbsolute || !local.exists()) return false
        val target = local.canonicalFile
        return runCatching {
            DesktopRuntime.platform.files.reveal(target)
            true
        }.getOrDefault(false)
    }

    private fun bridge(method: String, args: JSONArray): Any? = when (method) {
        "loadSettings" -> settings.loadForUi()
        "modelSettingsConflict" -> modelSettingsConflict { args.getString(0) }
        "resolveModelProfile" -> com.mindtravel.reduction.runtime.model.TaskModelRoles.preview(args.getString(0), args.getString(1))
        "saveSettings" -> saveSettings { args.getString(0) }
        "loadAppearance" -> appearance.export().toString()
        "setAppearance" -> appearance.set(args.getString(0), args.getString(1))
        "loadHistory" -> conversation.historyJson()
        "setPointerContext" -> { conversation.setPointerContext(args.getString(0)); null }
        "chatPageState" -> conversation.chatPageState(args.getString(0))
        "acknowledgeChatRender" -> conversation.acknowledgeChatRender(args.getString(0))
        "recordChatDraft" -> conversation.recordChatDraft(args.getString(0))
        "clearHistory" -> conversation.clear()
        "voiceStart" -> VoiceTrace.start(args.getString(0))
        "voiceRelease" -> VoiceTrace.mark(args.getString(0), "release")
        "voiceAsrFailed" -> VoiceTrace.mark(args.getString(0), "asrfailed")
        "submitVoice" -> { toolPlugins.localTurn(); conversation.submitVoice(args.getString(0), args.getString(1), args.getString(2), null, captureTrace(args.getString(0))) }
        "submitText" -> { toolPlugins.localTurn(); conversation.submit(args.getString(0)) }
        "submitPictures" -> { toolPlugins.localTurn(); conversation.submitWithPictures(args.getString(0), args.getString(1)) }
        "cardDraftSnapshot" -> cardFiles.draft(args)
        "startPdfTranslation" -> cardJobs.startTranslation(args.getString(0))
        "cancelPdfTranslation" -> { cardJobs.cancel(args.getString(0)); null }
        "startCardRewrite" -> cardJobs.startRewrite(args.getString(0))
        "cancelCardRewrite" -> { cardJobs.cancel(args.getString(0)); null }
        "reviewCardConflict" -> {
            val id = args.getString(0)
            val changes = args.getString(1)
            scope.launch(Dispatchers.IO) {
                val result = runCatching { reviewCardConflict(cardSessions, settings.load(), changes, com.mindtravel.reduction.plugin.skill.PromptPack) }
                page.onCardConflictReview(id,result.getOrDefault("AI 暂不可用，请直接对照原文。"))
            }
            Unit
        }
        "cardExportFormats" -> CardExportRoutes.menu(CardExportRoutes.Host.WINDOWS).toString()
        "exportCard" -> try {
            when (val result = cardFiles.exportFromDesktop(args.getString(0), args.getString(1),
                DesktopRuntime.platform.files::confirmPrivateJpg)) {
                CardExportResult.Cancelled -> "已取消导出，剪贴板未更改"
                CardExportResult.Private -> "整卡私密，仅支持确认后导出脱敏 JPG"
                is CardExportResult.Saved -> if (result.copied) "已复制到剪贴板：" + result.file.path
                    else "剪贴板写入失败，文件已导出到 " + result.file.path
            }
        } catch (failure: Exception) {
            Logs.add("card export failed: ${failure.javaClass.simpleName}")
            "导出未完成，请检查卡片内容和隐私设置后重试"
        }
        "revealCardPath" -> revealCardPath(args.getString(0))
        "cardSourceShortcuts" -> cardSources.shortcuts()
        "cardSourceFolders" -> cardSources.folders()
        "listCardSource" -> cardSources.list(args.getString(0), args.getString(1), settings.load())
        "showCardSource" -> revealCardPath(cardSources.resolve(args.getString(0), args.getString(1), settings.load()).path)
        "readCardSource" -> runCatching {
            cardSources.read(args.getString(0), args.getString(1), settings.load())
        }.getOrElse {
            JSONObject().put("error", it.message ?: "读取失败，未在页内打开").toString()
        }
        "saveCardSource" -> runCatching {
            cardSources.save(args.getString(0), args.getString(1), args.getString(2), args.getString(3), settings.load())
        }.getOrElse { CardSources.SaveResult.FAILED }.wire
        "canShareCard" -> !cards.privateForSharing(args.getString(0))
        "agentActivity" -> activity(5)
        "agentActivityHistory" -> activity(Int.MAX_VALUE)
        "agentActivityDetail" -> activityDetail(ActivityTarget.decode(args.getString(0)))
        // The author's private log: read back by exchange id. Nothing here leaves the machine.
        "personalLog" -> personalLog.entries(args.getString(0))
        "personalLogSessions" -> personalLog.sessions()
        "personalLogCurrent" -> personalLog.session()
        "personalLogLocation" -> personalLog.location()
        "inspectReductionPanel" -> {
            require(args.length() == 0)
            DesktopRuntime.platform.ui.inspectPanel(resourceText)
        }
        "listCards" -> cards.directoryJson()
        "importCard" -> CardDocument.from(args.getString(0))
        "cardComponents" -> com.mindtravel.reduction.plugin.standard.cards.format.CardComponentBridge.prepare(args.getString(0))
        "cardSuggestions" -> cards.suggestions.list(args.getString(0)).toString()
        "addCardSuggestion" -> cards.addSuggestion(args.getString(0),JSONObject(args.getString(1)))
        "resolveCardSuggestion" -> cards.resolveSuggestion(args.getString(0),args.getString(1))
        "readCard" -> cards.openDocument(args.getString(0))?.text.orEmpty()
        "cardPurpose" -> cards.purpose(args.getString(0))
        "cardWriteScope" -> cards.cardWriteScope()
        "cardEditorSnapshot" -> cards.cardEditorSnapshot(args.getString(0))
        "submitCardWrite" -> cards.submitCardWrite(args.getString(0)).also { result ->
            val receipt = JSONObject(result)
            if (receipt.optString("status") in setOf("saved", "saved-move-rejected")) {
                val request = JSONObject(args.getString(0))
                cardFiles.clearCommittedDraft(receipt.getString("cardId"), receipt.getString("revision"),
                    request.getString("content"))
            }
        }
        "undoCard" -> cards.undoCard(args.getString(0))
        "resolveCardLink" -> cards.resolveLink(args.getString(0))
        "deleteCardFolder" -> cards.deleteFolderRequest(args.getString(0))
        "listTrashedCards" -> cards.trashListJson()
        "attachCardFile", "attachTextFile" -> { cards.attachFile(args.getString(0),args.getString(1),Base64.getDecoder().decode(args.getString(2))); true }
        "stageCardAttachment" -> cards.stageAttachment(args.getString(0), args.getString(1), Base64.getDecoder().decode(args.getString(2)))
        "releaseCardAttachment" -> cards.releaseStagedAttachment(args.getString(0))
        "projectPublicCard" -> articles.publicSource(args.getString(0))
        "publicCardCopy" -> articles.publicClipboard(args.getString(0), cards::requireShareable)
        "articleTemplate" -> JSONObject().put("template", articles.template()).put("style", articles.style())
            .put("problem", articles.templateProblem() ?: JSONObject.NULL).toString()
        "saveCardPage" -> runCatching { cards.savePage(args.getString(0), args.getInt(1), Base64.getDecoder().decode(args.getString(2))) }.getOrDefault(false)
        "cardPages" -> cards.pages(args.getString(0)).size
        "speak" -> speech.speak(args.getString(0), args.getString(1))
        "previewVoice" -> speech.previewVoice(args.getString(0), args.getString(1), args.getString(2))
        "stopSpeaking" -> speech.stop(notify = true)
        "clearAudioCache" -> speech.clearCache()
        "getAppInfo" -> "Reduction 电脑端 · %s · 朗读缓存 %.1f MB".format(desktopDisplayVersion(), speech.cacheSizeMb())
        // Sound and microphone belong to this machine when it has them; the page asks before using its own.
        "nativeAudio" -> nativeAudio()
        "requestMicPermission" -> page.onMicPermission(true)
        // To-dos as the review card shows them. A computer has no alarms, so nothing here is degraded.
        "memoView" -> MemoView.json(memos, reminders = null)
        "setMemoDone" -> try {
            memos.setDone(args.getInt(0), args.getBoolean(1)) != null
        } catch (_: MemoStore.SaveFailed) {
            false
        }
        "pcState" -> "connected"
        "pcConnected" -> true
        "voiceState" -> """{"state":"IDLE"}"""
        "updateState" -> "idle"
        "updateVersion", "floatingCard", "pcPublicKey" -> ""
        "floatCard", "setWakeWordEnabled" -> false
        else -> throw UnknownBridgeMethod()
    }

    private fun dispatchBridge(method: String, args: JSONArray): Any? {
        if (method == "submitCardWrite" || method == "undoCard") {
            return personalLog.traceOperation("app.$method", ::cardWriteOutcome) { bridge(method, args) }
        }
        logBridge(method, args)
        return bridge(method, args)
    }

    private fun cardWriteOutcome(result: Any?): String =
        when ((result as? String)?.let { JSONObject(it).optString("status") }) {
            "created" -> "created"
            "saved" -> "saved"
            "saved-move-rejected" -> "saved-move-rejected"
            "moved" -> "moved"
            "deleted" -> "deleted"
            "restored" -> "restored"
            "version_conflict", "path_conflict", "operation_conflict" -> "conflict"
            "scope_changed", "not_found", "invalid" -> "rejected"
            "limit" -> "limit"
            else -> "unknown"
        }

    /**
     * What the page asked for, as one line in the private log. Only the name of the call and,
     * where it is not private, the thing it acted on: never settings, keys or command text.
     */
    private fun logBridge(method: String, args: JSONArray) {
        val id = when (method) {
            "voiceStart", "voiceRelease", "voiceAsrFailed" -> args.optString(0)
            else -> ""
        }
        if (id.isNotBlank()) personalLog.begin(id)
        if (method !in LOGGED_BRIDGE_CALLS) return
        val detail = when (method) {
            "floatCard", "readCard",
            "exportCard", "attachCardFile", "attachTextFile", "showCardSource", "listCardSource" -> args.optString(0)
            else -> ""
        }
        personalLog.action("app.$method", detail)
    }

    private companion object {
        /** Bridge calls that are the user's own actions, not a page reading what is already there. */
        val LOGGED_BRIDGE_CALLS = setOf(
            "saveSettings", "modelSettingsConflict", "clearHistory", "voiceStart", "voiceRelease", "voiceAsrFailed",
            "addCardSuggestion", "resolveCardSuggestion", "speak", "stopSpeaking",
            "attachCardFile", "attachTextFile", "stageCardAttachment",
            "saveCardPage", "exportCard", "floatCard", "setMemoDone", "reviewCardConflict",
            "checkUpdate", "installUpdate", "importCard", "showCardSource", "setWakeWordEnabled"
        )

    }
}
