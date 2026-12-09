package com.mindtravel.reduction.plugin.standard.chat.conversation

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.model.PairedApiModel
import com.mindtravel.reduction.runtime.model.PairedModelRole
import com.mindtravel.reduction.logging.audit.VoiceTrace

import com.mindtravel.reduction.runtime.api.ApiException
import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.events.EventSink
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.config.SettingsGateway
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.chat.ChatCallbacks
import com.mindtravel.reduction.plugin.standard.chat.reply.ReplyContent
import com.mindtravel.reduction.plugin.standard.chat.reply.ReplySpeechPolicy
import com.mindtravel.reduction.plugin.standard.chat.reply.SpeechResponseSplitter
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.chat.ChatSession
import com.mindtravel.reduction.plugin.standard.chat.context.ContextBudget
import com.mindtravel.reduction.plugin.standard.chat.context.InlineImageBudget
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.NetworkException
import com.mindtravel.reduction.runtime.api.events.ReplyObserver
import com.mindtravel.reduction.runtime.api.audio.Cue
import com.mindtravel.reduction.runtime.api.audio.SpeechController
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** One turn's initial input: the messages to send, and the checkpoint worth keeping if they are accepted. */
internal class PreparedChat(val messages: List<ChatMessage>, val snapshot: ContextBudget.Snapshot? = null,
                            val diagnosticSources: org.json.JSONArray = org.json.JSONArray())

/** Only an actual DeepSeek model prices its cache; other models use the bounded recent-message window. */
internal fun usesDeepSeekCache(model: String): Boolean = model.startsWith("deepseek")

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

    private class Reply(val id: String, val record: (String, String) -> Unit, val authorized: () -> Boolean,
                        val recordFailure: (Throwable, String) -> Unit) {
        @Volatile var cancellationRequested = false
        val cancellation = com.mindtravel.reduction.runtime.api.CancelSignal()
        var generated = false
        var receivedToken = false
        var spoken = false
        var closed = false
        var job: Job? = null
        fun checkAuthorization() = check(authorized()) { "原工作区或手机授权已变化，已停止处理答复" }
    }

    private data class Mention(val project:String,val question:String)
    private fun mentionIn(raw:String):Mention? {
        if (useNativeWorkspaces() || consultation == null) return null
        val text=raw.trimStart()
        if(!text.startsWith('@'))return null
        if(text.startsWith("@{")){
            val end=text.indexOf('}',2)
            if(end<=2)return null
            return Mention(text.substring(2,end),text.substring(end+1).trim())
        }
        val name=text.drop(1).takeWhile { !it.isWhitespace() }
        return name.takeIf { it.isNotEmpty() }?.let { Mention(it,text.drop(it.length+1).trim()) }
    }
    private fun selectedEngine(settings: AppSettings, role: PairedModelRole): ChatEngine? {
        val selected = role.select(settings.roleModels)
        val facts = try { pairedModelAvailability(settings) } catch (_: Exception) { null }
        val resolution = com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver.resolve(selected, role.wire, facts)
        if (resolution.localReady) return chatEngine
        if (resolution.route !in setOf("desktop", "check")) return null
        return pairedApi(settings, PairedApiModel(role, selected.plugin, resolution.model))
    }

    internal fun configurationError(settings: AppSettings, text: String, assistantOnly: Boolean = false): String? {
        val role = if (assistantOnly || mentionIn(text) == null) PairedModelRole.ASSISTANT
            else PairedModelRole.ORCHESTRATOR
        if (selectedEngine(settings,role) != null) return null
        return if (role == PairedModelRole.ORCHESTRATOR) "请先配置主管的模型" else "请先配置助手的对话模型"
    }
    private val workspaceHistory=mutableMapOf<String,List<ChatMessage>>()

    private val lock = Any()
    private var current: Reply? = null
    private val waiting = linkedSetOf<Reply>()
    private var tail: Job? = null

    private fun enqueue(reply: Reply, onFinished: () -> Unit, run: suspend CoroutineScope.() -> Unit) {
        val job = synchronized(lock) {
            val previous = tail
            waiting.add(reply)
            scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                previous?.join()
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
        onCompleted: (String) -> Boolean,
        onSpeech: (String, String?) -> Unit = { _, _ -> }
    ): Boolean {
        val mention=if (assistantOnly) null else mentionIn(userText)
        val recipient=mention?.project
        val role = if (recipient == null) PairedModelRole.ASSISTANT else PairedModelRole.ORCHESTRATOR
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
        val reply = Reply(requestId, { stage, detail ->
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
                "chat.completed" -> "ok"; "chat.failed" -> "failed"; "chat.cancelled" -> "cancelled"; else -> ""
            })
            record(stage, detail)
        }, authorized, { error, phase ->
            runCatching { diagnostic?.failure("chat.exception", error, org.json.JSONObject().put("phase", phase),
                outcome = if (error is CancellationException) "cancelled" else "failed") }
        })

        enqueue(reply, onFinished) {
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
                // A paired phone gets its tools from the computer after this turn reaches the front of the queue.
                val available = if (recipient == null) capabilities(settings, requestId, userText, origin, reply.cancellation) else AssistantTurnCapabilities()
                val workspaceTools = available.workspaceTools.orEmpty()
                val directCardReads = if (available.cardsThroughWorkspace) emptyList()
                    else cardReadTools.filterNot { tool -> workspaceTools.any { it.spec.name == tool.spec.name } }
                val registry = ToolRegistry(workspaceTools + directCardReads + available.extensions,
                    diagnostic = diagnostic)
                val tools = registry.specs()
                reply.cancellation.ensureActive()
                Logs.add("chat request model=$model tools=${tools.size}")
                emitter.onStatus(requestId, recipient?.let { "$it · 主管正在回答" } ?: "思考中")
                var historyKey:String?=null
                val question=mention?.question.orEmpty()
                val prepared = if(recipient==null)prepare(tools) { ensureActive() } else {
                    require(question.isNotBlank()) { "请在工作区名后写下要问主管的问题" }
                    val briefing=requireNotNull(consultation)(settings,recipient,question)
                    val key=briefing.getString("scope")
                    historyKey=key
                    briefing.remove("scope")
                    val history=synchronized(workspaceHistory) { workspaceHistory[key].orEmpty() }
                    val system=consultPrompt()
                    val messages = InlineImageBudget.messages(listOf(ChatMessage(Role.SYSTEM,system))+history+
                        ChatMessage(Role.USER,briefing.put("question",question).apply {
                            attachmentManifest?.let { put("attachmentManifest", it.value) }
                        }.toString(),images=images))
                    PreparedChat(messages, diagnosticSources = com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
                        .snapshot(messages, "consultation_snapshot", "$key/$requestId"))
                }
                ensureActive()
                val request = ChatRequest(api?.key.orEmpty(), model, prepared.messages, tools, turnId = requestId,
                    modelPlugin = profile, apiBase = api?.baseUrl.orEmpty(), pluginOptions = api?.pluginOptions ?: com.mindtravel.reduction.runtime.api.model.ModelPluginOptions(),
                    cancellation = reply.cancellation, diagnostic = diagnostic, diagnosticSources = prepared.diagnosticSources)
                requireNotNull(engine) { "所选角色的模型尚未配置，或配对电脑已变化" }.run(request, registry,
                    callbacksFor(reply,beforeToolExecution,{
                        receivedReply = true
                        if(recipient==null)onAccepted(prepared.snapshot)
                    },{ answer ->
                        val delivered = available.completeWorkspaceReply?.invoke(answer) ?: answer
                        confirmationInReply(delivered)?.let { prompt ->
                            if (recipient!=null && historyKey!=null) {
                                val visibleRequest=mentionIn(visibleUserText)?.question ?: visibleUserText
                                onWorkspaceQuestion(settings,recipient,historyKey,requestId,prompt,visibleRequest)
                            } else if (recipient==null) available.recordQuestion?.invoke(prompt,visibleUserText)
                        }
                        delivered
                    }, recipient == null, onSpeech) { answer ->
                        historyKey?.let { key -> synchronized(workspaceHistory) {
                            workspaceHistory[key]=(workspaceHistory[key].orEmpty()+ChatMessage(Role.USER,question.take(2000))+
                                ChatMessage(Role.ASSISTANT,answer.take(2000))).takeLast(8)
                        } }
                        onCompleted(answer)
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
        for (reply in listOfNotNull(active) + queued) {
            requestCancellation(reply, "user_or_conversation_interrupt")
            emitter.onChatAborted(reply.id)
        }
        if (active == null) return
        speech.stop(notify = false)
        Logs.add("chat aborted by ${Throwable().stackTrace.getOrNull(1)?.let { it.className.substringAfterLast('.') + "." + it.methodName }}")
    }

    private fun callbacksFor(reply: Reply, beforeTool: () -> Boolean, onAccepted: () -> Unit, beforeDisplay:(String)->String,
                             splitFields: Boolean, onSpeech: (String, String?) -> Unit, onCompleted: (String) -> Boolean) = object : ChatCallbacks {
        private var splitter: SpeechResponseSplitter? = if (splitFields) SpeechResponseSplitter() else null
        private var sawTokens = false
        private var contractSpeechSent = false
        /** A turn that is not answered at once says so, once, however many tools it then calls. */
        private var saidWaiting = false
        /** The host has said something of its own this turn; see [onToolStarted]. */
        private var hostSpoke = false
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
            val active = splitter
            if (active == null) {
                emitter.onChatToken(reply.id, text)
                speech.push(reply.id, text)
            } else {
                sawTokens = true
                val chunk = active.push(text)
                if (chunk.speech.isNotEmpty()) {
                    speech.push(reply.id, chunk.speech)
                    onSpeech(reply.id, active.speech)
                    emitter.onChatSpeech(reply.id, active.speech)
                    contractSpeechSent = true
                }
                if (chunk.response.isNotEmpty()) emitter.onChatToken(reply.id, chunk.response)
            }
        }

        override fun onToolStarted(name: String, summary: String, arguments: String) {
            if (!isCurrent(reply)) return
            Logs.add("chat tool started=$name")
            reply.record("chat.tool.started", name)
            // Text before a tool call is a preamble the UI discards; stop saying it. Where replies
            // are split by their speech marker, a preamble never reaches speech in the first place
            // (a fresh splitter waits for the marker), so once the host has said its own words
            // this turn there is nothing of the model's to drop, and dropping would cut the host off.
            if (!(splitFields && hostSpoke)) speech.restart(reply.id)
            if (splitFields) {
                splitter = SpeechResponseSplitter()
                sawTokens = false
            }
            // Spoken only: it is not part of the reply, so it is neither shown as text nor saved.
            // Handing work over is not looking something up; it is spoken of once it is done.
            if (!saidWaiting && name != HAND_OVER && speaks()) { saidWaiting = true; hostSpoke = true; speech.push(reply.id, WAITING + "\n") }
            emitter.onToolStarted(reply.id, name, summary, arguments)
        }

        override fun onToolFinished(name: String, durationMs: Long, success: Boolean, result: String, handedTo: String?) {
            if (!isCurrent(reply)) return
            Logs.add("chat tool finished=$name ${durationMs}ms success=$success")
            // Like every other cue here, said only to a user who has replies read aloud.
            if (handedTo != null && speaks()) { hostSpoke = true; speech.push(reply.id, handedOver(handedTo) + "\n") }
            emitter.onToolFinished(reply.id, name, durationMs, success, result.take(TOOL_RESULT_SHOWN))
            reply.record(if (success) "chat.tool.succeeded" else "chat.tool.failed", name)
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
            var content: ReplyContent? = null
            val active = splitter
            if (active != null) {
                if (!sawTokens && text.isNotBlank()) active.push(text)
                val finalChunk = active.finish()
                if (finalChunk.speech.isNotEmpty()) {
                    speech.push(reply.id, finalChunk.speech)
                    contractSpeechSent = true
                }
                content = ReplySpeechPolicy.decide(active.isContract, active.speech,
                    active.response.ifBlank { active.speech.ifBlank { text } })
                if (!active.isContract && text.isNotBlank())
                    reply.record(ReplySpeechPolicy.CONTRACT_FAILED, ReplySpeechPolicy.MISSING_SPEECH_MARKER)
                if (content.speaks) {
                    if (active.isContract && contractSpeechSent) {
                        emitter.onChatSpeech(reply.id, content.speech.orEmpty())
                    } else {
                        speech.push(reply.id, content.speech.orEmpty())
                        emitter.onChatSpeech(reply.id, content.speech.orEmpty())
                    }
                }
            }
            val response = content?.response ?: text
            val delivered=try { beforeDisplay(response) } catch(e:Exception){
                reply.recordFailure(e, "reply_assembly")
                Logs.add("Unable to save confirmation: "+e.javaClass.simpleName)
                response+"\n\n确认问题未能保存，可以在对话中继续回答。"
            }
            if (content != null) onSpeech(reply.id, content.speech)
            if (!onCompleted(delivered)) {
                fail(reply, "答复已生成，但未能保存到对话。请恢复存储后再查看或重试。", reason = "reply_not_persisted")
                return
            }
            emitter.onChatDone(reply.id, delivered)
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
        emitter.onChatError(reply.id, message)
        settle(reply, ok = false)
        speech.stop(notify = false)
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

    companion object {
        /** How much of a tool result the tool card can show. */
        private const val TOOL_RESULT_SHOWN = 12_000
        /** Said aloud when a turn cannot be answered at once. */
        const val WAITING = "我查一下。"
        /** Said aloud when a workspace has taken what was handed to it. */
        fun handedOver(workspace: String) = "已交给$workspace。"
        private const val HAND_OVER = com.mindtravel.reduction.runtime.api.workflow.WorkspaceAssistantProtocol.SEND_REQUEST
    }
}
