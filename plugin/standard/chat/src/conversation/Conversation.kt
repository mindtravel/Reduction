package com.mindtravel.reduction.plugin.standard.chat.conversation

import com.mindtravel.reduction.plugin.standard.chat.diagnostics.ConversationDiagnostics
import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.logging.audit.VoiceTrace

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.workflow.ConversationDeliveryProtocol
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.loading.tool.ConversationCardAccess
import com.mindtravel.reduction.plugin.standard.chat.history.ChatUpload
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository.SaveResult
import com.mindtravel.reduction.plugin.standard.chat.history.WorkspaceDeliveryNaming
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository.VoiceSaveResult
import com.mindtravel.reduction.plugin.standard.chat.context.ContextBudget
import com.mindtravel.reduction.plugin.standard.chat.context.InlineImageBudget
import com.mindtravel.reduction.plugin.standard.chat.context.ContextLine
import com.mindtravel.reduction.plugin.standard.chat.context.PointerContext
import com.mindtravel.reduction.plugin.standard.chat.prompt.SystemPrompt
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * The conversation with the assistant: what has been said, and the one way to say
 * something more. It needs no screen — a turn spoken with the display off goes through
 * [submit] exactly as a typed one does. A UI, when there is one, is told of each new
 * exchange and can read the history.
 */
class Conversation(
    private val settingsRepository: SettingsGateway,
    private val history: HistoryRepository,
    private val cards: ConversationCardAccess,
    private val prompts: PromptCatalog,
    private val chat: ChatController,
    private val emitter: EventSink,
    /** Today's date as yyyy-MM-dd. */
    private val today: () -> String,
    /** Where the assistant is running, as it should describe itself. */
    private val place: String = "安卓手机",
    /** The author's private log. It never leaves this device and is not read by the assistant. */
    private val journal: PersonalLog? = null,
    private val summarizeDelivery: ((String, String, com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan?) -> String)? = null,
    private val diagnosticUiSubscribed: () -> Boolean = { true },
    private val diagnosticNotificationSource: () -> String? = { null }
) {
    private val lines = ArrayList<ContextLine>()
    private var livePointerContext: PointerContext? = null
    private val budget = ContextBudget()
    private var clearedAt = 0L
    private var previous: ContextBudget.Snapshot? = null
    private var generation = 0L
    private val activeOrigins = HashSet<String>()
    private var recovered = false
    private val workspaceDeliveryReceipts = HashSet<String>()
    private val speechFor = HashMap<String, String>()
    private val summaryFor = HashMap<String, String>()
    private val diagnostics = ConversationDiagnostics(history, diagnosticNotificationSource)
    private val diagnosticPages = mutableMapOf<String, Boolean>()

    /** Told whenever something was said here, by the user or the assistant, or the conversation was cleared. */
    @Volatile
    var onChange: () -> Unit = {}

    /** A waiting workspace notification may be retried when the current chat finishes. */
    @Volatile
    var onWorkspaceDeliveryReady: () -> Unit = {}

    /** Called once for a new result after it is available in the persisted conversation. */
    @Volatile
    var onWorkspaceDelivery: (String, String) -> Unit = { _, _ -> }

    private var historyWriter: HistoryRepository.Writer? = null

    init { ensureHistory() }

    private fun ensureHistory(): Boolean {
        if (historyWriter != null) return true
        historyWriter = try {
            history.load(::restore)
        } catch (e: Exception) {
            Logs.add("History unreadable: ${e.message}")
            return false
        }
        if (!history.finishJournalClear(journal)) Logs.add("Pending chat log cleanup will retry on the next clear or reopen")
        return true
    }

    private fun restore(saved: HistoryRepository.Snapshot) {
        val restoredContext = history.checkpoint.load(saved.clearedAt)
        val restoredLines = ArrayList<ContextLine>()
        val restoredReceipts = saved.workspaceDeliveryReceipts.toMutableSet()
        for (item in saved.entries) {
            val role = if (item.role == "user") Role.USER else Role.ASSISTANT
            val content = if (role == Role.ASSISTANT && !WorkspaceDeliveryNaming.isResultLine(item.id)) said(item.content) else item.content
            if (content.isBlank()) continue
            if (role == Role.ASSISTANT && WorkspaceDeliveryNaming.isResultLine(item.id)) restoredReceipts += item.id
            val files = item.attachments.takeIf { it.isNotEmpty() }?.let {
                history.attachmentManifest(DispatchOrigin(item.id,item.at,it))
            }
            val pointer = runCatching { PointerContext.parse(item.pointerContext) }.onFailure {
                Logs.add("Saved pointer context unreadable: ${it.message}")
            }.getOrNull()
            restoredLines += ContextLine(item.id, role, content, item.at, shown = item.shown,
                attachmentManifest = files, authoredText = item.authoredText, speech = item.speech,
                spoken = item.spoken, merged = item.merged, cards = item.cards, undos = item.undos, pointerContext = pointer,
                failed = item.failed)
        }
        lines.addAll(restoredLines)
        workspaceDeliveryReceipts.addAll(restoredReceipts)
        clearedAt = saved.clearedAt
        previous = restoredContext
    }

    /**
     * Says [raw] to the assistant and starts its reply. Returns false, having told the UI
     * why, when it cannot be sent.
     */
    @Synchronized
    fun submit(raw: String): Boolean = submit(raw, raw)

    /**
     * As [submit], for a message that does not come from the user's mouth, such as the
     * report of a finished worker: the assistant is given [raw], the screen shows [shown].
     */
    @Synchronized
    fun submit(raw: String, shown: String): Boolean = submit(raw, shown, emptyList())

    /**
     * As above, with pictures for the assistant to look at. Recent messages share the
     * [InlineImageBudget] for model input; the history keeps every original independently.
     */
    @Synchronized
    fun submit(raw: String, shown: String, images: List<ChatImage>, trace: String? = null): Boolean =
        submit(raw, shown, images, trace, null, emptyList())

    @Synchronized
    private fun submit(raw: String, shown: String, images: List<ChatImage>, trace: String?, deliveryId: String?, uploads: List<ChatUpload>, voice: HistoryRepository.VoiceSubmission? = null, skill: TurnSkill? = null,
                       submissionObservation: ConversationDiagnostics.Submission? = null): Boolean {
        val id = trace ?: UUID.randomUUID().toString()
        val lineId = deliveryId ?: UUID.randomUUID().toString()
        val settingsSnapshot = runCatching { settingsRepository.load() }
        val submittedDiagnostic = diagnostics.begin(lineId, id,
            if (voice != null) "voice_chat" else if (uploads.isNotEmpty() || images.isNotEmpty()) "attachment_chat" else "text_chat",
            raw, shown, { context -> JSONArray(uploads.map { context.blob(it.bytes, it.mime, it.name) } +
                images.filter { image -> uploads.none { it.name == image.name } }.map { image ->
                    context.blob(java.util.Base64.getDecoder().decode(image.base64), image.mediaType, image.name)
                }) }, diagnosticPages.values.any { it } && diagnosticUiSubscribed(), settingsSnapshot.getOrNull()?.autoSpeak == true)
        if (!ensureHistory()) {
            diagnostics.rejected(lineId, "history_read")
            journal?.action("chat.rejected", "history_read", id)
            emitter.onError("", "历史记录读取失败，请恢复访问后重试")
            return false
        }
        if (deliveryId != null) lines.find { it.id == deliveryId }?.let { saved ->
            if (voice != null) { diagnostics.rejected(lineId, "voice_identity_conflict"); return rejectVoice(VoiceSaveResult.CONFLICT, id) }
            val same = saved.role == Role.USER && saved.content == raw.trim() && (saved.shown ?: saved.content) == shown
            diagnostics.rejected(lineId, if (same) "already_saved" else "message_identity_conflict")
            submissionObservation?.finish("rejected", if (same) "input_already_saved" else "message_identity_conflict",
                JSONObject().put("messageId", lineId))
            return same
        }
        journal?.action("chat.submitted", "", id)
        val text = raw.trim()
        if (text.isEmpty()) {
            diagnostics.rejected(lineId, "empty")
            journal?.action("chat.rejected", "empty", id)
            return false
        }
        val settings = settingsSnapshot.getOrElse { error ->
            submittedDiagnostic?.failure("conversation.input.rejected", error, JSONObject().put("reason", "settings_read"))
            emitter.onError(id, "设置读取失败，请恢复访问后重试")
            return false
        }
        val configurationError = chat.configurationError(settings, text, assistantOnly = skill != null)
        if (configurationError != null) {
            diagnostics.rejected(lineId, "missing_model_configuration")
            journal?.action("chat.rejected", "missing_key", id)
            emitter.onError("", configurationError)
            return false
        }

        if (skill != null && !skill.authorized()) { diagnostics.rejected(lineId, "authorization_changed"); return false }
        val names = uploads.map { it.name }
        val authored = if (names.isEmpty()) null else ChatUpload.authoredText(shown, names)
        val line = ContextLine(lineId, Role.USER, text, System.currentTimeMillis(), images, if (shown != text) shown else null, authoredText = authored,
            pointerContext = livePointerContext)
        val inputEvents = diagnostics.prepared(lineId, "conversation.input.persisted",
            JSONObject().put("text", text).put("shown", shown).put("messageId", lineId)
                .put("attachments", JSONArray(uploads.mapNotNull { submittedDiagnostic?.blob(it.bytes, it.mime, it.name) })),
            occurredAt = line.at)
        lines += line
        if (voice == null) {
            if (!save(uploads, inputEvents)) {
                submittedDiagnostic?.event("conversation.input.rejected",JSONObject().put("reason","history_save"),"failed")
                lines.remove(line)
                journal?.action("chat.rejected", "history_save", id)
                return false
            }
        } else {
            val result = historyWriter?.saveVoice(historySnapshot(lines, uploads = uploads),voice,inputEvents) ?: VoiceSaveResult.FAILED
            if (result != VoiceSaveResult.SAVED) {
                diagnostics.rejected(lineId, "voice_" + result.name.lowercase())
                lines.remove(line)
                if (result == VoiceSaveResult.ALREADY_SAVED) {
                    submissionObservation?.finish("duplicate", "already_saved", JSONObject().put("receiptResult", result.name)
                        .put("messageId", voice.messageId).put("submissionSignature", voice.signature))
                    emitter.onUserMessageAccepted(voice.id, voice.messageId)
                    refreshVoiceHistory()
                    return true
                }
                if (result == VoiceSaveResult.CLEARED) refreshVoiceHistory()
                return rejectVoice(result,id)
            }
            dropOldImageBuffers()
            runCatching { onChange() }
            emitter.onUserMessageAccepted(voice.id, voice.messageId)
        }
        journal?.begin(id)
        journal?.message(id, "user", lineId, shown.trim().ifEmpty { text })
        if (configurationError != null) {
            emitter.onHistoryChanged()
            emitter.onError(id, "你的答复已保存。$configurationError，然后在对话中重试。")
            return true
        }
        return reply(id, settings, lines.toList(), shown.trim().ifEmpty { text }, skill = skill)
    }

    /** Records that this user message joined the turn already in progress instead of starting its own. */
    @Synchronized
    fun markMerged(messageId: String): Boolean {
        val index = lines.indexOfFirst { it.id == messageId && it.role == Role.USER }
        if (index < 0) return false
        if (lines[index].merged) return true
        lines[index] = lines[index].copy(merged = true)
        if (!save()) {
            lines[index] = lines[index].copy(merged = false)
            return false
        }
        val line = lines[index]
        runCatching { emitter.onMessageMerged(messageId, line.shown ?: line.content) }
        return true
    }

    @Synchronized
    private fun markFailed(messageId: String) {
        val index = lines.indexOfFirst { it.id == messageId && it.role == Role.USER }
        if (index < 0 || lines[index].failed || lines[index].merged) return
        lines[index] = lines[index].copy(failed = true)
        if (!save()) { lines[index] = lines[index].copy(failed = false); return }
        // The page draws the 「重试」 button from the saved flag.
        runCatching { emitter.onHistoryChanged() }
    }

    /**
     * The person asked to answer a saved message whose turn failed (the 「重试」 button). It runs
     * through the same reply path as a new message, with the conversation up to that message.
     */
    fun retry(messageId: String): Boolean {
        val settings = settingsRepository.load()
        synchronized(this) {
            if (!ensureHistory()) return false
            val index = lines.indexOfFirst { it.id == messageId && it.role == Role.USER }
            if (index < 0 || !lines[index].failed || lines[index].merged || messageId in activeOrigins) return false
            val line = lines[index]
            val id = UUID.randomUUID().toString()
            chat.configurationError(settings, line.content)?.let { emitter.onError(id, "$it，然后再点重试。"); return false }
            lines[index] = line.copy(failed = false)
            if (!save()) { lines[index] = line; return false }
            val started = reply(id, settings, lines.take(index + 1), (line.shown ?: line.content).trim().ifEmpty { line.content })
            if (!started) markFailed(messageId)
            return started
        }
    }

    /**
     * After a restart, saved user messages at the end of the conversation that have no reply, no
     * merge and no recorded failure were lost with the in-memory chat queue. A message the host
     * already holds is answered by the host itself; a recent one runs again; any other one is
     * marked failed and the person is told to send it again. Runs once per process.
     */
    fun recoverUnanswered(now: Long = System.currentTimeMillis()): Int {
        val settings = settingsRepository.load()
        val pending = synchronized(this) {
            if (recovered || !ensureHistory()) return 0
            recovered = true
            val lastReply = lines.indexOfLast { it.role == Role.ASSISTANT }
            lines.drop(lastReply + 1).filter { it.role == Role.USER && !it.merged && !it.failed && it.id !in activeOrigins }
        }
        var resumed = 0
        for (line in pending) {
            val origin = runCatching { history.dispatchOrigin(line.id, line.at) }.getOrNull()
            if (origin != null && chat.holds(settings, origin) == true) continue
            val started = origin != null && now - line.at <= RECOVERY_WINDOW_MS &&
                chat.configurationError(settings, line.content) == null && synchronized(this) {
                    val index = lines.indexOfFirst { it.id == line.id }
                    index >= 0 && reply(UUID.randomUUID().toString(), settings, lines.take(index + 1),
                        (line.shown ?: line.content).trim().ifEmpty { line.content })
                }
            if (started) { resumed++; continue }
            markFailed(line.id)
            acceptStandingReply("restart-unhandled:" + line.id, RESTART_UNHANDLED, RESTART_UNHANDLED, now)
        }
        return resumed
    }

    /** The page reports what the pointer is over; every submission attaches this one snapshot. */
    @Synchronized
    fun setPointerContext(raw: String) {
        livePointerContext = try {
            val parsed = PointerContext.parse(raw)
            if (parsed == null) null
            else if (parsed.block == null) parsed
            else parsed.copy(ref = cards.pointerRef(parsed.cardId, parsed.block))
        } catch (error: Exception) {
            Logs.add("Pointer context rejected: ${error.message}")
            null
        }
    }

    /** Includes accepted submissions, queued requests and replies still being spoken. */
    @Synchronized
    fun isBusy(): Boolean = activeOrigins.isNotEmpty() || chat.isBusy()

    /** Publish the saved visual summary. Playback and history have distinct identities. */
    @Volatile var onReplyPreview: (playbackId: String, summary: String, detailId: String?, cards: List<CardLinks.Link>, undos: List<CardLinks.Undo>) -> Unit =
        { _, _, _, _, _ -> }

    private fun preview(line: ContextLine, playbackId: String = line.id) {
        val summary = line.speech?.takeIf(String::isNotBlank) ?: line.content
        val detailId = line.id.takeIf { line.content.isNotEmpty() && line.content != summary }
        runCatching { onReplyPreview(playbackId, summary, detailId, line.cards, line.undos) }
    }

    private fun reply(id: String, settings: AppSettings, entries: List<ContextLine>, shown: String, skill: TurnSkill? = null): Boolean {
        val turn = generation
        val saved = entries.last()
        val origin = try { history.dispatchOrigin(saved.id,saved.at) } catch (error: Exception) {
            diagnostics.rejected(saved.id, "message_changed")
            runCatching { reloadPersonalMessages() }
            emitter.onError(id, "消息或附件已变化，请重新发送")
            return false
        }
        val input = saved.copy(attachmentManifest = origin.attachments.takeIf { it.isNotEmpty() }?.let { history.attachmentManifest(origin) })
        val index = lines.indexOfFirst { it.id == input.id }
        if (index >= 0) lines[index] = input
        val authorized = skill?.authorized ?: ({ true })
        activeOrigins += input.id
        var skillReplyReported = false
        val cardScope = cards.cardWriteScope()
        val cardReads = cards.readTools(checkAccess = {
            check(authorized()) { "原工作区或手机授权已变化，已停止读取卡片" }
            check(cards.cardWriteScope() == cardScope) { "卡库已切换，请重新查询卡片" }
        })
        return chat.send(id, settings, input.content, origin, images=input.images, attachmentManifest=input.attachmentManifest,
            diagnosticContext = diagnostics.context(input.id, id),
            visibleUserText=shown,
            authorized = authorized,
            assistantOnly = skill != null,
            cardReadTools = cardReads,
            consultPrompt = { prompts.resource("workflow/consult").body },
            prepare = { tools, checkActive ->
                val (reference, context) = synchronized(this) {
                    val index = lines.indexOfFirst { it.id == input.id }
                    check(index >= 0) { "该消息已从同步对话中移除" }
                    check(history.dispatchOrigin(input.id,input.at) == origin) { "消息附件已变化，请重新发送" }
                    previous to (lines.take(index) + input)
                }
                val api = settings.assistantApi
                val profile = ModelPlugins.profile(settings.assistantProfile)
                val cachePriced = profile?.provider?.promptCache == true &&
                    api?.baseUrl?.trimEnd('/') in profile.provider.officialBaseUrls
                val assembly = SystemPrompt.assemble(prompts, settings, today(), place)
                val base = assembly.text
                val system = if (skill == null) base else base + "\n\n" + skill.instructions
                fun sources(messages: List<ChatMessage>, window: String): JSONArray {
                    val selected = context.takeLast(messages.size - 1)
                    val refs = JSONArray()
                    refs.put(com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.source(0, messages.first(),
                        "assistant_prompt_assembly", "assistant/system").put("components", JSONArray(assembly.sources.map { resource ->
                            JSONObject().put("sourceId", resource.id).put("revision", resource.sha256).put("sourceText", resource.source)
                        })).put("skill", skill?.let { JSONObject().put("sourceId", "turn-skill/$id")
                            .put("revision", com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(it.instructions))
                            .put("sourceText", it.instructions) } ?: JSONObject.NULL))
                    selected.forEachIndexed { index, line ->
                        refs.put(com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.source(index + 1, messages[index + 1],
                            "conversation_message", line.id).put("originalAt", line.at)
                            .put("truncation", JSONObject().put("policy", window)
                                .put("omittedEarlierMessages", context.size - selected.size)
                                .put("omittedImages", line.images.size - messages[index + 1].images.size)))
                    }
                    return refs
                }
                if (cachePriced) {
                    val choice = budget.choose(
                        reference, system, context, settings.assistantModel, api?.key.orEmpty(), tools, checkActive
                    )
                    PreparedChat(choice.messages, choice.snapshot, sources(choice.messages, if (choice.usedRecent) "recent_context_budget" else "growing_context_budget"))
                } else {
                    val messages = recentMessages(system, context)
                    PreparedChat(messages, diagnosticSources = sources(messages, "recent_message_window"))
                }
            },
            onAccepted = { checkpoint -> checkpoint?.let { accept(turn, it) } },
            onStarted = { emitter.onReplyBegin(id, shown, input.id) },
            onFinished = {
                synchronized(this) {
                    activeOrigins.remove(input.id)
                    speechFor.remove(id)
                    summaryFor.remove(id)
                }
                if (skill != null && !skillReplyReported) skill.onReplyStored(null)
                runCatching { onWorkspaceDeliveryReady() }
            },
            beforeToolExecution = {
                synchronized(this) {
                    turn == generation
                }
            },
            record = { stage, detail ->
                journal?.action(stage, detail, id)
                // A failed or user-interrupted turn is final: a restart must not run it again. A
                // cancellation by shutdown keeps the generation, so that message is recovered.
                if (stage == "chat.failed" || stage == "chat.cancelled" && turn != generation) markFailed(input.id)
            },
            onJoined = { if (turn == generation) markMerged(input.id) },
            onCompleted = { reply, cards, undos ->
                val (summary, spoken) = synchronized(this) { summaryFor[id] to speechFor[id] }
                val stored = remember(turn, input.id, id, reply, summary ?: reply, spoken ?: summary ?: reply,
                    skill != null, cards, undos)
                skillReplyReported = true
                skill?.onReplyStored?.invoke(if (stored) reply else null)
                stored
            },
            onSpeech = { replyId, summary, spoken ->
                synchronized(this) {
                    summaryFor[replyId] = summary
                    speechFor[replyId] = spoken
                }
            }
        )
    }

    /** The window used by models that do not price a DeepSeek cache. */
    private fun recentMessages(system: String, entries: List<ContextLine>): List<ChatMessage> {
        val shown = entries.takeLast(CONTEXT_LINES)
        return InlineImageBudget.messages(listOf(ChatMessage(Role.SYSTEM, system)) + shown.map { line ->
            ChatMessage(line.role, line.modelContent, images = line.images)
        })
    }

    /**
     * What the user typed together with pictures picked, photographed or pasted. [picturesJson]
     * is a list of {name, mediaType, base64}. The words kept say that pictures came along.
     */
    fun submitVoice(id: String, text: String, pictures: String): Boolean = submitVoice(id,text,pictures,null,null)

    fun submitVoice(id: String, text: String, pictures: String, skill: TurnSkill?): Boolean = submitVoice(id,text,pictures,skill,null)

    @Synchronized fun submitVoice(id: String, text: String, pictures: String, skill: TurnSkill?, voiceTraceId: String?): Boolean {
        val originId = runCatching { HistoryRepository.VoiceSubmission(id, "0".repeat(64)).messageId }
            .getOrElse { "submission-" + UUID.randomUUID() }
        val validation = diagnostics.submission(originId, id, "voice", text, pictures,
            diagnosticPages.values.any { it } && diagnosticUiSubscribed(),
            runCatching { settingsRepository.load().autoSpeak }.getOrDefault(false), id,
            voiceTraceId?.takeIf(String::isNotBlank)?.let { ConversationDiagnostics.VoiceLink(id, it) })
        val allowed = try { skill?.authorized?.invoke() != false }
            catch (error: Exception) { validation.finish("rejected", "authorization_check_failed", error = error); throw error }
        if (!allowed) { validation.finish("rejected", "authorization_changed"); return false }
        val files = parseUploads(pictures,id,validation) ?: return false
        val submission = try { HistoryRepository.VoiceSubmission(id,ChatUpload.voiceSignature(text,files)) }
            catch (error: Exception) { validation.finish("rejected", "voice_identity_invalid", error = error); emitter.onError(id,"语音提交标识或附件内容无效"); return false }
        if (!ensureHistory()) { validation.finish("rejected", "history_read"); emitter.onError(id,"历史记录读取失败，请重试"); return false }
        val previous = try { history.voiceStatus(submission) }
            catch (error: Exception) { validation.finish("rejected", "voice_receipt_read", error = error); return rejectVoice(VoiceSaveResult.FAILED,id) }
        if (previous == VoiceSaveResult.ALREADY_SAVED) {
            validation.finish("duplicate", "already_saved", JSONObject().put("receiptResult", previous.name)
                .put("messageId", submission.messageId).put("submissionSignature", submission.signature))
            emitter.onUserMessageAccepted(id, submission.messageId)
            refreshVoiceHistory()
            return true
        }
        if (previous != null) {
            validation.finish("rejected", "voice_" + previous.name.lowercase(), JSONObject().put("receiptResult", previous.name)
                .put("messageId", submission.messageId).put("submissionSignature", submission.signature))
            return rejectVoice(previous,id)
        }
        return submitUploads(text,files,id,submission,skill,validation)
    }

    private fun refreshVoiceHistory() {
        runCatching { reloadPersonalMessages() }.onFailure { Logs.add("Voice receipt is committed; transcript refresh failed: ${it.javaClass.simpleName}") }
    }

    private fun rejectVoice(result: VoiceSaveResult, id: String): Boolean {
        VoiceTrace.mark(id,"submitfailed")
        val message = when(result) {
            VoiceSaveResult.CONFLICT -> "这次语音提交的内容已变化，请重新发送"
            VoiceSaveResult.CLEARED -> "这次语音对应的对话已清空，请重新录音"
            else -> "保存对话失败，请重试"
        }
        emitter.onError(id,message)
        return false
    }

    private fun parseUploads(payload: String, trace: String?, diagnostic: ConversationDiagnostics.Submission): List<ChatUpload>? = try {
        ChatUpload.parse(payload).also(diagnostic::parsed)
    } catch (error: Exception) {
        diagnostic.finish("rejected", "attachment_invalid", error = error)
        journal?.action("chat.rejected", "attachment_invalid", trace ?: UUID.randomUUID().toString())
        emitter.onError(trace.orEmpty(), "附件无效：" + (error.message ?: "请重新选择文件"))
        null
    }

    @Synchronized
    fun submitWithPictures(raw: String, picturesJson: String, trace: String? = null): Boolean {
        val turnId = trace ?: UUID.randomUUID().toString()
        val validation = diagnostics.submission(UUID.randomUUID().toString(), turnId, "pictures", raw, picturesJson,
            diagnosticPages.values.any { it } && diagnosticUiSubscribed(),
            runCatching { settingsRepository.load().autoSpeak }.getOrDefault(false))
        val files = parseUploads(picturesJson,trace,validation) ?: return false
        return submitUploads(raw,files,turnId,null,diagnostic = validation)
    }

    private fun submitUploads(raw: String, files: List<ChatUpload>, trace: String?, voice: HistoryRepository.VoiceSubmission?, skill: TurnSkill? = null,
                              diagnostic: ConversationDiagnostics.Submission): Boolean {
        fun submitObserved(action: () -> Boolean): Boolean = try {
            action().also { accepted -> diagnostic.finish(if (accepted) "accepted" else "rejected",
                if (accepted) "input_accepted" else "input_rejected", JSONObject().put("messageId", diagnostic.originId)) }
        } catch (error: Exception) { diagnostic.finish("rejected", "input_exception", error = error); throw error }
        if (files.isEmpty()) return submitObserved { submit(raw, raw, emptyList(), trace,voice?.messageId ?: diagnostic.originId,emptyList(),voice,
            submissionObservation = diagnostic) }
        val images = files.mapNotNull { it.image }
        val text = raw.trim().ifEmpty { if (images.size == files.size) "请看图。" else "请阅读附件。" }
        val shown = listOf(raw.trim(), ChatUpload.labels(files.map { it.name })).filter(String::isNotEmpty).joinToString("\n")
        val ids = try {
            files.filter { it.image != null }.map { upload ->
                val kind = if (upload.mime == "image/jpeg") "jpg" else upload.mime.substringAfter('/')
                requireNotNull(cards.saveMedia(upload.bytes, kind)) { "无法保存图片" }
            }
        } catch (error: Exception) {
            diagnostic.finish("rejected", "attachment_save", error = error)
            journal?.action("chat.rejected", "attachment_save", trace ?: UUID.randomUUID().toString())
            emitter.onError(trace.orEmpty(), "图片附件保存失败，请重新发送。")
            return false
        }
        val content = if (ids.isEmpty()) text else "$text\n［随这条消息发来 ${ids.size} 张图片，按顺序的附件编号：" + ids.joinToString("、") + "］"
        return submitObserved { submit(content, shown, images, trace, voice?.messageId ?: diagnostic.originId, files, voice, skill, diagnostic) }
    }

    /** The recent transcript used by this device's UI. */
    @Synchronized
    fun historyJson(): String {
        check(ensureHistory()) { "历史记录读取失败" }
        return history.addAttachmentInfo(encodeTranscript(lines.takeLast(KEPT_LINES))).toString()
    }

    fun original(messageId: String, attachmentId: String) = history.original(messageId, attachmentId)

    fun diagnosticContext(originMessageId: String) = diagnostics.context(originMessageId)
    fun diagnosticContextForMessage(messageId: String): com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? {
        val refs = history.diagnosticMessageRefs(messageId) ?: return null
        val origin = refs.optString("originMessageId").takeIf(String::isNotBlank) ?: return null
        return diagnostics.context(origin)?.child("conversation.saved_reply", refs)
    }
    fun diagnosticEvidence(request: JSONObject) = history.diagnosticEvidence(request)

    @Synchronized fun chatPageState(raw: String): Boolean = runCatching {
        require(raw.length <= 4096)
        val value = JSONObject(raw)
        val pageId = value.getString("pageInstanceId")
        require(pageId.matches(PAGE_ID))
        require(value.get("visible") is Boolean)
        require(value.get("subscribed") is Boolean)
        if (value.getBoolean("visible") && value.getBoolean("subscribed")) diagnosticPages[pageId] = true else diagnosticPages.remove(pageId)
        true
    }.getOrDefault(false)

    /** A page must acknowledge the exact persisted message revision it actually rendered. */
    @Synchronized fun acknowledgeChatRender(raw: String): Boolean = runCatching {
        require(raw.length <= 4096)
        val value = JSONObject(raw)
        val pageId = value.getString("pageInstanceId")
        if (diagnosticPages[pageId] != true) return@runCatching false
        val messageId = value.getString("messageId")
        val line = lines.asReversed().firstOrNull { it.id == messageId } ?: return@runCatching false
        val refs = history.diagnosticMessageRefs(messageId) ?: return@runCatching false
        if (refs.optString("conversationId").isBlank() || refs.optString("originMessageId").isBlank()) return@runCatching false
        for (key in listOf("conversationId", "originMessageId"))
            if (refs.getString(key) != value.getString(key)) return@runCatching false
        val contentDigest = com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(line.shown ?: line.content)
        if (contentDigest != value.getString("contentDigest")) return@runCatching false
        val eventId = UUID.nameUUIDFromBytes(
            "conversation.rendered/$pageId/$messageId/$contentDigest".toByteArray(Charsets.UTF_8)).toString()
        diagnostics.rendered(refs.getString("originMessageId"), JSONObject().put("conversationId", refs.getString("conversationId"))
            .put("originMessageId", refs.getString("originMessageId")), JSONObject().put("messageId", messageId)
            .put("contentDigest", contentDigest).put("pageInstanceId", pageId)
            .put("observation", "foreground_dom_committed"), eventId)
    }.getOrDefault(false)

    @Synchronized fun recordChatDraft(raw: String): Boolean = runCatching {
        require(raw.length <= 8192)
        val value = JSONObject(raw)
        val allowed = setOf("event", "eventId", "atUtc", "pageInstanceId", "observerPageInstanceId", "draftId",
            "revision", "source", "sha256", "length", "persisted", "operation", "reason", "digestScope", "conversationId")
        require(value.keys().asSequence().all { it in allowed }) { "Draft diagnostics accept metadata only" }
        val page = value.getString("pageInstanceId")
        require(page.matches(PAGE_ID))
        val observer = value.getString("observerPageInstanceId")
        if (diagnosticPages[observer] != true) return@runCatching false
        val eventId = value.getString("eventId")
        require(eventId.matches(EVENT_ID))
        val atUtc = value.getString("atUtc")
        java.time.Instant.parse(atUtc)
        val action = value.getString("event")
        require(action in setOf("saved", "restored", "failed"))
        require(value.get("persisted") is Boolean)
        require(value.getString("sha256").matches(SHA256_HEX))
        require(value.get("length") is Number && value.getLong("length") >= 0 && value.getDouble("length") == value.getLong("length").toDouble())
        val identity = JSONArray().apply {
            for (key in listOf("eventId", "atUtc", "pageInstanceId", "draftId", "revision", "event", "source", "sha256", "length", "persisted", "operation", "reason", "digestScope"))
                put(value.opt(key) ?: JSONObject.NULL)
        }
        val fingerprint = com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(identity.toString())
        history.diagnosticObservationStatus(eventId, fingerprint)?.let { return@runCatching it }
        val log = history.diagnosticLog() ?: return@runCatching false
        val context = log.span("draft-" + eventId, "browser.draft", JSONObject()
            .putOpt("conversationId", value.optString("conversationId").takeIf(String::isNotBlank))
            .put("conversationOriginKnown", value.optString("conversationId").isNotBlank()).put("draftId", value.getString("draftId"))
            .put("pageInstanceId", page).put("browserEventFingerprint", fingerprint),
            spanId = UUID.nameUUIDFromBytes(("draft-span/" + eventId).toByteArray(Charsets.UTF_8)).toString())
        val start = context.prepare("trace.started", JSONObject().put("profile", "draft").put("profileVersion", 2)
            .put("conditions", JSONObject().put("uiSubscribed", false).put("remoteExpected", false)),
            eventId = UUID.nameUUIDFromBytes(("draft-start/" + eventId).toByteArray(Charsets.UTF_8)).toString(), occurredAtUtc = atUtc)
        val data = JSONObject(value.toString()).put("observationScope", "browser.localStorage")
        data.remove("observerPageInstanceId")
        val succeeded = action != "failed" && value.getBoolean("persisted")
        if (!succeeded) data.put("operation", value.optString("operation", if (action == "restored") "restore" else "save"))
            .put("reason", value.optString("reason", "browser_storage_not_confirmed"))
        val event = context.prepare(if (succeeded) "draft.$action" else "draft.failed", data, if (succeeded) "ok" else "failed",
            eventId = eventId, occurredAtUtc = atUtc)
        val end = context.prepare("trace.finished", JSONObject().put("result", if (succeeded) "recorded" else "failed"),
            eventId = UUID.nameUUIDFromBytes(("draft-end/" + eventId).toByteArray(Charsets.UTF_8)).toString(), occurredAtUtc = atUtc)
        history.recordDraftObservations(listOf(start,event,end))
    }.getOrDefault(false)

    /** Commit the user's stop before acknowledging it. */
    @Synchronized
    fun interrupt(): Boolean {
        generation++
        chat.cancel()
        return true
    }

    /** The line a standing reply with this delivery id is (or will be) saved under. */
    @Synchronized fun standingReplyLineId(deliveryId: String): String =
        existingDeliveryLineId(deliveryId) ?: WORKSPACE_RESULT_PREFIX + deliveryId

    @Synchronized fun displayedWorkspaceResult(deliveryId: String): String? =
        lines.find { WorkspaceDeliveryNaming.matches(deliveryId, it.id) && it.role == Role.ASSISTANT }?.content

    private fun hasDeliveryReceipt(deliveryId: String) =
        workspaceDeliveryReceipts.any { WorkspaceDeliveryNaming.matches(deliveryId, it) }

    private fun existingDeliveryLineId(deliveryId: String): String? =
        workspaceDeliveryReceipts.firstOrNull { WorkspaceDeliveryNaming.matches(deliveryId, it) }

    internal fun deliverWorkspaceReply(event: JSONObject): Boolean {
        val id = event.getString("id")
        val originId = event.getString("originMessageId")
        val at = event.getLong("originAt")
        val raw = event.getString("summary")
        val question = event.optString("question")
        val mirrored = event.optBoolean("mirrored")
        val targetSource = event.optString("targetSource").takeIf(String::isNotBlank)
        val recipientSource = event.optString("recipientSource").takeIf(String::isNotBlank)
        val deliveryLibrary = if (event.optString("protocol") == ConversationDeliveryProtocol.PROTOCOL)
            event.getString("libraryId").also { require(it.isNotBlank()) } else null
        val diagnostic = diagnostics.context(originId)?.child("notification",
            JSONObject().put("originAt", at).put("deliveryId", id)
                .putOpt("targetSource", targetSource).putOpt("recipientSource", recipientSource).putOpt("source", recipientSource)
                .put("ticket", event.optString("ticket")).put("revision", event.optString("revision")))
        diagnostic?.event("notification.received", event)
        val links = event.optJSONArray("cardLinks")?.let { CardLinks.linksFromJson(it) }.orEmpty()
        val undos = event.optJSONArray("cardUndos")?.let { CardLinks.undosFromJson(it) }.orEmpty()
        if (mirrored && event.has("displayed")) {
            return acceptWorkspaceDelivery(id, originId, at, event.getString("displayed"), announce = false, targetSource = targetSource, recipientSource = recipientSource,
                expectedLibraryId = deliveryLibrary, cards = links, undos = undos)
        }
        val request = synchronized(this) {
            if (!ensureHistory()) return false
            if (at <= clearedAt || hasDeliveryReceipt(id))
                return acceptWorkspaceDelivery(id, originId, at, raw, question, targetSource = targetSource, recipientSource = recipientSource,
                    expectedLibraryId = deliveryLibrary, cards = links, undos = undos)
            if (activeOrigins.isNotEmpty()) return false
            lines.find { it.id == originId && it.at == at }?.let { it.shown ?: it.content }.orEmpty()
        }
        event.optJSONObject("fullReport")?.let { attachment ->
            require(deliveryLibrary != null && !mirrored && event.getString("kind") == "reply" &&
                targetSource == "desktop" && recipientSource == "desktop" && question.isBlank())
            val reference = com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef.fromJson(attachment.getJSONObject("reference"))
            val parts = reference.resource.split('/')
            require(reference.harnessId == "superagent" && reference.workspace.id == event.getString("workspaceId") &&
                reference.workspace.bindingId == event.getString("workspaceBinding") && parts.size == 4 &&
                parts[0] == "ticket" && parts[1] == event.getString("ticket") && parts[2] == "report" && parts[3].isNotBlank())
            val text = attachment.getString("text")
            require(com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.digest(text) == attachment.getString("sha256"))
            return acceptWorkspaceDelivery(id, originId, at, text, targetSource = targetSource, recipientSource = recipientSource,
                expectedLibraryId = deliveryLibrary, reportCaption = attachment.getString("caption"), cards = links, undos = undos)
        }
        val reply = raw.trim()
        val prepared = if(deliveryLibrary!=null && event.optString("kind")=="reply")
            event.optString("assistantSummary").takeIf(String::isNotBlank) else null
        val summary = prepared ?: if (mirrored || reply.isEmpty() || event.optString("kind") != "delivery") reply else try {
            summarizeDelivery?.invoke(request, reply, diagnostic) ?: reply
        } catch (ex: java.util.concurrent.CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Logs.add("助手总结暂不可用，已使用工作区摘要")
            reply
        }
        val report = event.optString("reportHref").takeIf { href ->
            WorkspaceDeliveryNaming.isReportHref(href) && href.none { it.isWhitespace() || it == '(' || it == ')' }
        }?.let { "[查看完整结果]($it)" }.orEmpty()
        return acceptWorkspaceDelivery(id, originId, at,
            (sequenceOf(summary) + sequenceOf(report)).filter(String::isNotBlank).joinToString("\n\n"), question, announce = !mirrored,
            targetSource = targetSource, recipientSource = recipientSource, expectedLibraryId = deliveryLibrary, cards = links, undos = undos)
    }

    /** Persists one assistant reply to an existing question before the host acknowledges delivery. */
    @Synchronized
    fun acceptWorkspaceDelivery(deliveryId: String, originMessageId: String, originAt: Long, summary: String,
                            question: String = "", announce: Boolean = true, targetSource: String? = null, recipientSource: String? = null,
                            expectedLibraryId: String? = null, reportCaption: String? = null,
                            cards: List<CardLinks.Link> = emptyList(), undos: List<CardLinks.Undo> = emptyList()): Boolean {
        if (!ensureHistory()) return false
        val identity = JSONObject().put("deliveryId",deliveryId).put("originAt",originAt)
            .putOpt("targetSource",targetSource).putOpt("recipientSource",recipientSource).putOpt("source",recipientSource)
        if (originAt <= clearedAt) {
            val context = diagnostics.context(originMessageId)?.child("notification.clear", identity)
            return history.recordClearedNotification(deliveryId,originMessageId,originAt,targetSource,recipientSource,expectedLibraryId) { cutoff ->
                listOfNotNull(context?.prepare("notification.closed", JSONObject().put("reason","cleared")
                    .put("originAt",originAt).put("clearedAt",cutoff).put("deliveryId",deliveryId), "ok"))
            }
        }
        if (activeOrigins.isNotEmpty()) return false
        val lineId = existingDeliveryLineId(deliveryId) ?: WORKSPACE_RESULT_PREFIX + deliveryId
        val delivery = HistoryRepository.DeliveryIdentity(deliveryId, originMessageId, originAt, targetSource, recipientSource, expectedLibraryId)
        if (lineId in workspaceDeliveryReceipts) {
            if (historyWriter?.save(historySnapshot(lines).copy(delivery = delivery), false) != SaveResult.SAVED) return false
            runCatching { emitter.onHistoryChanged() }
            return true
        }
        val origin = lines.indexOfFirst { it.id == originMessageId && it.at == originAt && it.role == Role.USER }
        // Card links are saved facts on the record and rendered below the reply, never appended to its words.
        val spoken = reportCaption?.takeIf(String::isNotBlank)
        val rawContent = if (reportCaption != null) summary else listOf(summary, question)
            .filter(String::isNotBlank).distinct().joinToString("\n\n")
        val allowed = cards.mapTo(HashSet()) { it.href }::contains
        val content = CardLinkMarkdown.retainTargets(rawContent, allowed)
        if (content.isBlank()) return false
        // Normal history retention does not cancel ongoing work. Append if the question aged out.
        var next = if (origin >= maxOf(0, lines.size + 1 - KEPT_LINES)) origin + 1 else lines.size
        while (next < lines.size && lines[next].role == Role.ASSISTANT) next++
        val previousAt = lines.getOrNull(next - 1)?.at ?: originAt
        val at = lines.getOrNull(next)?.let { maxOf(previousAt, it.at - 1) } ?: maxOf(previousAt, System.currentTimeMillis())
        val uniqueUndos = CardLinks.distinctUndos(undos)
        val updated = lines.toMutableList().apply { add(next, ContextLine(lineId, Role.ASSISTANT, content, at, speech = spoken, spoken = spoken, cards = cards, undos = uniqueUndos)) }
        val deliveryEvents = diagnostics.prepared(originMessageId, "conversation.delivery.persisted",
            JSONObject().put("messageId", lineId).put("content", content).put("at", at),
            identity)
        if (historyWriter?.save(historySnapshot(updated, receipts = workspaceDeliveryReceipts + lineId).copy(delivery = delivery), false, deliveryEvents) != SaveResult.SAVED) {
            diagnostics.context(originMessageId)?.child("notification.delivery",identity)?.event(
                "conversation.delivery.failed",JSONObject().put("deliveryId",deliveryId).put("content",content).put("reason","history_save"),"failed")
            return false
        }
        workspaceDeliveryReceipts += lineId
        lines.add(next, updated[next])
        runCatching { emitter.onHistoryChanged() }
        if (announce) {
            preview(updated[next])
            runCatching { onWorkspaceDelivery(lineId, reportCaption ?: content) }
        }
        runCatching { onChange() }
        return true
    }

    /**
     * Persists one assistant message the master produced without a chat turn waiting for it,
     * such as a relayed worker result. The delivery id is stable, so a restart or a retry never
     * adds the same line twice. Returns false only when the caller should retry later.
     */
    @Synchronized
    fun acceptStandingReply(deliveryId: String, summary: String, spoken: String?, at: Long,
                            fullReply: String? = null, cards: List<CardLinks.Link> = emptyList(),
                            undos: List<CardLinks.Undo> = emptyList()): Boolean {
        if (!ensureHistory()) return false
        require(deliveryId.isNotBlank()) { "A standing reply needs a stable delivery id" }
        val lineId = existingDeliveryLineId(deliveryId) ?: WORKSPACE_RESULT_PREFIX + deliveryId
        if (lineId in workspaceDeliveryReceipts) return true
        if (at <= clearedAt) return true
        if (activeOrigins.isNotEmpty()) return false
        val rawBody = fullReply ?: summary
        if (summary.isBlank() || rawBody.isBlank()) return true
        if (lines.any { it.id == lineId }) return true
        val previousAt = lines.lastOrNull()?.at ?: 0L
        val time = maxOf(previousAt, at)
        val allowed = cards.mapTo(HashSet()) { it.href }::contains
        val cleanSummary = CardLinkMarkdown.retainTargets(summary, allowed)
        val body = CardLinkMarkdown.retainTargets(rawBody, allowed)
        val heard = spoken ?: cleanSummary
        val uniqueUndos = CardLinks.distinctUndos(undos)
        val updated = lines.toMutableList().apply {
            add(ContextLine(lineId, Role.ASSISTANT, body, time, speech = cleanSummary, spoken = heard, cards = cards, undos = uniqueUndos))
        }
        if (historyWriter?.save(historySnapshot(updated, receipts = workspaceDeliveryReceipts + lineId), false) != SaveResult.SAVED)
            return false
        workspaceDeliveryReceipts += lineId
        lines.add(updated.last())
        runCatching { emitter.onHistoryChanged() }
        preview(updated.last())
        runCatching { onWorkspaceDelivery(lineId, heard) }
        runCatching { onChange() }
        return true
    }

    private fun historySnapshot(entries: List<ContextLine>, receipts: Set<String> = workspaceDeliveryReceipts,
                                clearTime: Long = clearedAt, uploads: List<ChatUpload> = emptyList()) =
        HistoryRepository.Snapshot(entries.mapIndexed { index, line ->
            val originals = if (index == entries.lastIndex && uploads.isNotEmpty()) uploads.map {
                HistoryRepository.Original(it.name, it.mime, it.bytes)
            } else line.images.map {
                HistoryRepository.Original(it.name, it.mediaType, java.util.Base64.getDecoder().decode(it.base64))
            }
            HistoryRepository.Entry(line.id, if (line.role == Role.USER) "user" else "assistant", line.content,
                line.at, shown = line.shown, originals = originals,
                speech = line.speech, spoken = line.spoken, merged = line.merged, cards = line.cards, undos = line.undos,
                pointerContext = line.pointerContext?.toJson()?.toString(), failed = line.failed)
        }, clearTime, receipts.toSet())

    /** JSON is only the host-to-Web transcript format; storage uses typed snapshots. */
    private fun encodeTranscript(entries: List<ContextLine>): JSONArray = JSONArray(entries.map { line ->
        JSONObject().put("id", line.id).put("at", line.at)
            .put("role", if (line.role == Role.USER) "user" else "assistant")
            .put("content", line.shown ?: line.content).apply {
                if (line.merged) put("merged", true)
                if (line.failed && line.role == Role.USER && !line.merged) put("failed", true)
                line.speech?.let { put("speech", it) }
                line.spoken?.let { put("spoken", it) }
                line.pointerContext?.let { put("pointer", it.toJson()) }
                if (line.cards.isNotEmpty()) put("cards", CardLinks.linksJson(line.cards))
                val undos = cards.availableUndos(line.undos)
                if (undos.isNotEmpty()) put("undos", CardLinks.undosJson(undos))
            }
    })

    @Synchronized
    fun clear(): Boolean {
        if (!ensureHistory()) return false
        val now = maxOf(System.currentTimeMillis(), clearedAt)
        if (!persist(historySnapshot(emptyList(), receipts = emptySet(), clearTime = now), clear = true)) return false
        clearedAt = now
        diagnostics.cleared()
        resetContext()
        lines.clear()
        workspaceDeliveryReceipts.clear()
        val cleaned = history.finishJournalClear(journal)
        if (!cleaned) emitter.onHistoryChanged()
        runCatching { onChange() }
        return cleaned
    }

    @Synchronized fun reloadPersonalMessages() {
        val inFlightImages = lines.filter { it.images.isNotEmpty() }.associate { it.id to it.images }
        historyWriter = history.load { saved ->
            lines.clear()
            workspaceDeliveryReceipts.clear()
            restore(saved)
            lines.replaceAll { line -> inFlightImages[line.id]?.let { line.copy(images = it) } ?: line }
        }
        if (activeOrigins.any { origin -> lines.none { it.id == origin } }) resetContext()
        emitter.onHistoryChanged()
    }

    @Synchronized
    private fun remember(turn: Long, inputId: String, session: String, reply: String, summary: String,
                         spoken: String, skillTurn: Boolean = false, cards: List<CardLinks.Link> = emptyList(),
                         undos: List<CardLinks.Undo> = emptyList()): Boolean {
        if (turn != generation || reply.isBlank() || summary.isBlank()) return false
        val lineId = if (skillTurn) "skill-reply-" + session else UUID.randomUUID().toString()
        val index = lines.indexOfFirst { it.id == inputId }
        if (index < 0) return false
        val next = index + 1
        val at = minOf(maxOf(System.currentTimeMillis(), (lines.getOrNull(index)?.at ?: 0L) + 1), lines.getOrNull(next)?.at ?: Long.MAX_VALUE)
        lines.add(next, ContextLine(lineId, Role.ASSISTANT, reply, at, speech = summary, spoken = spoken, cards = cards, undos = CardLinks.distinctUndos(undos)))
        val replyEvents = diagnostics.prepared(inputId, "conversation.reply.persisted",
            JSONObject().put("messageId", lineId).put("content", reply).put("at", at))
        if (!save(diagnosticEvents = replyEvents)) {
            diagnostics.context(inputId)?.event(
                "conversation.reply.failed",JSONObject().put("content",reply).put("reason","history_save"),"failed")
            lines.removeAt(next)
            return false
        }
        preview(lines[next], session)
        journal?.message(session, "assistant", lineId, reply)
        return true
    }

    /** A skill applies to this model turn alone. It never becomes user-authored text or a shared preference. */
    class TurnSkill(val instructions: String, val authorized: () -> Boolean, val onReplyStored: (String?) -> Unit)

    fun savedSkillTurn(session: String) = history.savedSkillTurn(session)

    @Synchronized
    private fun accept(turn: Long, checkpoint: ContextBudget.Snapshot) {
        if (turn != generation) return
        previous = checkpoint
        history.checkpoint.save(checkpoint, clearedAt)
    }

    @Synchronized fun hasRealtimeInput(turnId: String) = lines.any { it.id == "realtime-input-$turnId" }

    /** Persist a duplex voice turn without invoking the text model or starting a second speech stream. */
    @Synchronized fun recordRealtimeTurn(turnId: String, responseId: String? = null, transcript: String? = null): Boolean {
        val inputId = "realtime-input-$turnId"
        val input = lines.indexOfFirst { it.id == inputId }
        if (responseId != null && input < 0) return false
        val id = if (responseId == null) inputId else "realtime-response-$turnId-$responseId"
        val text = if (responseId == null) "实时语音（未转写）"
            else transcript?.takeIf(String::isNotBlank) ?: return true
        lines.firstOrNull { it.id == id }?.let { return it.content == text }
        val entries = lines.toMutableList()
        val at = if (responseId == null) entries.size else {
            var next = input + 1
            while (next < entries.size && entries[next].id.startsWith("realtime-response-$turnId-")) next++
            next
        }
        entries.add(at, ContextLine(id, if (responseId == null) Role.USER else Role.ASSISTANT, text, System.currentTimeMillis()))
        if (!persist(historySnapshot(entries))) return false
        lines.add(at, entries[at])
        emitter.onHistoryChanged()
        onChange()
        return true
    }

    private fun resetContext() {
        generation++
        previous = null
        history.checkpoint.clear()
        chat.cancel()
    }

    private fun dropOldImageBuffers() {
        for (i in 0 until lines.size - ContextBudget.RECENT) {
            if (lines[i].images.isNotEmpty()) lines[i] = lines[i].copy(images = emptyList())
        }
    }

    private fun persist(snapshot: HistoryRepository.Snapshot = historySnapshot(lines), clear: Boolean = false, diagnosticEvents: List<JSONObject> = emptyList()): Boolean {
        if (historyWriter?.save(snapshot, clear, diagnosticEvents) == SaveResult.SAVED) return true
        emitter.onError("", "保存对话失败，请重试。")
        return false
    }

    private fun save(uploads: List<ChatUpload> = emptyList(), diagnosticEvents: List<JSONObject> = emptyList()): Boolean {
        if (!persist(historySnapshot(lines, uploads = uploads), diagnosticEvents = diagnosticEvents)) return false
        dropOldImageBuffers()
        runCatching { onChange() }
        return true
    }

    private companion object {
        /** A message saved this recently is still worth answering after a restart. */
        const val RECOVERY_WINDOW_MS = 6 * 60 * 60 * 1000L
        const val RESTART_UNHANDLED = "上面这条消息在重启时没有处理，请重新发送。"
        val PAGE_ID = Regex("[A-Za-z0-9._-]{1,160}")
        val EVENT_ID = Regex("[A-Za-z0-9._-]{1,120}")
        val SHA256_HEX = Regex("[a-f0-9]{64}")


        /**
         * A stored reply may be written in two tagged sections, the second one never read
         * aloud. Only what was said is kept, so the assistant sees one way of replying.
         */
        fun said(reply: String): String = reply.substringBefore("【详情】").replace("【朗读】", "")

        /** How much of the conversation the assistant is shown. */
        const val CONTEXT_LINES = 20
        const val KEPT_LINES = 100
        const val WORKSPACE_RESULT_PREFIX = WorkspaceDeliveryNaming.RESULT_PREFIX

    }
}
