package com.mindtravel.reduction.plugin.standard.chat.conversation

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.model.PairedApiModel
import com.mindtravel.reduction.runtime.model.ModelCapabilities
import com.mindtravel.reduction.runtime.model.PairedModelRole
import com.mindtravel.reduction.logging.audit.VoiceTrace

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.plugin.standard.chat.reply.StructuredReply
import com.mindtravel.reduction.plugin.standard.chat.reply.SubmitReplyTool
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.plugin.standard.chat.context.ContextBudget
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ConversationToolProtocol
import com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.events.ReplyObserver
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.card.CardLinks
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One turn's initial input: the messages to send, and the checkpoint worth keeping if they are accepted. */
internal class PreparedChat(val messages: List<ChatMessage>, val snapshot: ContextBudget.Snapshot? = null,
                            val diagnosticSources: org.json.JSONArray = org.json.JSONArray())

/** One grant snapshot supplies the delegated workspaces, extension tools and confirmation destination. */
data class AssistantTurnCapabilities(val extensions: List<ChatTool> = emptyList(),
                                     val recordQuestion: ((String, String) -> Unit)? = null,
                                     val workspaceTools: List<ChatTool>? = null,
                                     val completeWorkspaceReply: ((String) -> String)? = null,
                                     val cardsThroughWorkspace: Boolean = false)

/**
 * Runs one reply at a time: streams the model's text to the UI and, in step,
 * into speech. A new turn waits for the current model round and its complete tool batch.
 */
class ChatController(
    private val settingsRepository: SettingsGateway,
    private val chatEngine: ChatEngine,
    private val capabilities: (AppSettings, String, String, DispatchOrigin, com.mindtravel.reduction.runtime.api.CancelSignal) -> AssistantTurnCapabilities = { _, _, _, _, _ -> AssistantTurnCapabilities() },
    private val consultation: ((AppSettings,String,String)->org.json.JSONObject)? = null,
    private val onWorkspaceQuestion:(AppSettings,String,String,String,String,String)->Unit = { _, _, _, _, _, _ -> },
    private val speech: SpeechController,
    /** Says a ready-made cue. A reply that cannot be given is still heard about. */
    private val say: (Cue) -> Unit,
    private val emitter: EventSink,
    private val scope: CoroutineScope,
    private val pairedApi: (AppSettings, PairedApiModel) -> ChatEngine? = { _, _ -> null },
    private val pairedModelAvailability: (AppSettings) -> org.json.JSONObject? = { null },
    private val nativeWorkspaces: Boolean = false,
    private val useNativeWorkspaces: () -> Boolean = { nativeWorkspaces }
) {
    var observer: ReplyObserver? = null

    private class Reply(val id: String, val origin: DispatchOrigin, val record: (String, String) -> Unit, val authorized: () -> Boolean,
                        val recordFailure: (Throwable, String) -> Unit) {
        @Volatile var cancellationRequested = false
        val cancellation = com.mindtravel.reduction.runtime.api.CancelSignal()
        var generated = false
        var receivedToken = false
        var spoken = false
        var stepSpoken = false
        var closed = false
        var job: Job? = null
        var cards: List<CardLinks.Link> = emptyList()
        var undos: List<CardLinks.Undo> = emptyList()
        fun checkAuthorization() = check(authorized()) { "原工作区或手机授权已变化，已停止处理答复" }
    }

    private fun selectedEngine(settings: AppSettings, role: PairedModelRole): ChatEngine? {
        val selected = role.select(settings.roleModels)
        val facts = try { pairedModelAvailability(settings) } catch (_: Exception) { null }
        val resolution = com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver.resolve(selected, role.wire, facts)
        if (resolution.localReady) return chatEngine
        if (resolution.route !in setOf("desktop", "check")) return null
        val capabilities = facts?.optJSONObject("roles")?.optJSONObject(role.wire)?.optJSONObject("capabilities")
            ?.let(ModelCapabilities::parse)
            ?: ModelCapabilities.resolve(selected.plugin, resolution.model, selected.api()?.baseUrl.orEmpty())
        return pairedApi(settings, PairedApiModel(role, selected.plugin, resolution.model, capabilities))
    }

    /** Whether the assistant's engine already holds this saved message; null when it cannot tell. */
    internal fun holds(settings: AppSettings, origin: DispatchOrigin): Boolean? =
        runCatching { selectedEngine(settings, PairedModelRole.ASSISTANT)?.holds(origin) }.getOrNull()

    internal fun configurationError(settings: AppSettings, text: String, assistantOnly: Boolean = false): String? {
        if (selectedEngine(settings, PairedModelRole.ASSISTANT) != null) return null
        return "请先配置助手的对话模型"
    }

    private val lock = Any()
    private var current: Reply? = null
    private val waiting = linkedSetOf<Reply>()
    private var tail: Job? = null

    private fun enqueue(reply: Reply, onFinished: () -> Unit, queued: (DispatchOrigin, (String?) -> Unit, () -> Unit) -> Boolean, onJoined: () -> Unit = {}, run: suspend CoroutineScope.() -> Unit) {
        val job = synchronized(lock) {
            val previous = tail
            val ahead = (waiting.lastOrNull() ?: current)?.origin
            waiting.add(reply)
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                var accepted = false
                // How the host settled a follow-up it accepted into the running turn.
                val settled = CompletableDeferred<JoinOutcome>()
                var answeredBy = ""
                if (previous != null && ahead != null && reply.authorized()) {
                    val notJoined: (String?) -> Unit = { line ->
                        if (line != null) answeredBy = line
                        settled.complete(if (line != null) JoinOutcome.ANSWERED else JoinOutcome.DROPPED); Unit
                    }
                    val confirmJoined: () -> Unit = {
                        settled.complete(JoinOutcome.JOINED)
                        scope.launch(Dispatchers.IO) {
                            if (!reply.cancellationRequested && !reply.cancellation.isCancelled && reply.authorized()) {
                                try { onJoined() } catch (error: Exception) { reply.recordFailure(error, "queued") }
                            }
                        }
                        Unit
                    }
                    try { accepted = queued(ahead, notJoined, confirmJoined) } catch (error: Exception) { reply.recordFailure(error,"queued") }
                }
                previous?.join()
                // Accepted only hands the message to the running turn. If nothing answered it, run
                // it as a turn of its own so it is answered or fails visibly, never left waiting.
                when (if (accepted) settled.await() else JoinOutcome.DROPPED) {
                    JoinOutcome.JOINED -> { reply.record("chat.merged", ""); return@launch }
                    // The detail names the standing reply line, so the trace links this message to its answer.
                    JoinOutcome.ANSWERED -> { reply.record("chat.completed", "answered_by:$answeredBy"); return@launch }
                    JoinOutcome.DROPPED -> Unit
                }
                synchronized(lock) {
                    if (!waiting.remove(reply)) return@launch
                    current = reply
                }
                run()
            }.also {
                tail = it
                reply.job = it
            }
        }
        job.invokeOnCompletion { cause ->
            synchronized(lock) {
                waiting.remove(reply)
                if (tail === job) tail = null
            }
            if (reply.cancellationRequested || reply.cancellation.isCancelled || cause is CancellationException) {
                reply.record("cancellation.observed", "chat_coroutine_completed")
                reply.record("chat.cancelled", "chat_coroutine_completed")
            }
            onFinished()
        }
        job.start()
    }

    /**
     * Starts a reply. [prepare] runs off the main thread and may tokenize a large input;
     * [onAccepted] is given the checkpoint once the model accepts this turn's initial input.
     * [onCompleted] is given the finished text once, when the reply has been generated in full.
     */
    internal fun send(
        requestId: String,
        settings: AppSettings,
        userText: String,
        origin: DispatchOrigin,
        diagnosticContext: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null,
        images:List<com.mindtravel.reduction.runtime.api.model.ChatImage> = emptyList(),
        attachmentManifest: Lazy<String>? = null,
        visibleUserText: String = userText,
        cardReadTools: List<ChatTool> = emptyList(),
        consultPrompt: () -> String = { "" },
        prepare: (List<ToolSpec>, () -> Unit) -> PreparedChat,
        onAccepted: (ContextBudget.Snapshot?) -> Unit,
        onStarted: () -> Unit,
        onFinished: () -> Unit,
        authorized: () -> Boolean = { true },
        assistantOnly: Boolean = false,
        beforeToolExecution: () -> Boolean = { true },
        onNetworkFailureBeforeReply: () -> Boolean = { false },
        record: (String, String) -> Unit = { _, _ -> },
        onJoined: () -> Unit = {},
        onCompleted: (String, List<CardLinks.Link>, List<CardLinks.Undo>) -> Boolean,
        onSpeech: (String, String, String) -> Unit = { _, _, _ -> }
    ): Boolean {
        val role = PairedModelRole.ASSISTANT
        val selected = role.select(settings.roleModels)
        val profile = selected.plugin
        val api = selected.api()?.takeUnless { selected.missingApi() }
        val model = selected.model().ifBlank { selected.apis[profile]?.model.orEmpty() }
        val engine = selectedEngine(settings,role)
        val diagnostic = diagnosticContext?.child("conversation.turn", org.json.JSONObject().put("turnId", requestId))
            ?: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog.current?.span(origin.messageId, "conversation.turn",
            org.json.JSONObject().put("turnId", requestId).put("originMessageId", origin.messageId).put("originAt", origin.at))
        diagnostic?.event("chat.queued", org.json.JSONObject().put("text", userText).put("shown", visibleUserText).put("role", role.name))
        var toolInFlight = false
        val reply = Reply(requestId, origin, { stage, detail ->
            if (stage == "chat.tool.started") toolInFlight = true
            if (stage == "chat.tool.succeeded" || stage == "chat.tool.failed") toolInFlight = false
            val data = org.json.JSONObject().put("detail", detail)
            if (stage.startsWith("cancellation.") || stage == "chat.cancelled") {
                data.put("reason", detail).put("targetSpanId", diagnostic?.spanId).put("requestId", requestId)
                    .put("scope", "chat_coroutine")
                if (stage != "cancellation.requested") data.put("executionStopped", true)
                if (stage == "cancellation.observed") data.put("stopped", true).put("effectKnown", !toolInFlight)
                    .put("evidence", org.json.JSONObject().put("kind", "coroutine_completion").put("requestId", requestId))
            }
            diagnostic?.event(stage, data, when (stage) {
                "chat.completed", "chat.merged" -> "ok"; "chat.failed" -> "failed"; "chat.cancelled" -> "cancelled"; else -> ""
            })
            record(stage, detail)
        }, authorized, { error, phase ->
            runCatching { diagnostic?.failure("chat.exception", error, org.json.JSONObject().put("phase", phase),
                outcome = if (error is CancellationException) "cancelled" else "failed") }
        })

        enqueue(reply, onFinished, { previous, notJoined, confirm ->
            engine?.queued(previous, origin, userText, images, notJoined, confirm) == true }, onJoined) {
            var receivedReply = false
            try {
                reply.cancellation.ensureActive()
                reply.checkAuthorization()
                speech.open(requestId, diagnostic) {
                    synchronized(lock) { reply.spoken = true }
                    settle(reply, ok = true)
                }
                onStarted()
                observer?.onReplyStarted(requestId)
                val available = capabilities(settings, requestId, userText, origin, reply.cancellation)
                val directCardReads = if (available.cardsThroughWorkspace) emptyList() else cardReadTools
                val registry = ToolRegistry(directCardReads + available.extensions + listOf(SubmitReplyTool()), diagnostic = diagnostic)
                val tools = registry.specs()
                reply.cancellation.ensureActive()
                Logs.add("chat request model=$model tools=${tools.size}")
                emitter.onStatus(requestId, "思考中")
                val prepared = prepare(tools) { ensureActive() }
                ensureActive()
                val request = ChatRequest(api?.key.orEmpty(), model, prepared.messages, tools, turnId = requestId,
                    requireTool = true,
                    modelPlugin = profile, apiBase = api?.baseUrl.orEmpty(), pluginOptions = api?.pluginOptions ?: com.mindtravel.reduction.runtime.api.model.ModelPluginOptions(),
                    endpoint = api?.endpoint ?: com.mindtravel.reduction.runtime.api.settings.ModelEndpoint(),
                    cancellation = reply.cancellation, diagnostic = diagnostic, diagnosticSources = prepared.diagnosticSources,
                    origin = origin)
                requireNotNull(engine) { "所选角色的模型尚未配置，或配对电脑已变化" }.run(request, registry,
                    callbacksFor(reply,beforeToolExecution,{
                        receivedReply = true
                        onAccepted(prepared.snapshot)
                    },{ it }, true, onSpeech) { answer, cards, undos ->
                        onCompleted(answer, cards, undos)
                    })
            } catch (t: CancellationException) {
                reply.recordFailure(t, "processing")
                if (!reply.cancellationRequested) {
                    reply.cancellationRequested = true
                    reply.record("cancellation.requested", "authorization_or_scope_cancelled")
                }
                if (isCurrent(reply)) { emitter.onChatAborted(reply.id); settle(reply, ok = false) }
                // A new message, a wake word or a stop: the old reply is no longer wanted.
                Logs.add("chat cancelled")
            } catch (t: NetworkException) {
                reply.recordFailure(t, "processing")
                Logs.add("chat failed after ${ChatSession.ATTEMPTS} attempts: ${t.message}")
                val saved = isCurrent(reply) && !receivedReply && !reply.receivedToken && onNetworkFailureBeforeReply()
                val message = if (saved) "你的答复已保存。暂时连不上模型，可在对话中点「重试处理」。"
                    else "试了 ${ChatSession.ATTEMPTS} 次都没连上：${t.message ?: "网络不通"}"
                fail(reply, message, Cue.NO_NETWORK)
            } catch (t: ApiException) {
                reply.recordFailure(t, "processing")
                fail(reply, t.message ?: "请求失败")
            } catch (t: Throwable) {
                reply.recordFailure(t, "processing")
                Logs.add("chat crashed: ${t.message}")
                fail(reply, "请求失败：${t.message ?: "未知错误"}")
            }
        }
        return true
    }

    /** A reply is being generated or spoken. */
    fun isBusy(): Boolean = synchronized(lock) { current != null || waiting.isNotEmpty() }

    fun cancelUnauthorized() {
        val replies = synchronized(lock) { listOfNotNull(current) + waiting }
        replies.filterNot { it.authorized() }.forEach { requestCancellation(it, "authorization_changed") }
    }

    private fun requestCancellation(reply: Reply, reason: String) {
        if (!reply.cancellationRequested) {
            reply.cancellationRequested = true
            reply.record("cancellation.requested", reason)
        }
        reply.cancellation.cancel()
        reply.job?.cancel()
    }

    /** Abandons the reply in progress, if any. The UI is told through onChatAborted. */
    fun cancel() {
        val (active, queued) = synchronized(lock) {
            val active = current
            current = null
            active?.closed = true
            active to waiting.toList().also { waiting.clear() }
        }
        speech.stop(notify = false)
        speech.discardPending()
        for (reply in listOfNotNull(active) + queued) {
            requestCancellation(reply, "user_or_conversation_interrupt")
            emitter.onChatAborted(reply.id)
        }
        if (active == null) return
        Logs.add("chat aborted by ${Throwable().stackTrace.getOrNull(1)?.let { it.className.substringAfterLast('.') + "." + it.methodName }}")
    }

    private fun callbacksFor(reply: Reply, beforeTool: () -> Boolean, onAccepted: () -> Unit, beforeDisplay:(String)->String,
                             structured: Boolean, onSpeech: (String, String, String) -> Unit,
                             onCompleted: (String, List<CardLinks.Link>, List<CardLinks.Undo>) -> Boolean) = object : ChatCallbacks {
        override fun beforeModelRequest() = reply.checkAuthorization()
        override fun beforeToolExecution(): Boolean = isCurrent(reply) && reply.authorized() && beforeTool()
        override fun yieldAfterTools(): Boolean {
            synchronized(lock) {
                if (current !== reply) return true
                if (waiting.isEmpty()) return false
                current = null
                reply.closed = true
            }
            reply.record("chat.yielded", "")
            speech.stop(notify = false)
            emitter.onChatAborted(reply.id)
            return true
        }
        override fun onInitialInputAccepted() { if (isCurrent(reply)) onAccepted() }

        override fun onToken(text: String) {
            if (!isCurrent(reply)) return
            if (text.isNotBlank()) reply.receivedToken = true
            reply.checkAuthorization()
            if (text.isNotEmpty()) VoiceTrace.mark(reply.id, "token")
            // A structured reply is delivered only by its terminal tool, never by prose preamble.
            if (structured) return
            emitter.onChatToken(reply.id, text)
            speech.push(reply.id, text)
        }

        override fun onToolStep(summary: String) {
            if (!isCurrent(reply) || reply.stepSpoken) return
            // The first step sentence of this turn is the only one read; later steps stay visual.
            reply.stepSpoken = true
            if (summary.isBlank() || !speaks()) return
            speech.push(reply.id, summary)
        }

        override fun onToolStarted(name: String, summary: String, arguments: String) {
            if (!isCurrent(reply)) return
            if (structured && name == SubmitReplyTool.NAME) return
            Logs.add("chat tool started=$name")
            reply.record("chat.tool.started", name)
            // Text before a tool call is a preamble the UI discards; stop saying it. Once this
            // turn's step sentence is being read, leave it playing through the later steps.
            if (!reply.stepSpoken) speech.restart(reply.id)
            emitter.onToolStarted(reply.id, name, summary, arguments)
        }

        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) {
            if (!isCurrent(reply)) return
            if (success) {
                val found = ConversationToolProtocol.receiptCardLinks(name, result)
                if (found.isNotEmpty()) synchronized(lock) { reply.cards = CardLinks.distinct(reply.cards + found) }
            }
            if (structured && name == SubmitReplyTool.NAME) return
            Logs.add("chat tool finished=$name ${durationMs}ms success=$success")
            emitter.onToolFinished(reply.id, name, durationMs, success, result.take(TOOL_RESULT_SHOWN))
            reply.record(if (success) "chat.tool.succeeded" else "chat.tool.failed", name)
        }

        override fun onReplyCards(cards: List<CardLinks.Link>, undos: List<CardLinks.Undo>) {
            if (!isCurrent(reply)) return
            synchronized(lock) {
                reply.cards = CardLinks.distinct(cards + reply.cards)
                reply.undos = CardLinks.distinctUndos(undos + reply.undos)
            }
        }

        override fun onRetrying(attempt: Int, attempts: Int) {
            if (!isCurrent(reply)) return
            emitter.onStatus(reply.id, "网络不通，重试第 ${attempt - 1} 次")
            // Said once: the user knows why it is taking long, without being told twice.
            if (attempt == 2 && speaks()) say(Cue.RETRYING)
        }

        override fun onCompleted(text: String) {
            if (!isCurrent(reply)) return
            reply.checkAuthorization()
            Logs.add("chat completed chars=${text.length}")
            val cards = synchronized(lock) { reply.cards }
            val undos = synchronized(lock) { reply.undos }
            val allowed = cards.mapTo(HashSet()) { it.href }::contains
            if (structured) {
                val replyContent = StructuredReply.parse(text)
                if (replyContent == null) {
                    fail(reply, "答复结构无效，缺少摘要或口播。", reason = "reply_contract_invalid")
                    return
                }
                val summary = CardLinkMarkdown.retainTargets(replyContent.summary, allowed)
                val response = CardLinkMarkdown.retainTargets(replyContent.fullReply ?: replyContent.summary, allowed)
                val delivered = try { beforeDisplay(response) } catch (e: Exception) {
                    reply.recordFailure(e, "reply_assembly")
                    Logs.add("Unable to save structured reply: " + e.javaClass.simpleName)
                    response + "\n\n确认问题未能保存，可以在对话中继续回答。"
                }
                speech.push(reply.id, replyContent.spoken)
                emitter.onChatSpeech(reply.id, summary, replyContent.spoken)
                onSpeech(reply.id, summary, replyContent.spoken)
                if (!onCompleted(delivered, cards, undos)) {
                    fail(reply, "答复已生成，但未能保存到对话。请恢复存储后再查看或重试。", reason = "reply_not_persisted")
                    return
                }
                emitter.onChatDone(reply.id, delivered)
                emitter.onHistoryChanged()
                reply.record("chat.completed", "")
                synchronized(lock) { reply.generated = true }
                speech.close(reply.id)
                settle(reply, ok = true)
                return
            }
            val response = CardLinkMarkdown.retainTargets(text, allowed)
            val delivered=try { beforeDisplay(response) } catch(e:Exception){
                reply.recordFailure(e, "reply_assembly")
                Logs.add("Unable to save confirmation: "+e.javaClass.simpleName)
                response+"\n\n确认问题未能保存，可以在对话中继续回答。"
            }
            if (!onCompleted(delivered, cards, undos)) {
                fail(reply, "答复已生成，但未能保存到对话。请恢复存储后再查看或重试。", reason = "reply_not_persisted")
                return
            }
            emitter.onChatDone(reply.id, delivered)
            emitter.onHistoryChanged()
            reply.record("chat.completed", "")
            synchronized(lock) { reply.generated = true }
            speech.close(reply.id)
            settle(reply, ok = true)
        }

        override fun onFailed(message: String) {
            Logs.add("chat failed: $message")
            fail(reply, message)
        }
    }

    private fun fail(reply: Reply, message: String, cue: Cue = Cue.FAILED, reason: String = "") {
        if (!isCurrent(reply)) return
        VoiceTrace.mark(reply.id, "modelfailed")
        reply.record("chat.failed", reason)
        speech.stop(notify = false)
        emitter.onChatError(reply.id, message)
        settle(reply, ok = false)
        if (speaks()) say(cue)
    }

    /** Replies are read aloud, so their absence is announced aloud too. */
    private fun speaks(): Boolean = settingsRepository.load().autoSpeak

    /** Reports the end of [reply] once: on failure at once, otherwise when generated and spoken. */
    private fun settle(reply: Reply, ok: Boolean) {
        synchronized(lock) {
            if (reply.closed) return
            if (ok && !(reply.generated && reply.spoken)) return
            reply.closed = true
            if (current === reply) current = null
        }
        observer?.onReplyEnded(reply.id, ok)
    }

    private fun isCurrent(reply: Reply): Boolean = synchronized(lock) { current === reply && !reply.closed }

    private enum class JoinOutcome { JOINED, ANSWERED, DROPPED }

    companion object {
        /** How much of a tool result the tool card can show. */
        private const val TOOL_RESULT_SHOWN = 12_000
    }
}
