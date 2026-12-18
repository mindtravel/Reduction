package com.mindtravel.reduction.plugin.harness.superagent.runtime.session

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessHooks
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessPolicy
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelLoop
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolBatchControl
import com.mindtravel.reduction.runtime.lifecycle.loop.UndeclaredToolCorrection
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.ModelBinding
import com.mindtravel.reduction.runtime.api.model.ModelContinuation
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.AgentDelivery
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInbox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionMessage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionTarget
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Native DSH session adapter: one serialized turn per session, real ModelLoop for inference. */
class NativeSessions(
    private val inbox: SessionInbox,
    private val host: NativeSessionsHost,
    private val control: Executor,
    workers: ExecutorService? = null,
    /** One context per session decides what part of its history is sent; a memory system is supplied here. */
    private val context: (() -> SessionContext)? = null,
    /** Per-session context factory, used when the session id changes the budget or memory. */
    private val contextFor: ((SessionInfo) -> SessionContext)? = null,
    /** Recent-turns window for host-provided summaries; tests may use smaller budgets. */
    private val summaryWindow: (SessionInfo) -> RecentTurns = { RecentTurns() },
    /** Executor for host-provided summary work; null gives the context its own background thread. */
    private val summaryExecutor: (SessionInfo) -> Executor? = { null }
) : WorkerSessions, AutoCloseable {
    private class PendingCleanup(val model:ModelSession,val signal:CancelSignal,val completion:CompletableFuture<Unit>,
        val failure:Throwable?,val result:String?) { var retrying=false }
    private class CachedHistory(val message: ChatMessage, val revision: String, val sourceKind: String,
                                val sourceForm: String, val sourceEvent: String, val sourceRequestId: String?)
    /** Append-only history: decoded rows, projected messages and diagnostic sources share one cursor. */
    private class HistoryState {
        val rows = ArrayList<Pair<Long, SessionMessage>>()
        val converted = ArrayList<CachedHistory>()
        val projected = ArrayList<Pair<SessionMessage, CachedHistory>>()
        val sources = ArrayList<JSONObject>()
        val pendingCalls = LinkedHashMap<String, ToolCall>()
        val pictures = LinkedHashMap<String, MutableList<Pair<SessionMessage, CachedHistory>>>()
        val pendingPictureRequests = LinkedHashSet<String>()
        private val delayed = ArrayList<Pair<SessionMessage, CachedHistory>>()
        private val projectionPending = LinkedHashSet<String>()
        var lastOrder = 0L
            private set

        fun append(order: Long, stored: SessionMessage, cached: CachedHistory) {
            rows += order to stored
            converted += cached
            lastOrder = maxOf(lastOrder, order)
            val message = cached.message
            for (call in message.toolCalls) pendingCalls[call.id] = call
            message.toolCallId?.let(pendingCalls::remove)
            when (cached.sourceEvent) {
                "tool_picture_assembly" -> {
                    if (stored.id.endsWith("/pictures")) pendingPictureRequests.remove(stored.id.removeSuffix("/pictures"))
                }
                "tool_result" -> cached.sourceRequestId?.let { request ->
                    pictures.getOrPut(request) { mutableListOf() } += stored to cached
                    if (message.images.isNotEmpty()) pendingPictureRequests += request
                }
            }
            if (projectionPending.isNotEmpty()) {
                if (message.role == Role.TOOL && projectionPending.remove(message.toolCallId)) {
                    project(stored to cached)
                    if (projectionPending.isEmpty() && delayed.isNotEmpty()) {
                        for (item in delayed) project(item)
                        delayed.clear()
                    }
                } else if (message.role in listOf(Role.USER, Role.SYSTEM)) delayed += stored to cached
                else throw ModelFailure(ModelFailureKind.INVALID_INPUT, "Session history has an unresolved tool response before another model message")
            } else {
                project(stored to cached)
                for (call in message.toolCalls) projectionPending += call.id
            }
        }
        private fun project(item: Pair<SessionMessage, CachedHistory>) {
            val index = projected.size + 1
            projected += item
            val cached = item.second
            sources += DiagnosticMaterials.source(index, cached.revision, cached.sourceKind, item.first.id)
                .put("form", cached.sourceForm)
        }
        fun requireComplete() {
            check(projectionPending.isEmpty() && delayed.isEmpty()) { "Session history still has missing tool responses after recovery" }
        }
    }
    private class Binding(@Volatile var info: SessionInfo, val target: SessionTarget, val context: SessionContext,
                          val pictures: PictureSummaries, val pictureText: PictureText) {
        val lock = Any()
        val history = HistoryState()
        @Volatile var run: CompletableFuture<Unit>? = null
        @Volatile var signal: CancelSignal? = null
        @Volatile var progress: WorkerProgress? = null
        @Volatile var idle: CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
        var scheduled = false
        var suspended = false
        var cleanup:PendingCleanup?=null
        @Volatile var retained: ModelSession? = null
        var rebuildReason: String? = null
        @Volatile var lastText = ""
        /** The model of the latest turn runs the whole task; its turns end as [wholeTurn]. */
        @Volatile var wholeTask = false
        @Volatile var wholeTurn: WholeTaskTurn? = null
    }
    private val bindings = ConcurrentHashMap<String,Binding>()
    private val listeners = CopyOnWriteArrayList<NativeSessionListener>()
    private val stopping = AtomicBoolean()
    private val summaryCancel = CancelSignal()
    private val shutdownResult = AtomicReference<CompletableFuture<Unit>?>()
    private val controlThread = AtomicReference<Thread?>()
    private val ownsWorkers = workers == null
    private val workers = workers ?: Executors.newCachedThreadPool { task -> Thread(task, "superagent-model-session").apply { isDaemon = true } }
    private val delivery = AgentDelivery(inbox) { target, _ ->
        val binding = requireNotNull(bindings[target.info.id]) { "Session not active" }
        synchronized(binding.lock) { binding.suspended = false; schedule(binding) }
    }

    override fun ensure(info: SessionInfo): CompletableFuture<Unit> = command {
        checkOpen(); host.checkActive(info)
        val target = delivery.ensure(info)
        val binding = bindings.getOrPut(info.id) {
            val pictures = PictureSummaries(info.id, inbox, { host.pictureModel(info) },
                { type, data -> host.observe(info, type, data) }, workers, summaryCancel)
            Binding(info, target, resolveContext(info), pictures, PictureText(summary = pictures::summary))
        }
        binding.info = info
        synchronized(binding.lock) {
            syncHistory(binding)
            binding.lastText = binding.history.converted.lastOrNull { it.message.role == Role.ASSISTANT }?.message?.content ?: ""
            if (binding.context.trimsPictures) binding.pictures.schedule(binding.history.projected.map { it.second.message })
        }
    }
    override fun prompt(sessionId: String, requestId: String, text: String, mode: DeliveryMode,
                        authorize: () -> Unit, accepted: () -> Unit): CompletableFuture<Unit> = command {
        val binding = binding(sessionId)
        synchronized(binding.lock) {
            delivery.prompt(binding.target,requestId,text,mode,checkActive={ checkOpen();host.checkActive(binding.info) },
                authorize=authorize,accepted=accepted)
        }
    }
    /** Upstream notices use their name and payload hash, and never wake a turn. */
    fun inject(sessionId: String, requestId: String, text: String, summary: String): CompletableFuture<Unit> = command {
        val binding=binding(sessionId)
        synchronized(binding.lock) { delivery.send(binding.target,requestId,text,DeliveryMode.Inject(summary),
            checkActive={checkOpen();host.checkActive(binding.info)}) }
    }
    override fun holds(sessionId: String, requestId: String): CompletableFuture<Boolean> = command {
        bindings[sessionId]?.let { delivery.holds(it.target,requestId) } ?: false
    }
    override fun promptedId(requestId: String) = delivery.promptedId(requestId)
    override fun removePending(sessionId: String, messageId: String): CompletableFuture<Unit> = command {
        val binding=binding(sessionId)
        synchronized(binding.lock) { inbox.removePending(sessionId,messageId);Unit }
    }
    override fun exists(sessionId: String) = bindings.containsKey(sessionId)
    /** Master-session recovery is based on persisted unfinished work, never merely nonempty history. */
    fun needsResume(sessionId:String):Boolean {
        if(inbox.session(sessionId)==null)return false
        val state=inbox.state(sessionId,"turn-status")?.let(::JSONObject)?.optString("state")
        return state in listOf("running","failed","interrupted") ||
            inbox.messages(sessionId,SessionBox.nextTurn).isNotEmpty() || inbox.messages(sessionId,SessionBox.nextStep).isNotEmpty()
    }
    override fun running(sessionId: String) = bindings[sessionId]?.run?.isDone == false
    fun progress(sessionId:String):JSONObject? {
        val binding=bindings[sessionId] ?: return null
        val turn=binding.progress ?: return null
        val step=turn.snapshot()
        return step.takeIf { binding.signal?.isCancelled==false && binding.progress===turn }
    }
    override fun lastAssistantText(sessionId: String) = bindings[sessionId]?.lastText ?: ""
    override fun wholeTaskTurn(sessionId: String) = bindings[sessionId]?.wholeTurn
    override fun subscribe(listener: NativeSessionListener): AutoCloseable { listeners.add(listener);return AutoCloseable { listeners.remove(listener) } }
    override fun cancel(sessionId: String, keepInbox: Boolean) {
        val binding=bindings[sessionId] ?: return
        synchronized(binding.lock) {
            binding.suspended=true
            binding.signal?.cancel()
            if(!keepInbox)inbox.clearPending(sessionId)
        }
    }
    override fun whenIdle(sessionId: String): CompletableFuture<Unit> = command {
        bindings[sessionId]?.idle ?: CompletableFuture.completedFuture(Unit)
    }.thenCompose { it }
    /** Release an ephemeral child session and retain its persisted history. */
    override fun release(sessionId: String): CompletableFuture<Unit> {
        cancel(sessionId,keepInbox=false)
        return command {
            bindings[sessionId]?.also(::retryCleanup)
        }.thenCompose { binding ->
            if (binding == null) CompletableFuture.completedFuture(Unit)
            else binding.idle.thenCompose {
                closeRetained(binding).thenCompose {
                    command {
                        if (bindings.remove(sessionId,binding)) {
                            delivery.dispose(binding.target)
                            runCatching { binding.context.close() }
                        }
                        Unit
                    }
                }
            }
        }
    }
    private fun closeRetained(binding: Binding): CompletableFuture<Unit> {
        val model = synchronized(binding.lock) {
            val value = binding.retained ?: return@synchronized null
            binding.retained = null
            value
        } ?: return CompletableFuture.completedFuture(Unit)
        val result = CompletableFuture<Unit>()
        try { workers.execute {
            val failure = try { model.close(); null } catch (error: Throwable) { unwrap(error) }
            if (failure == null) result.complete(Unit)
            else {
                synchronized(binding.lock) { if (binding.retained == null) binding.retained = model }
                result.completeExceptionally(failure)
            }
        } } catch (error: Throwable) {
            synchronized(binding.lock) { if (binding.retained == null) binding.retained = model }
            result.completeExceptionally(error)
        }
        return result
    }
    override fun resume(sessionId: String): CompletableFuture<Unit> = command {
        val binding=binding(sessionId)
        synchronized(binding.lock) { checkOpen();host.checkActive(binding.info);binding.suspended=false;schedule(binding,force=true) }
    }
    private fun binding(id: String) = bindings[id] ?: error("Session not found: $id")
    private fun resolveContext(info: SessionInfo): SessionContext {
        context?.let { return it() }
        contextFor?.let { return it(info) }
        val summarizer = host.summaryModel(info) ?: return RecentTurns()
        val cards = host.summaryCards(info) ?: return RecentTurns()
        return SummarySessionContext(
            info = info,
            summarizer = summarizer,
            cards = cards,
            window = summaryWindow(info),
            loadState = { inbox.state(info.id, SUMMARY_STATE_KEY) },
            saveState = { inbox.saveState(info.id, SUMMARY_STATE_KEY, it) },
            observe = { type, data -> host.observe(info, type, JSONObject(data.toString())) },
            executor = summaryExecutor(info),
            redact = { text -> host.summaryRedact(info, text) },
            folder = host.summaryFolder(info)
        )
    }
    private fun checkOpen() { check(!stopping.get()) { "Native sessions are stopping" } }
    private fun hasPending(binding: Binding) = inbox.messages(binding.info.id,SessionBox.nextTurn).isNotEmpty() ||
        inbox.messages(binding.info.id,SessionBox.nextStep).isNotEmpty()
    /** Invoked under the session lock; work starts only after the current control command returns. */
    private fun schedule(binding: Binding, force: Boolean=false) {
        checkOpen()
        if(binding.scheduled || binding.run!=null || binding.suspended)return
        if(!force && !hasPending(binding))return
        if(binding.idle.isDone)binding.idle=CompletableFuture()
        binding.scheduled=true
        try { control.execute { start(binding,force) } } catch(failure:Throwable) {
            binding.scheduled=false;binding.idle.completeExceptionally(failure);throw failure
        }
    }
    private fun start(binding: Binding, force: Boolean) {
        val signal:CancelSignal;val completion:CompletableFuture<Unit>
        synchronized(binding.lock) {
            binding.scheduled=false
            if(stopping.get() || binding.suspended || binding.run!=null || !force && !hasPending(binding)){
                if(binding.run==null)binding.idle.complete(Unit)
                return
            }
            signal=CancelSignal();completion=CompletableFuture();binding.signal=signal;binding.run=completion
        }
        try {
            host.checkActive(binding.info)
            inbox.atomic {
                inbox.saveState(binding.info.id,"model-retry",null)
                inbox.saveState(binding.info.id,"turn-status",JSONObject().put("state","running").toString())
            }
            listeners.forEach { it.running(binding.info.id) }
            workers.execute { turn(binding,signal,completion) }
        } catch(failure:Throwable) { finish(binding,signal,completion,failure,null) }
    }
    private fun turn(binding: Binding, signal: CancelSignal, completion: CompletableFuture<Unit>) {
        var failure:Throwable?=null;var result:String?=null
        var owned:ModelSession?=null
        var modelSession:ModelSession?=null
        var cleanupFailure:Throwable?=null
        var turnTools:HarnessTools?=null
        try {
            signal.ensureActive();host.checkActive(binding.info)
            val reused=synchronized(binding.lock){binding.retained}
            val model=reused?:host.openModel(binding.info).also{owned=it}
            modelSession=model
            binding.wholeTask=model.runsWholeTask
            owned?.let { inbox.state(binding.info.id,"model-continuation")?.let { raw ->
                val saved=JSONObject(raw)
                val owner=ModelBinding(saved.getString("provider"),saved.getString("model"),saved.getString("configuration"))
                if(owner==it.binding)it.importContinuation(ModelContinuation(owner,saved.getString("payload")))
            } }
            val rebuild= synchronized(binding.lock){binding.rebuildReason?.also{binding.rebuildReason=null}}
            if(rebuild!=null)host.observe(binding.info,"model.session_rebuilt",JSONObject().put("reason",rebuild))
            run {
                val tools=host.tools(binding.info,signal).also{turnTools=it}
                val progress=if(binding.info.role==SessionRole.worker) WorkerProgress() else null
                binding.progress=progress
                val durableTools=object:HarnessTools {
                    override fun declarations()=tools.declarations()
                    override fun prepare(calls:List<ToolCall>)=tools.prepare(calls)
                    override fun presentation(call:ToolCall)=tools.presentation(call)
                    override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult {
                        signal.ensureActive();host.checkActive(binding.info)
                        val intent=JSONObject().put("executionId",executionId).put("requestId",requestId).put("call",call.toJson()).put("phase","started")
                        synchronized(binding.lock) { inbox.saveState(binding.info.id,"tool-intent:${call.id}",intent.toString()) }
                        progress?.record(call.name)
                        host.observe(binding.info,"tool.started",JSONObject().put("executionId",executionId).put("requestId",requestId)
                            .put("call",call.toJson()))
                        val answer=tools.execute(call,executionId,requestId)
                        // Keep actual tool evidence even when its side effect triggered cancellation.
                        synchronized(binding.lock) { inbox.atomic {
                            persist(binding,ChatMessage(Role.TOOL,answer.text,toolCallId=call.id,images=answer.pictures),
                                "tool_result",executionId,call.id,requestId)
                            inbox.saveState(binding.info.id,"tool-intent:${call.id}",intent.put("phase","returned").put("succeeded",answer.succeeded).toString())
                        } }
                        progress?.record(call.name,answer)
                        host.observe(binding.info,"tool.completed",JSONObject().put("executionId",executionId).put("callId",call.id)
                            .put("succeeded",answer.succeeded).put("result",answer.text).put("errorCode",answer.errorCode))
                        return answer
                    }
                }
                var newTurn=true
                var stepSources=JSONArray()
                var cleanRoutingBatch=false
                var routed=false
                var batchSucceeded=true
                val hooks=object:HarnessHooks {
                    override fun beforeStep():List<ChatMessage> {
                        signal.ensureActive();host.checkActive(binding.info)
                        val read:List<SessionMessage>;val history:List<Pair<SessionMessage,CachedHistory>>
                        val sources:List<JSONObject>
                        synchronized(binding.lock) {
                            syncHistory(binding)
                            val firstStep=newTurn
                            if(firstStep) repairInterruptedCalls(binding, tools, signal)
                            val adopted=inbox.beginStepOrdered(binding.info.id,firstStep)
                            newTurn=false
                            read=adopted.map { it.second }
                            for((order,stored) in adopted) binding.history.append(order,stored,convertHistory(stored))
                            binding.history.requireComplete()
                            history=binding.history.projected.toList()
                            sources=binding.history.sources.toList()
                        }
                        cleanRoutingBatch=cleanRoutingBatch && read.isEmpty() && history.lastOrNull()?.second?.message?.role==Role.TOOL
                        if(read.isNotEmpty())command { listeners.forEach { it.inputsRead(binding.info.id,read.map { m->m.id }) } }.join()
                        signal.ensureActive()
                        val system=ChatMessage(Role.SYSTEM,host.systemPrompt(binding.info))
                        stepSources=JSONArray().put(DiagnosticMaterials.source(0,system,"session_system_prompt",binding.info.id))
                        // Only the part the session context selects is sent; the stored history stays whole.
                        val stored=history.map {it.second.message}
                        if (binding.context.trimsPictures) binding.pictures.schedule(stored)
                        val rendered=if (binding.context.trimsPictures) binding.pictureText.shorten(stored) else stored
                        val first=binding.context.start(rendered)
                        binding.context.prepare(rendered)
                        val preface=binding.context.preface(rendered)
                        val prefixOffset=if(preface!=null)1 else 0
                        if(preface!=null)stepSources.put(DiagnosticMaterials.source(1,preface,"context_summary",binding.info.id))
                        for(index in first until sources.size) {
                            val changed=rendered[index]!=stored[index]
                            val source=if(first==0&&preface==null&&!changed)sources[index]
                                else JSONObject(sources[index].toString()).put("messageIndex",index-first+1+prefixOffset)
                            if(changed)source.put("revision",DiagnosticMaterials.digest(rendered[index].toJson().toString()))
                            stepSources.put(source)
                        }
                        return buildList {
                            add(system)
                            if(preface!=null)add(preface)
                            addAll(binding.context.outgoing(rendered,first))
                        }
                    }
                    override fun diagnosticSourcesForStep(messages:List<ChatMessage>)=stepSources
                    override fun messageAppended(message:ChatMessage,kind:String,id:String,callId:String?) {
                        synchronized(binding.lock) { inbox.atomic {
                            persist(binding,message,kind,id,callId)
                            if(message.role==Role.ASSISTANT) {
                                val state=model.exportContinuation()
                                inbox.saveState(binding.info.id,"model-continuation",state?.let {
                                    JSONObject().put("provider",it.binding.provider).put("model",it.binding.model)
                                        .put("configuration",it.binding.configuration).put("payload",it.payload).toString()
                                })
                            }
                        } }
                    }
                    override fun beforeToolExecution():Boolean { signal.ensureActive();host.checkActive(binding.info);return true }
                    override fun onToolFinished(call:ToolCall,durationMs:Long,result:HarnessToolResult) {
                        batchSucceeded=batchSucceeded && result.succeeded
                        if(call.name=="orchestrator_route") {
                            val committed=confirmedRouting(result)
                            routed=routed || committed
                            batchSucceeded=batchSucceeded && committed
                        }
                    }
                    override fun afterToolBatch():ToolBatchControl {
                        cleanRoutingBatch=routed && batchSucceeded
                        routed=false
                        batchSucceeded=true
                        return ToolBatchControl()
                    }
                    override fun onFailed(message:String) { throw ModelFailure(ModelFailureKind.PROVIDER_FAILURE,message) }
                    override fun request(round:Int,attempt:Int,input:ModelInput) {
                        inbox.saveState(binding.info.id,"model-retry",null)
                        host.modelRequest(binding.info,input)
                    }
                    override fun onRetrying(attempt:Int,attempts:Int) {
                        val state=JSONObject().put("kind","model_transport").put("provider",model.binding.provider)
                            .put("attempt",attempt).put("maximumAttempts",attempts)
                            .put("since",com.mindtravel.reduction.plugin.harness.superagent.core.instantTime(java.time.Instant.now()))
                        inbox.saveState(binding.info.id,"model-retry",state.toString())
                        host.observe(binding.info,"model.retry",state)
                    }
                    override fun event(type:String,round:Int,data:JSONObject) {
                        host.observe(binding.info,type,JSONObject(data.toString()).put("round",round))
                    }
                }
                val policy=object:HarnessPolicy by tools.delivery {
                    // Every session role tells a model its undeclared tool does not exist, so it retries with a declared one.
                    override val correctionLimit=maxOf(tools.delivery.correctionLimit,UndeclaredToolCorrection.LIMIT)
                    override fun correction(failure:Exception)=tools.delivery.correction(failure) ?: UndeclaredToolCorrection.instruction(failure)
                    override val propagateFailures=true
                    override fun acceptEmptyCompletion()=binding.info.role==SessionRole.orchestrator && cleanRoutingBatch
                }
                result=ModelLoop(model,durableTools,hooks,policy=policy)
                    .run(ModelInput(emptyList(),emptyList(),requirement=policy.requirement,cancellation=signal))
                // A selecting session may have switched models during the turn.
                binding.wholeTask=model.runsWholeTask
            }
        } catch(error:Throwable) {
            failure=unwrap(error)
            // The next request of this session sends less; the person sees the reason and can simply continue.
            if(generateSequence(failure){it.cause}.take(8).any { it is com.mindtravel.reduction.runtime.api.ContextTooLongException })
                binding.context.tighten()
        }
        finally {
            turnTools?.let { tools -> runCatching { tools.release() }.onFailure { error ->
                if(failure==null && cleanupFailure==null) cleanupFailure=unwrap(error)
            } }
        }
        val effective=modelSession ?: if(failure!=null) synchronized(binding.lock){binding.retained} else null
        val keep=failure==null && cleanupFailure==null && !signal.isCancelled && !stopping.get() &&
            modelSession?.reusableAcrossTurns==true
        val closing=if(keep)null else effective
        if(keep) synchronized(binding.lock){binding.retained=modelSession}
        else effective?.let { model -> synchronized(binding.lock){
            if(binding.retained===model)binding.retained=null
            if(model.reusableAcrossTurns){
                binding.rebuildReason=when((failure as? ModelFailure)?.kind){
                    ModelFailureKind.CONTINUATION_MISMATCH->"history_changed"
                    ModelFailureKind.INCOMPLETE->"incomplete"
                    ModelFailureKind.PROVIDER_FAILURE->"connection_lost"
                    else->if(signal.isCancelled)"cancelled" else "session_failed"
                }
            }
        } }
        closing?.let { model->try{model.close()}catch(error:Throwable){cleanupFailure=unwrap(error)} }
        if(closing!=null)owned=closing
        try { control.execute {
            val closingFailure=cleanupFailure
            if(closingFailure==null)finish(binding,signal,completion,failure,result)
            else {
                val pending=PendingCleanup(requireNotNull(owned),signal,completion,failure,result)
                synchronized(binding.lock) { binding.cleanup=pending;binding.suspended=true }
                cleanupFailed(binding,closingFailure)
            }
        } }
        catch(error:Throwable) { completion.completeExceptionally(error) }
    }
    /** Failure is observable, but it is not an acknowledgement that the resource exited. */
    private fun cleanupFailed(binding:Binding,failure:Throwable) {
        val error=ModelFailure(ModelFailureKind.CLEANUP_FAILED,"Model cleanup has not confirmed resource release",failure)
        try { inbox.atomic {
            inbox.saveState(binding.info.id,"turn-status",JSONObject().put("state","failed").put("cleanupPending",true).toString())
            inbox.saveState(binding.info.id,"model-retry",null)
            val detail=runCatching{host.failureDetail(binding.info,error)}.getOrElse{error.javaClass.simpleName}
            inbox.saveState(binding.info.id,"last-error",JSONObject().put("type",error.javaClass.simpleName).put("message",detail.take(1000))
                .put("at",com.mindtravel.reduction.plugin.harness.superagent.core.instantTime(java.time.Instant.now())).toString())
        } } catch(recording:Throwable){error.addSuppressed(recording)}
        for(listener in listeners)try{listener.error(binding.info.id,error)}catch(notification:Throwable){error.addSuppressed(notification)}
        // Neither run nor idle is completed here. Every waiter retains the same physical barrier.
        shutdownResult.get()?.completeExceptionally(error)
    }
    /** A new explicit shutdown attempt retries only retained cleanup, never the inference or tools. */
    private fun retryCleanup(binding:Binding) {
        val pending=synchronized(binding.lock) {
            val value=binding.cleanup
            if(value==null || value.retrying)return
            value.retrying=true;value
        }
        try { workers.execute {
            val failure=try{pending.model.close();null}catch(error:Throwable){unwrap(error)}
            try { control.execute {
                synchronized(binding.lock) {
                    if(binding.cleanup!==pending)return@execute
                    pending.retrying=false
                    if(failure==null)binding.cleanup=null
                }
                if(failure!=null)cleanupFailed(binding,failure)
                else finish(binding,pending.signal,pending.completion,pending.failure,pending.result)
            } } catch(error:Throwable){shutdownResult.get()?.completeExceptionally(error)}
        } } catch(error:Throwable) {
            synchronized(binding.lock){pending.retrying=false}
            cleanupFailed(binding,error)
        }
    }
    /** Caller runs on workspace control after the model and tool scopes actually closed. */
    private fun finish(binding:Binding,signal:CancelSignal,completion:CompletableFuture<Unit>,failure:Throwable?,result:String?) {
        val cancelled=signal.isCancelled || failure is CancellationException
        var notificationFailure:Throwable?=null
        var terminalFailure=failure
        synchronized(binding.lock) {
            if(binding.run!==completion)return
            binding.run=null;binding.signal=null;binding.progress=null
            if(failure!=null || cancelled)binding.suspended=true
            if(result!=null)binding.lastText=result
            binding.wholeTurn=if(!binding.wholeTask)null
                else WholeTaskTurn(!cancelled && failure==null && !result.isNullOrBlank(),result.orEmpty())
        }
        try {
            try { inbox.atomic {
                inbox.saveState(binding.info.id,"turn-status",JSONObject().put("state",
                    if(cancelled)"interrupted" else if(failure!=null)"failed" else "completed").toString())
                inbox.saveState(binding.info.id,"model-retry",null)
                if(!cancelled && failure!=null) {
                    val detail=runCatching{host.failureDetail(binding.info,failure)}.getOrElse{failure.javaClass.simpleName}
                    inbox.saveState(binding.info.id,"last-error",JSONObject().put("type",failure.javaClass.simpleName)
                        .put("message",detail.take(1000)).put("at",com.mindtravel.reduction.plugin.harness.superagent.core.instantTime(java.time.Instant.now())).toString())
                } else if(!cancelled)inbox.saveState(binding.info.id,"last-error",null)
            } }
            catch(error:Throwable) {
                terminalFailure=error
                synchronized(binding.lock){binding.suspended=true}
            }
            val endedFailure=terminalFailure
            if(endedFailure!=null && !cancelled)listeners.forEach { it.error(binding.info.id,endedFailure) }
            if(result!=null && !cancelled && endedFailure==null)listeners.forEach { it.output(binding.info.id,result) }
            listeners.forEach { it.idle(binding.info.id,cancelled) }
        } catch(error:Throwable) { notificationFailure=error }
        finally {
            // whenIdle is physical quiescence, separate from the failure event.
            if(notificationFailure==null)completion.complete(Unit) else completion.completeExceptionally(notificationFailure)
        }
        synchronized(binding.lock) {
            if(!stopping.get() && !binding.suspended && terminalFailure==null)schedule(binding)
            if(!binding.scheduled && binding.run==null){
                if(notificationFailure==null)binding.idle.complete(Unit) else binding.idle.completeExceptionally(notificationFailure)
            }
        }
    }
    private fun convertHistory(stored: SessionMessage): CachedHistory {
        val message = decodeMessage(stored.message())
        val source = stored.source()
        return CachedHistory(message, DiagnosticMaterials.digest(message.toJson().toString()),
            source.optString("kind", "session_history"), source.optString("form"),
            source.optString("event"), if (source.has("requestId")) source.getString("requestId") else null)
    }
    /** Reads only history rows appended since the cached cursor and projects them once. */
    private fun syncHistory(binding: Binding) {
        val state = binding.history
        for ((order, stored) in inbox.historyAfter(binding.info.id, state.lastOrder)) {
            state.append(order, stored, convertHistory(stored))
        }
    }
    private fun persistedMessage(message:ChatMessage,kind:String,id:String,callId:String?=null,requestId:String?=null) =
        SessionMessage(id,encodeMessage(message),
            JSONObject().put("kind","native-session").put("event",kind).put("callId",callId).put("requestId",requestId))
    private fun persistMessage(binding:Binding,message:ChatMessage,kind:String,id:String,callId:String?=null,requestId:String?=null):SessionMessage? {
        val stored=persistedMessage(message,kind,id,callId,requestId)
        return if(synchronized(binding.lock){inbox.appendOnce(binding.info.id,"model:$kind:$id",stored)})stored else null
    }
    private fun persist(binding:Binding,message:ChatMessage,kind:String,id:String,callId:String?=null,requestId:String?=null):Boolean =
        persistMessage(binding,message,kind,id,callId,requestId)!=null
    /** No automatic retry of a previously emitted tool call without its durable result. */
    private fun repairInterruptedCalls(binding: Binding, tools: HarnessTools, signal: CancelSignal) {
        val state = binding.history
        var wrote = false
        val recoveredPictures = linkedMapOf<String, MutableList<ChatMessage>>()
        for (call in state.pendingCalls.values.toList()) {
            val raw = inbox.state(binding.info.id, "tool-intent:${call.id}")?.let(::JSONObject)
            val intent = raw?.let { SessionToolIntent(it.getString("executionId"), it.getString("requestId"), call) }
            val recovered = intent?.let { host.recoverToolResult(binding.info, it) }
            if (recovered != null) {
                val result = ChatMessage(Role.TOOL, recovered.text, toolCallId = call.id, images = recovered.pictures)
                inbox.atomic {
                    persistMessage(binding, result, "tool_result", intent!!.executionId, call.id, intent.requestId)
                    inbox.saveState(binding.info.id, "tool-intent:${call.id}", raw!!.put("phase", "recovered").put("succeeded", recovered.succeeded).toString())
                }
                wrote = true
                if (recovered.pictures.isNotEmpty()) recoveredPictures.getOrPut(intent!!.requestId) { mutableListOf() } += result
                host.observe(binding.info, "tool.recovered", JSONObject().put("executionId", intent!!.executionId).put("call", call.toJson()))
                continue
            }
            if (tools.repeatable(call)) {
                val retryIntent = intent ?: SessionToolIntent("retry-${call.id}", "recovery-${call.id}", call)
                val answer = runCatching {
                    signal.ensureActive();host.checkActive(binding.info)
                    tools.execute(call, retryIntent.executionId, retryIntent.requestId)
                }.getOrNull()
                if (answer != null) {
                    val result = ChatMessage(Role.TOOL, answer.text, toolCallId = call.id, images = answer.pictures)
                    inbox.atomic {
                        persistMessage(binding, result, "tool_result", retryIntent.executionId, call.id, retryIntent.requestId)
                        val intentState = (raw?.let { JSONObject(it.toString()) } ?: JSONObject()).put("phase", "retried").put("succeeded", answer.succeeded)
                        inbox.saveState(binding.info.id, "tool-intent:${call.id}", intentState.toString())
                    }
                    wrote = true
                    if (answer.pictures.isNotEmpty()) recoveredPictures.getOrPut(retryIntent.requestId) { mutableListOf() } += result
                    host.observe(binding.info, "tool.retried", JSONObject().put("executionId", retryIntent.executionId).put("call", call.toJson()))
                    continue
                }
            }
            if (persist(binding, ChatMessage(Role.TOOL,
                    "Previous execution was interrupted before a durable result was confirmed. The outcome is unknown. Inspect actual state and receipts (read back actual state) before deciding whether to retry; do not automatically repeat this call.", toolCallId = call.id),
                    "tool_interrupted", call.id, call.id)) wrote = true
            host.observe(binding.info, "tool.unconfirmed", JSONObject().put("call", call.toJson()))
        }
        var assembled = false
        for (request in (state.pendingPictureRequests + recoveredPictures.keys).distinct()) {
            val images = if (request in recoveredPictures) recoveredPictures.getValue(request).flatMap { it.images }
                else state.pictures[request].orEmpty().flatMap { it.second.message.images }
            if (images.isEmpty()) continue
            if (persistMessage(binding, ChatMessage(Role.USER, "［程序补充，不是用户说的话］已确认工具回执中的画面：" + images.joinToString("、") { it.name }, images = images),
                    "tool_picture_assembly", "$request/pictures") != null) assembled = true
        }
        if (wrote || assembled) syncHistory(binding)
    }
    fun shutdown():CompletableFuture<Unit> {
        val result=CompletableFuture<Unit>()
        while(true) {
            val previous=shutdownResult.get()
            if(previous!=null && !previous.isCompletedExceptionally)return previous
            if(shutdownResult.compareAndSet(previous,result))break
        }
        stopping.set(true)
        summaryCancel.cancel()
        bindings.values.forEach { cancel(it.info.id,true) }
        command {
            bindings.values.forEach(::retryCleanup)
            bindings.values.map { it.idle }
        }.thenCompose { active ->
            CompletableFuture.allOf(*active.toTypedArray()).thenApply { Unit }
        }.thenCompose {
            command { bindings.values.toList() }.thenCompose { active ->
                val closings=active.map(::closeRetained)
                CompletableFuture.allOf(*closings.toTypedArray()).thenApply { Unit }
            }
        }.whenComplete { _,failure->if(failure==null)result.complete(Unit)else result.completeExceptionally(failure) }
        return result
    }
    override fun close() {
        val stopped=shutdown()
        check(stopped.isDone || Thread.currentThread()!==controlThread.get()) { "Await session shutdown before closing on the control thread" }
        stopped.join()
        if(ownsWorkers){workers.shutdown();check(workers.awaitTermination(10,TimeUnit.SECONDS)){"Model session worker did not stop"}}
        bindings.values.forEach { runCatching { it.context.close() } }
        bindings.values.forEach { delivery.dispose(it.target) };bindings.clear()
    }
    private fun <T> command(action:()->T):CompletableFuture<T> {
        val result=CompletableFuture<T>()
        try { control.execute {
            controlThread.compareAndSet(null,Thread.currentThread())
            try {result.complete(action())}catch(error:Throwable){result.completeExceptionally(error)}
        } }
        catch(error:Throwable){result.completeExceptionally(error)}
        return result
    }
    private fun unwrap(error:Throwable):Throwable=if(error is CompletionException && error.cause!=null)unwrap(error.cause!!)else error
}

private const val SUMMARY_STATE_KEY = "context-summary"

private fun confirmedRouting(result:HarnessToolResult):Boolean {
    if(!result.succeeded)return false
    return runCatching {
        val decisions=JSONObject(result.text).getJSONArray("results")
        decisions.length()>0 && (0 until decisions.length()).all { index->
            val row=decisions.getJSONObject(index)
            !row.has("refused") && (row.has("decision") || row.optString("kind")=="attach" && row.has("ticket"))
        }
    }.getOrDefault(false)
}

/** Stable native history format, including image bytes, distinct from provider wire encoding. */
internal fun encodeMessage(message:ChatMessage):JSONObject = JSONObject().put("role",message.role.wire)
    .put("content",message.content?:JSONObject.NULL).put("toolCalls",JSONArray(message.toolCalls.map { JSONObject().put("id",it.id).put("name",it.name).put("arguments",it.arguments) }))
    .put("toolCallId",message.toolCallId?:JSONObject.NULL)
    .put("images",JSONArray(message.images.map { JSONObject().put("name",it.name).put("mediaType",it.mediaType).put("base64",it.base64) }))
internal fun decodeMessage(json:JSONObject):ChatMessage {
    val calls=json.optJSONArray("toolCalls")?:JSONArray()
    val images=json.optJSONArray("images")?:JSONArray()
    return ChatMessage(Role.fromWire(json.getString("role")),if(json.isNull("content"))null else json.getString("content"),
        (0 until calls.length()).map { calls.getJSONObject(it).let { c->ToolCall(c.getString("id"),c.getString("name"),c.getString("arguments")) } },
        if(json.isNull("toolCallId"))null else json.getString("toolCallId"),
        (0 until images.length()).map { images.getJSONObject(it).let { i->ChatImage(i.getString("name"),i.getString("mediaType"),i.getString("base64")) } })
}
