package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.journal.TurnReplay
import com.mindtravel.reduction.core.settings.*
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.core.tool.ToolProblem
import com.mindtravel.reduction.core.workflow.ChiefAttachment
import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.data.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.diagnostics.DiagnosticContext
import com.mindtravel.reduction.feature.chat.data.CardRepository
import com.mindtravel.reduction.harness.loop.*
import com.mindtravel.reduction.model.chat.*
import com.mindtravel.reduction.personal.*
import com.mindtravel.reduction.superagent.app.*
import com.mindtravel.reduction.superagent.assistant.*
import com.mindtravel.reduction.superagent.core.*
import com.mindtravel.reduction.superagent.executor.*
import com.mindtravel.reduction.superagent.policy.RoleModel
import com.mindtravel.reduction.superagent.session.*
import com.mindtravel.reduction.superagent.sources.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.*
import java.util.concurrent.Executor as IoExecutor

/** A Desktop-owned mount identity, including the original conversation's library. */
data class DesktopWorkspaceBinding(val project:String,val workspace:AssistantWorkspaceRef,val root:File,val libraryId:String,
    val authorizationId:String=workspace.bindingId,
    val stateDirectoryName:String=key("desktop-superagent",libraryId,workspace.id,workspace.bindingId)) {
    init {
        require(project.isNotBlank() && libraryId.isNotBlank() && authorizationId.isNotBlank());require(root.isAbsolute)
        require(Regex("[a-f0-9]{32}").matches(stateDirectoryName)) { "Invalid workspace state directory identity" }
    }
}

/** Concrete native assembly. All platform authority is supplied by Desktop, never discovered globally. */
class SuperAgentWorkspaceHost(
    val binding:DesktopWorkspaceBinding,
    private val settings:()->AppSettings,
    private val grants:()->WorkspaceGrant,
    private val checkCurrent:(DesktopWorkspaceBinding)->Unit,
    private val originalStore:PersonalStore,
    private val ingress:AssistantIngressHost,
    private val gateway:ChatGateway,
    private val cards:CardRepository,
    private val files:CardFiles,
    private val cardSources:CardSources,
    private val protectedRoots:List<File>,
    private val conversation:(WorkspaceRuntime)->SourceChannel,
    private val prompt:(WorkspaceRuntime,SessionInfo)->String,
    private val orchestrationTools:(WorkspaceRuntime,SessionInfo,CancelSignal)->HarnessTools,
    private val commandAccess:(WorkspaceRuntime,WorkspaceCommandRequest)->WorkspaceCommandAccess,
    private val io:IoExecutor,
    private val workerEnvironment:Map<String,String>,
    private val jobs:WorkerJobs?,
    private val children:WorkerChildren?,
    private val diagnostic:(SessionInfo)->DiagnosticContext,
    private val observation:(SessionInfo?,String,JSONObject)->Unit,
    private val validateImText:(String)->String,
    private val enableShellJobs: Boolean = false,
    private val enableSubagents: Boolean = false
) : WorkspaceRuntimeHost {
    private val root=binding.root.toPath().toRealPath().toFile()
    private val cardScope=cards.cardWriteScope()
    private val personalCards=grants().usePersonalCards
    private val policy=WorkspaceCardPolicy(binding.project,root,settings,cardSources,protectedRoots,grants)
    private val modelSecrets=ConcurrentHashMap.newKeySet<String>()
    private val executionPaths=ConcurrentHashMap<String,String>()
    private val executionFiles=ConcurrentHashMap<String,File>()
    @Volatile private var owner:WorkspaceRuntime?=null
    @Volatile private var conversationChannel:SourceChannel?=null
    private var shellJobs: SuperAgentShellJobs? = null
    private var subagents: SuperAgentChildren? = null

    override fun checkWorkspace(workspace:AssistantWorkspaceRef) {
        require(workspace==binding.workspace) { "Workspace identity does not match this host" }
        checkCurrent(binding)
        check(originalStore.libraryId.value==binding.libraryId) { "Original conversation library changed" }
        check(cards.cardWriteScope()==cardScope && grants().usePersonalCards==personalCards) { "Card library binding changed" }
        policy.requireBinding()
        check(root.toPath().toRealPath()==binding.root.toPath().toRealPath()) { "Workspace path changed" }
    }
    override fun openDatabase(file:File)=JdbcSqliteDatabase(file)

    /** The source owner authenticates the caller; this layer additionally checks the actual injected library. */
    val assistantIngress:AssistantIngressHost=object:AssistantIngressHost {
        override fun <T> withAuthorizedMessage(workspace:AssistantWorkspaceRef,reference:AssistantMessageRef,accept:(PersistedAssistantMessage)->T):T {
            checkWorkspace(workspace)
            require(reference.libraryId==binding.libraryId && reference.conversationId==CONVERSATION) { "Original conversation identity mismatch" }
            return ingress.withAuthorizedMessage(workspace,reference) { saved->
                checkWorkspace(workspace)
                originalStore.transaction {
                    check(libraryId.value==reference.libraryId) { "Original library changed" }
                    val actual=requireNotNull(message(MessageId(reference.messageId))) { "Original user message is missing" }
                    require(saved.ref==reference && saved.role==AssistantMessageRole.USER && actual.role=="user" &&
                        actual.at==saved.atMillis && actual.content==saved.text &&
                        actual.attachments.map { AssistantOriginal(it.id.value,it.filename,it.mediaType,it.content.value) }==saved.originals) {
                        "Authenticated source snapshot differs from the persisted user message"
                    }
                    accept(saved).also { checkWorkspace(workspace) }
                }
            }
        }
    }

    private fun selectedModel(runtime:WorkspaceRuntime?,role:SessionRole):RoleModelProfile {
        val config=settings().roleModels
        val current=if(role==SessionRole.orchestrator)config.chief else config.staff
        val override=runtime?.store?.settings()?.let { if(role==SessionRole.orchestrator)it.eval.model else it.executor.model }
        return override?.let { ModelSelections.select(current,it.provider,it.model,it.reasoningEffort) } ?: current
    }
    /** Local preflight only: no temporary settings write, session creation or provider request. */
    fun validateRoleModel(runtime:WorkspaceRuntime,role:SessionRole,candidate:RoleModel) {
        checkWorkspace(runtime.config.workspace)
        check(owner==null || owner===runtime) { "Model validation targets another runtime" }
        val roles=settings().roleModels
        val configured=if(role==SessionRole.orchestrator)roles.chief else roles.staff
        val selected=ModelSelections.select(configured,candidate.provider,candidate.model,candidate.reasoningEffort)
        check(!selected.missingApi()) { "Workspace model is not configured: "+ModelProfileResolver.resolve(selected).reason }
        ModelPlugins.checkBinding(selected.plugin).invoke()
    }

    /** Public local model facts come from the shared model module. */
    fun modelsView(provider:String?=null):JSONObject {
        checkWorkspace(binding.workspace)
        val roles=settings().roleModels
        return ModelSelections.catalog(linkedMapOf("orchestrator" to roles.chief,"worker" to roles.staff),provider)
    }
    override fun configured()= !selectedModel(owner,SessionRole.orchestrator).missingApi() && !selectedModel(owner,SessionRole.worker).missingApi()

    private fun ticket(runtime:WorkspaceRuntime,info:SessionInfo):Ticket? {
        checkWorkspace(runtime.config.workspace)
        if(info.role==SessionRole.orchestrator) {
            require(info.id==runtime.masterId && executionFile(info.directory)==runtime.config.stateDirectory.canonicalFile) { "Invalid orchestrator session binding" }
            return null
        }
        val child = subagents?.binding(info.id)
        child?.authorize?.invoke()
        val value=requireNotNull(ticketOfSession(child?.root ?: info.id)?.let(runtime.store.tickets::get)) { "Worker has no persisted Ticket" }
        if (child != null) check(liveTicket(value) && latestAssignment(value)?.id==child.assignment) { "Subagent assignment ended or changed" }
        require(value.execution?.directory?.let(::executionFile)==executionFile(info.directory)) { "Worker directory differs from Ticket" }
        check(value.ended?.by!="human") { "Ticket was stopped by a person" }
        return value
    }
    override fun modelHost(runtime:WorkspaceRuntime):NativeSessionsHost {
        check(owner==null || owner===runtime) { "One host cannot own multiple runtimes" };owner=runtime
        return object:NativeSessionsHost {
            override fun checkActive(info:SessionInfo) { ticket(runtime,info) }
            override fun systemPrompt(info:SessionInfo): String =
                if (subagents?.binding(info.id)==null) prompt(runtime,info)
                else "Complete the delegated task in this workspace using the granted tools. Give the parent agent your findings in the final message."
            override fun failureDetail(info:SessionInfo,failure:Throwable):String {
                runCatching { settings().roleModels }.getOrNull()?.let { roles->
                    listOf(roles.assistant,roles.chief,roles.staff).flatMap{it.apis.values}.map{it.key}.filter{it.isNotBlank()}.forEach(modelSecrets::add)
                }
                // Reuse Reduction's existing public transcript redactor; never expose unredacted provider text.
                return (listOf("")+modelSecrets.sortedByDescending(String::length)).fold(failure.message ?: failure.javaClass.simpleName) { text,key->
                    TurnReplay.Redactor(key).safe(text) as String
                }
            }
            override fun openModel(info:SessionInfo):ModelSession {
                ticket(runtime,info)
                return SelectingModelSession({selectedModel(runtime,info.role)}, { selected->
                    check(!selected.missingApi()) { "Role model is not configured: "+ModelProfileResolver.resolve(selected).reason }
                    val api=selected.api();val context=diagnostic(info)
                    api?.key?.takeIf{it.isNotBlank()}?.let(modelSecrets::add)
                    context.registerSecrets(api?.key.orEmpty())
                    val request=ChatRequest(api?.key.orEmpty(),selected.model(),emptyList(),emptyList(),modelPlugin=selected.plugin,
                        apiBase=api?.baseUrl.orEmpty(),toolLifetime=ToolLifetime.Run(),
                        pluginOptions=api?.pluginOptions ?: ModelPluginOptions(),diagnostic=context)
                    val model=gateway.openModelSession(request)
                    object:ModelSession by model {
                        override fun stream(input:ModelInput,emit:(ChatStreamEvent)->Unit)=
                            model.stream(input.copy(diagnostic=context),emit)
                    }
                }, {ticket(runtime,info)})
            }
            override fun tools(info:SessionInfo,cancellation:CancelSignal):HarnessTools=boundTools(runtime,info,cancellation)
            override fun recoverToolResult(info:SessionInfo,intent:SessionToolIntent):HarnessToolResult? {
                ticket(runtime,info)
                val value=runtime.store.get(RECEIPT+intent.executionId) as? JSONObject ?: return null
                require(value.getJSONObject("identity").similar(receiptIdentity(info,intent))) { "Tool receipt belongs to a different invocation" }
                val result=value.getJSONObject("result")
                val images=result.getJSONArray("pictures")
                return HarnessToolResult(result.getString("text"),result.getBoolean("succeeded"),result.nullable("errorCode"),
                    (0 until images.length()).map { images.getJSONObject(it).let { image->ChatImage(image.getString("name"),image.getString("mediaType"),image.getString("base64")) } },
                    result.nullable("notificationProject"),result.nullable("completion"),result.nullable("correction")?.let(::IllegalStateException))
            }
            override fun observe(info:SessionInfo,type:String,data:JSONObject)=observation(info,type,JSONObject(data.toString()))
            override fun modelRequest(info:SessionInfo,input:ModelInput) {
                observation(info,"model.request",JSONObject().put("requestId",input.diagnosticRequestId)
                    .put("sources",input.diagnosticSources).put("messages",input.messages.size).put("tools",JSONArray(input.tools.map{it.name})))
            }
        }
    }

    private fun boundTools(runtime:WorkspaceRuntime,info:SessionInfo,cancel:CancelSignal):HarnessTools {
        val initial=ticket(runtime,info);val assignment=initial?.let(::latestAssignment)?.id
        val main=info.role==SessionRole.orchestrator
        val child=subagents?.binding(info.id)
        val childService=if(main) null else subagents
        val managedJobs = shellJobs
        fun roleGrants()=grants().let { if(main)it.copy(card=it.card.intersect(setOf("read"))) else it }
        fun assignmentActive() {
            runtime.lifetime.ensureActive()
            val current=ticket(runtime,info)
            check(current==null || liveTicket(current) && latestAssignment(current)?.id==assignment) { "Assignment ended or was replaced" }
        }
        fun active() { cancel.ensureActive(); assignmentActive() }
        val core=if(child==null)orchestrationTools(runtime,info,cancel) else object:HarnessTools {
            override fun declarations()=emptyList<ToolSpec>()
            override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult = error("Subagents have no orchestration tools")
        }
        var native:SuperAgentWorkspaceTools?=null
        var materials:SuperAgentShellMaterials?=null
        var materialKey:String?=null
        val currentCall=ThreadLocal<SessionToolIntent>()
        fun nativeTools(snapshot: SuperAgentShellMaterials, signal: CancelSignal, check: () -> Unit, folder: File,
                        outcome: (SuperAgentToolInvocation, ToolExecution, List<SuperAgentCardSnapshot>, List<ChatImage>) -> Unit): SuperAgentWorkspaceTools {
            val execution=if(main)File(runtime.config.stateDirectory,"orchestrator-work") else executionFile(info.directory)
            Files.createDirectories(execution.toPath())
            return SuperAgentWorkspaceTools(binding.project,root,execution,settings,::roleGrants,signal,check,cards,files,cardSources,
                protectedRoots+runtime.config.stateDirectory,snapshot,recordOutcome=outcome,privateToolDirectory=folder,
                shellEnvironment={environmentVariables(runtime,ticket(runtime,info))})
        }
        fun recordNative(caller: SessionToolIntent, invocation: SuperAgentToolInvocation, result: ToolExecution,
                         snapshots: List<SuperAgentCardSnapshot>, pictures: List<ChatImage>, folder: File) {
            val exact=if(caller.executionId==invocation.executionId)caller else SessionToolIntent(invocation.executionId,invocation.requestId,
                ToolCall(invocation.callId,invocation.tool,JSONObject().put("nestedIn",caller.executionId).toString()))
            persistReceipt(runtime,info,exact,HarnessToolResult(result.text,result.status==ToolExecution.Status.SUCCEEDED,
                result.errorCode,pictures),JSONArray(snapshots.map { JSONObject().put("id",it.id).put("title",it.title).put("sha256",it.sha256).put("packageRevision",it.packageRevision) }),
                JSONArray(result.receipts.map { JSONObject().put("kind",it.kind).put("ref",it.ref).put("revision",it.revision).put("cardTitle",it.cardTitle) }),folder)
        }
        fun native():SuperAgentWorkspaceTools {
            active()
            val triggers=materialTriggers(runtime,info)
            val sourceVersions=originalStore.transaction {
                check(libraryId.value==binding.libraryId) { "Original conversation library changed" }
                triggers.map { trigger->
                    val saved=(trigger.meta["originMessageId"] as? String)?.let{message(MessageId(it))}
                    if(saved==null)"absent" else key(saved.role,saved.at.toString(),saved.content,
                        JSONArray(saved.attachments.map{listOf(it.id.value,it.filename,it.mediaType,it.content.value)}).toString())
                }
            }
            val snapshotKey=key(*(triggers.map{it.toJson().toString()}+sourceVersions).toTypedArray())
            if(native==null || materialKey!=snapshotKey) {
                val objects=File(runtime.config.stateDirectory,"originals")
                val snapshot=JSONArray()
                for(trigger in triggers) {
                    captureOriginal(runtime,trigger,objects,::active,required=!main).forEach { snapshot.put(it) }
                }
                val frozen = SuperAgentShellMaterials(objects,JSONObject().put("chatAttachments",snapshot))
                val folder = toolDirectory(runtime,info)
                native=nativeTools(frozen,cancel,::active,folder) { invocation,result,snapshots,pictures ->
                    recordNative(requireNotNull(currentCall.get()),invocation,result,snapshots,pictures,folder)
                }
                materials=frozen
                materialKey=snapshotKey
            }
            return requireNotNull(native)
        }
        fun extraSpecs(): List<ToolSpec> =
            (if (managedJobs==null) emptyList() else JOB_TOOLS).plus(if (childService==null) emptyList() else CHILD_TOOLS)
                .filter { roleGrants().permitsTool(it.name) }
        fun record(intent: SessionToolIntent, answer: HarnessToolResult) =
            persistReceipt(runtime,info,intent,answer,JSONArray(),JSONArray())
        fun runShell(intent: SessionToolIntent): HarnessToolResult {
            val args = JSONObject(intent.call.arguments)
            require(args.keySet().all { it in setOf("command","summary","timeoutSeconds","run_in_background") })
            val explicit = args.opt("run_in_background") ?: false
            val foregroundLimit = if(child==null) 5 else 60
            val duration = args.opt("timeoutSeconds") ?: foregroundLimit
            require(explicit is Boolean && duration is Int && duration in 1..(if(child==null)30 else 60))
            val command = args.getString("command")
            require(command.isNotBlank() && command.length <= 32768)
            native()
            val frozen = requireNotNull(materials)
            val startingGrant = roleGrants()
            fun authorized() {
                assignmentActive()
                if (roleGrants() != startingGrant || !startingGrant.permitsTool("shell") || !startingGrant.permitsTool("bash"))
                    throw ToolProblem("permission","Shell job authorization changed")
            }
            val id = key("native-shell-job",intent.executionId)
            val folder = File(toolDirectory(runtime,info),"jobs/$id")
            val nativeCall = intent.call.copy(arguments=JSONObject().put("command",command).toString())
            return checkNotNull(managedJobs).start(id,info.id,assignment,args.optString("summary").ifBlank { command.lineSequence().first().take(120) },
                if (explicit) 0L else minOf(duration,foregroundLimit)*1000L,cancel,::authorized,{ record(intent,it) },
                { view -> runtime.sessions.prompt(info.id,"shell-job:$id","Shell job $id ended.\n$view",DeliveryMode.Steer,authorize=::authorized) }
            ) { signal, started ->
                val adapter = nativeTools(frozen,signal,::authorized,folder) { invocation,result,snapshots,pictures ->
                    if (invocation.executionId != intent.executionId) recordNative(intent,invocation,result,snapshots,pictures,folder)
                }
                adapter.bindShellJob(started,diagnostic(info).child("shell.job",
                    JSONObject().put("executionCallId",intent.executionId).put("jobId",id)))
                adapter.execute(nativeCall,intent.executionId,intent.requestId)
            }
        }
        fun jobTool(call: ToolCall): HarnessToolResult {
            val registry = checkNotNull(managedJobs)
            val args = JSONObject(call.arguments)
            return try {
                val answer = when (call.name) {
                    "job_list" -> registry.listVisible(info.id,assignment)
                    "job_kill" -> registry.requestKill(args.getString("job_id"),info.id,assignment)
                    "job_output" -> {
                        val millis = args.opt("timeout_ms") ?: 5000
                        require(millis is Int && millis in 0..5000)
                        registry.output(args.getString("job_id"),info.id,assignment,
                            if (args.optBoolean("wait")) millis.toLong() else 0L,cancel)
                    }
                    else -> error("Unknown job tool")
                }
                HarnessToolResult(answer,true)
            } catch (error: ToolProblem) {
                HarnessToolResult(error.message.orEmpty(),false,error.code)
            }
        }
        fun childTool(intent: SessionToolIntent): HarnessToolResult {
            val service=checkNotNull(childService)
            val args=JSONObject(intent.call.arguments)
            return try {
                val answer=when(intent.call.name) {
                    "subagent" -> {
                        val task=args.getString("task")
                        val title=args.optString("title").ifBlank { task.lineSequence().first().take(80) }
                        require(task.isNotBlank() && task.length<=32_768 && title.length<=120)
                        val grant=roleGrants()
                        service.launch("subagent-"+key("native-child",intent.executionId),info,child?.root ?: info.id,
                            requireNotNull(assignment),title,task,cancel) {
                            assignmentActive()
                            if(roleGrants()!=grant || !grant.permitsTool("subagent"))
                                throw ToolProblem("permission","Subagent authorization changed")
                        }
                    }
                    "list_agents" -> service.visible(info.id,assignment)
                    "send_message" -> {
                        val text=args.getString("message")
                        require(text.isNotBlank() && text.length<=32_768)
                        service.send(info.id,assignment,args.getString("agent_id"),intent.executionId,text,cancel)
                    }
                    "interrupt_agent" -> service.interrupt(info.id,assignment,args.getString("agent_id"))
                    else -> error("Unknown subagent tool")
                }
                HarnessToolResult(answer,true)
            } catch (failure: ToolProblem) {
                HarnessToolResult(failure.message.orEmpty(),false,failure.code)
            }
        }
        return object:HarnessTools {
            private fun parts()=listOf(core,native()).also { all->
                val names=all.flatMap{it.declarations()}.map{it.name}
                require(names.size==names.distinct().size) { "Core and native tool declarations collide" }
            }
            override fun declarations():List<ToolSpec> {
                active();val all=parts()
                val nativeSpecs=all[1].declarations().filter{!main || it.name in MAIN_NATIVE_TOOLS}.map { spec->
                    if(managedJobs!=null && spec.name=="shell") spec.copy(
                        description=spec.description.substringBefore("命令默认限时")+"长命令会转为后台作业。卡片 CLI 遵从当前工作区授权。",
                        parameters=spec.parameters.map { if(it.name=="timeoutSeconds")it.copy(required=false,
                            description="前台等待秒数，最多 ${if(child==null)5 else 60} 秒。") else it }+
                            ToolParam("run_in_background","沙箱就绪后立即返回作业 ID。",false,jsonType=JsonType.Boolean))
                    else if(main && spec.name=="shell")spec.copy(
                        description=spec.description.substringBefore("命令默认限时")+"主会话禁止运行 sleep；每次必须明确指定 1 至 30 秒的 timeoutSeconds。卡片 CLI 仅可读取。",
                        parameters=spec.parameters.map { if(it.name=="timeoutSeconds")it.copy(required=true,description="主会话必须明确指定 1 至 30 秒。") else it })
                    else spec
                }
                return all[0].declarations()+nativeSpecs+extraSpecs()
            }
            override fun prepare(calls:List<ToolCall>) {
                validateModelCalls(calls,declarations(),ToolRequirement.AUTO)
                for(owner in parts()) {
                    val names=owner.declarations().map{it.name}.toSet()
                    owner.prepare(calls.filter{it.name in names && !(managedJobs!=null && it.name=="shell")})
                }
            }
            override fun presentation(call:ToolCall)=if(extraSpecs().any{it.name==call.name}) ToolPresentation(call.name,false)
                else parts().single { owner->owner.declarations().any{it.name==call.name} }.presentation(call)
            override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult {
                active();val intent=SessionToolIntent(executionId,requestId,call)
                check(runtime.store.get(RECEIPT+executionId)==null) { "Tool execution already has a durable receipt; recover it instead" }
                if(extraSpecs().any{it.name==call.name}) {
                    val blocked=if(main)mainRefusal(call,managed=true) else null
                    return (when {
                        blocked!=null -> HarnessToolResult(blocked,false,"permission")
                        JOB_TOOLS.any { it.name==call.name } -> jobTool(call)
                        else -> childTool(intent)
                    }).also { record(intent,it) }
                }
                val target=parts().single { owner->owner.declarations().any{it.name==call.name} }
                if(main && target!==core)mainRefusal(call,managedJobs!=null)?.let { reason->
                    val denied=HarnessToolResult(reason,false,"permission")
                    persistReceipt(runtime,info,intent,denied,JSONArray(),JSONArray())
                    return denied
                }
                if(managedJobs!=null && call.name=="shell" && target!==core)return runShell(intent)
                currentCall.set(intent)
                try {
                    val result=target.execute(call,executionId,requestId)
                    if(target===core)persistReceipt(runtime,info,intent,result,JSONArray(),JSONArray())
                    return result
                } finally { currentCall.remove() }
            }
        }
    }
    private fun receiptIdentity(info:SessionInfo,intent:SessionToolIntent)=JSONObject().put("libraryId",binding.libraryId)
        .put("workspaceId",binding.workspace.id).put("workspaceBinding",binding.workspace.bindingId).put("root",root.path)
        .put("sessionId",info.id).put("directory",executionFile(info.directory).path).put("role",info.role.name)
        .put("executionId",intent.executionId).put("requestId",intent.requestId).put("call",intent.call.toJson())
    private fun persistReceipt(runtime:WorkspaceRuntime,info:SessionInfo,intent:SessionToolIntent,result:HarnessToolResult,
                               snapshots:JSONArray,proofs:JSONArray,folder:File=toolDirectory(runtime,info)) {
        // A late cancellation must not erase the completed side effect's independently committed receipt.
        val record=JSONObject().put("identity",receiptIdentity(info,intent)).put("snapshots",snapshots).put("proofs",proofs)
            .put("toolDirectory",folder.canonicalPath)
            .put("result",JSONObject().put("text",result.text).put("succeeded",result.succeeded).put("errorCode",result.errorCode)
                .put("notificationProject",result.notificationProject).put("completion",result.completion).put("correction",result.correction?.message)
                .put("pictures",JSONArray(result.pictures.map{JSONObject().put("name",it.name).put("mediaType",it.mediaType).put("base64",it.base64)})))
        runtime.store.atomic {
            val previous=runtime.store.get(RECEIPT+intent.executionId)
            check(previous==null || previous is JSONObject && previous.similar(record)) { "Conflicting durable tool receipt" }
            if(previous==null)runtime.store.set(RECEIPT+intent.executionId,record)
        }
    }
    private fun materialTriggers(runtime:WorkspaceRuntime,info:SessionInfo):List<Trigger> {
        val ticket=ticket(runtime,info)
        return if(ticket==null)runtime.store.read.recentTriggers(limit=50).filter{it.source==AssistantIngress.SOURCE}
        else (ticket.origin.triggerIds+ticket.inputs.mapNotNull{it.triggerId}).distinct().mapNotNull(runtime.store.triggers::get)
            .filter{it.source==AssistantIngress.SOURCE}
    }
    private fun captureOriginal(runtime:WorkspaceRuntime,trigger:Trigger,objects:File,active:()->Unit,required:Boolean):List<JSONObject> {
        require(validMeta(trigger.meta)) { "Material Trigger belongs to another workspace" }
        val reference=AssistantMessageRef(binding.libraryId,CONVERSATION,trigger.meta["originMessageId"] as String)
        active()
        // Checking absence and validating the immutable cache share a personal-store snapshot.
        // A present message always goes through the authenticated source path below.
        val frozen=originalStore.transaction {
            check(libraryId.value==binding.libraryId) { "Original conversation library changed" }
            if(message(MessageId(reference.messageId))!=null)null else {
                val saved=runtime.store.get("native-material:"+trigger.id)
                if(saved==null) {
                    check(!required) { "Required chat material was cleared before its original was frozen" }
                    emptyList<JSONObject>()
                } else {
                    require(saved is JSONObject) { "Frozen material snapshot is invalid" }
                    verifiedFrozenOriginal(trigger,reference,saved,objects)
                }
            }
        }
        if(frozen!=null) {
            active()
            return frozen
        }
        return assistantIngress.withAuthorizedMessage(binding.workspace,reference) { original->
            require(trigger.text==original.text && trigger.at==instantTime(java.time.Instant.ofEpochMilli(original.atMillis))) { "Material source message changed" }
            val expected=original.originals.map{linkedMapOf("id" to it.id,"name" to it.name,"mediaType" to it.mediaType,"sha256" to it.sha256)}
            require(JSONObject(mapOf("files" to trigger.meta["attachments"])).similar(JSONObject(mapOf("files" to expected)))) { "Material attachment manifest changed" }
            val origin=ChiefDispatchOrigin(reference.messageId,original.atMillis,original.originals.map { ChiefAttachment(it.id,it.name,it.mediaType,it.sha256) },
                libraryId=reference.libraryId,conversationId=reference.conversationId)
            val array=WorkspaceChatAttachments(originalStore).capture(origin,objects,active)
            val snapshot=JSONObject().put("libraryId",binding.libraryId).put("workspaceId",binding.workspace.id)
                .put("workspaceBinding",binding.workspace.bindingId).put("triggerId",trigger.id).put("messageId",reference.messageId)
                .put("at",original.atMillis).put("textDigest",key(original.text)).put("chatAttachments",array)
            runtime.store.atomic {
                active()
                val saved=runtime.store.get("native-material:"+trigger.id)
                require(saved==null || saved is JSONObject && saved.similar(snapshot)) { "Persisted material snapshot differs from its original message" }
                if(saved==null)runtime.store.set("native-material:"+trigger.id,snapshot)
            }
            (0 until array.length()).map{array.getJSONObject(it)}
        }
    }

    private fun verifiedFrozenOriginal(trigger:Trigger,reference:AssistantMessageRef,saved:JSONObject,objects:File):List<JSONObject> {
        fun integer(value:JSONObject,name:String):Long {
            val raw=value.get(name)
            require(raw is Int || raw is Long) { "Frozen material $name is not an integer" }
            return (raw as Number).toLong()
        }
        require(trigger.source==AssistantIngress.SOURCE && trigger.id==AssistantIngress.triggerId(reference) &&
            trigger.threads==listOf(AssistantIngress.thread(reference))) { "Frozen material Trigger identity mismatch" }
        require(saved.getString("libraryId")==binding.libraryId && saved.getString("workspaceId")==binding.workspace.id &&
            saved.getString("workspaceBinding")==binding.workspace.bindingId && saved.getString("triggerId")==trigger.id &&
            saved.getString("messageId")==reference.messageId && saved.getString("textDigest")==key(trigger.text)) { "Frozen material source identity mismatch" }
        val at=integer(saved,"at")
        val channel=requireNotNull(trigger.channel) { "Frozen material source channel is missing" }
        require(channel.source==AssistantIngress.SOURCE && channel.thread==AssistantIngress.thread(reference).id &&
            channel.address["libraryId"]==reference.libraryId && channel.address["conversationId"]==reference.conversationId &&
            channel.address["originMessageId"]==reference.messageId && channel.address["originAt"]==at.toString() &&
            trigger.at==instantTime(java.time.Instant.ofEpochMilli(at))) { "Frozen material source time or conversation mismatch" }
        val expected=JSONObject(mapOf("attachments" to trigger.meta["attachments"])).getJSONArray("attachments")
        val attachments=saved.getJSONArray("chatAttachments")
        require(attachments.length()==expected.length() && attachments.length()<=ChiefAttachment.MAX_FILES) { "Frozen material attachment count mismatch" }
        var total=0L
        val identities=mutableSetOf<String>()
        for(index in 0 until attachments.length()) {
            val row=attachments.getJSONObject(index)
            val identity=TaskOriginals.attachmentIdentity(row)
            require(identity==ChiefAttachment.fromJson(expected.getJSONObject(index)) && identities.add(identity.id) &&
                row.getString("messageId")==reference.messageId && integer(row,"messageAt")==at &&
                row.getString("path")==TaskOriginals.attachmentPath(reference.messageId,identity)) { "Frozen material attachment identity mismatch" }
            val size=integer(row,"originalSize")
            require(size>=0 && size<=ChiefAttachment.MAX_BYTES-total) { "Frozen material attachment size is invalid" }
            total+=size
        }
        if(attachments.length()>0) {
            val path=objects.toPath().toAbsolutePath().normalize()
            require(Files.isDirectory(path,NOFOLLOW_LINKS) && path.toRealPath()==path) { "Frozen material object directory changed" }
            val originals=TaskOriginals(objects,objects)
            originals.references(JSONObject().put("chatAttachments",attachments)).forEach(originals::verify)
            require(path.toRealPath()==path) { "Frozen material object directory changed" }
        }
        return (0 until attachments.length()).map{JSONObject(attachments.getJSONObject(it).toString())}
    }

    override fun sourceKinds(runtime:WorkspaceRuntime):List<SourceKind> {
        check(conversationChannel==null) { "Conversation Source is already bound" }
        val conversation=conversation(runtime).also { conversationChannel=it }
        return listOf(SourceKind(AssistantIngress.SOURCE,Localized("Assistant","Assistant"),
        Localized("已保存的用户消息","Persisted user messages"),parseConfig={ value->require(value.isEmpty());value },
        scope={ meta,_->ScopeResult(validMeta(meta),reason=if(validMeta(meta))null else "workspaceBindingChanged") },
        channel=object:SourceChannel {
            override fun allowed(address:Map<String,String>,config:NativeData):Boolean {
                checkWorkspace(binding.workspace)
                val ref=runCatching { AssistantMessageRef(address.getValue("libraryId"),address.getValue("conversationId"),address.getValue("originMessageId")) }.getOrNull() ?: return false
                val trigger=runtime.store.triggers.get(AssistantIngress.triggerId(ref)) ?: return false
                return validMeta(trigger.meta) && trigger.channel?.address==address && conversation.allowed(address,config)
            }
            override fun send(message:OutboundMessage):CompletionStage<SendResult> {
                check(allowed(message.channel.address,emptyMap())) { "Outbound original conversation is no longer authorized" }
                return conversation.send(message)
            }
            override fun link(address:Map<String,String>,links:Map<String,String>):ChannelLink {
                check(allowed(address,emptyMap()));return conversation.link(address,links)
            }
        },context={ trigger,_->object:AssessmentThreadContext {
            override val messageId=trigger.id
            override fun read(part:String,cursor:String?,signal:CancelSignal):CompletionStage<AssessmentPart> {
                signal.ensureActive();checkWorkspace(binding.workspace)
                val values=runtime.store.read.threadTriggers(threadKey(trigger.threads.first()),limit=50).filter{validMeta(it.meta)}
                return CompletableFuture.completedFuture(AssessmentPart(values.map{AssessmentMessage(it.id,it.actor.id,it.at,it.text,!it.human)},
                    JSONObject().put("messages",JSONArray(values.map{it.toJson()}))))
            }
            override fun image(recipient:Any,message:AssessmentImageMessage,key:String,signal:CancelSignal)=CompletableFuture.completedFuture<Any?>(null)
        }}))
    }
    private fun validMeta(meta:NativeData)=meta["libraryId"]==binding.libraryId && meta["conversationId"]==CONVERSATION &&
        meta["workspaceId"]==binding.workspace.id && meta["workspaceBinding"]==binding.workspace.bindingId

    override fun directories(runtime:WorkspaceRuntime):WorkspaceDirectories {
        val commands=SuperAgentWorkspaceCommands(io,{ request->
            checkWorkspace(binding.workspace)
            val before=runtime.store.settings().executor;val grant=grants()
            val candidate=when(request) {
                is WorkspaceCommandRequest.Prepare->request.environment["DSH_SUPERAGENT_TICKET"]?.let(runtime.store.tickets::get)
                is WorkspaceCommandRequest.Verify->runtime.store.tickets.list().singleOrNull { ticket->
                    ticket.execution?.directory?.let(::executionFile)==executionFile(request.directory)
                }
            }
            val bound=requireNotNull(candidate) { "Workspace command has no owning Ticket" }
            val execution=requireNotNull(bound.execution) { "Ticket has no prepared execution identity" }
            val expected=environmentVariables(runtime,bound)
            if(request is WorkspaceCommandRequest.Prepare)require(request.command==before.prepare.trim() && request.environment==expected &&
                executionFile(request.directory)==executionFile(execution.directory).parentFile) {
                "Prepare request differs from its Ticket or saved configuration"
            }
            val access=commandAccess(runtime,request)
            access.copy(environment=access.environment+expected,checkCurrent={
                checkWorkspace(binding.workspace)
                check(runtime.store.settings().executor==before && grants()==grant) { "Command authorization changed" }
                val current=requireNotNull(runtime.store.tickets.get(bound.id)) { "Command Ticket disappeared" }
                check(current.execution==execution && environmentVariables(runtime,current)==expected) { "Ticket execution environment changed" }
                access.checkCurrent()
            })
        },{ result->observation(null,"workspace.command",JSONObject().put("kind",result.kind).put("directory",result.directory)
            .put("exitCode",result.exitCode).put("cancelled",result.cancelled).put("processTreeExited",result.processTreeExited)
            .put("supervisorPid",result.supervisorPid).put("observedPids",JSONArray(result.observedPids))) })
        val directories=NativeWorkspaceDirectories(commands,io,runtime.control)
        fun checkDirectory(directory:String) {
            checkWorkspace(binding.workspace)
            val configured=runtime.store.settings().executor.directory
            val base=if(configured.isEmpty())File(runtime.config.stateDirectory,"work") else executionFile(configured)
            if(configured.isNotEmpty()) {
                require(base.canonicalFile.toPath().startsWith(root.toPath())) { "Worker root is outside this workspace" }
                check(settings().agentDirectories.single{it.projectId==binding.project}.writable) { "Worker root is not writable" }
            }
            val target=executionFile(directory).toPath().toAbsolutePath().normalize()
            require(target.parent==base.toPath().toAbsolutePath().normalize()) { "Worker directory is outside its configured root" }
            var ancestor=target
            while(!Files.exists(ancestor,NOFOLLOW_LINKS))ancestor=requireNotNull(ancestor.parent)
            require(ancestor.toRealPath()==ancestor) { "Worker directory follows a changed path" }
            if(configured.isNotEmpty())require(protectedRoots.none { target.startsWith(it.canonicalFile.toPath()) }) { "Worker directory is protected" }
        }
        return object:WorkspaceDirectories {
            override fun exists(directory:String):CompletionStage<Boolean> { checkDirectory(directory);return directories.exists(executionFile(directory).path) }
            override fun prepare(directory:String,command:String,environment:Map<String,String>,signal:CancelSignal,timeoutMs:Long):CompletionStage<Unit> {
                checkDirectory(directory);return directories.prepare(executionFile(directory).path,command,environment,signal,timeoutMs)
            }
        }
    }
    override fun background(runtime:WorkspaceRuntime): WorkerBackground {
        if(enableShellJobs) shellJobs=SuperAgentShellJobs(io,runtime.control)
        if(enableSubagents) subagents=SuperAgentChildren(runtime) { owner ->
            shellJobs?.stopOwner(owner) ?: CompletableFuture.completedFuture(Unit)
        }
        return NativeWorkerBackground(runtime.sessions,shellJobs ?: jobs,subagents ?: children,runtime.control,requireConfirmedStop=shellJobs!=null)
    }
    override fun stopNativeWork(runtime: WorkspaceRuntime): CompletionStage<Unit> =
        CompletableFuture.allOf(shellJobs?.stop()?.toCompletableFuture() ?: CompletableFuture.completedFuture(Unit),
            subagents?.stop()?.toCompletableFuture() ?: CompletableFuture.completedFuture(Unit)).thenApply { Unit }
    private fun executionFile(path:String)=executionFiles.computeIfAbsent(path){CompanyHost.platform.executionFile(it)}.canonicalFile
    /** Platform assembly uses the same real Windows/WSL conversion as tools and preparation. */
    fun executionDirectory(path:String):File { checkWorkspace(binding.workspace);return executionFile(path) }
    private fun toolDirectory(runtime:WorkspaceRuntime,info:SessionInfo)=File(runtime.config.stateDirectory,"tool-state/"+key(info.id))
    /** Upstream declared public values only; ambient worker process variables never enter prompt text. */
    fun publicEnvironment(runtime:WorkspaceRuntime,ticket:Ticket?=null):List<PromptVariable> {
        checkWorkspace(runtime.config.workspace)
        val config=runtime.store.settings()
        val variables=mutableListOf<PromptVariable>()
        if(ticket!=null) {
            val directory=ticket.execution?.directory.orEmpty()
            val mapped=if(directory.isEmpty())"" else executionPaths.computeIfAbsent(executionFile(directory).path) {
                CompanyHost.platform.shellPath(it)
            }
            variables+=PromptVariable("DSH_SUPERAGENT_DIR",mapped,Localized("这个工单的执行目录；执行器 Session 在其中工作","This ticket's directory; the executor Session works in it"),"executor")
            variables+=PromptVariable("DSH_SUPERAGENT_NAME",ticket.execution?.name.orEmpty(),Localized("工单的短名，也是执行目录的名字","The ticket's short name, also its directory's name"),"executor")
            variables+=PromptVariable("DSH_SUPERAGENT_TICKET",ticket.id,Localized("工单 id","The ticket id"),"executor")
        }
        variables+=PromptVariable("DSH_SUPERAGENT_BLOCKED_COMMANDS",config.executor.blockedCommands.joinToString(" "),
            Localized("这个执行环境禁止调用的命令，以空格分隔；不要运行它们","Commands blocked in this execution environment, separated by spaces; never run them"),"executor")
        val trigger=ticket?.origin?.triggerId?.let(runtime.store.triggers::get)
        for((kind,instance) in runtime.sources.environments(config)) {
            val environment=requireNotNull(kind.environment);val values=environment.values(instance.config,trigger)
            variables+=environment.variables.map{PromptVariable(it.key,values[it.key].orEmpty(),it.description,kind.kind)}
        }
        return variables.filter{publicVariableName(it.key)}.also { values->require(values.none{it.value.contains('\u0000')}) }
    }
    /** Physical process environment shares the public facts and additionally receives explicit host-owned ambient values. */
    fun environmentVariables(runtime:WorkspaceRuntime,ticket:Ticket?=null):Map<String,String> =
        (workerEnvironment+publicEnvironment(runtime,ticket).associate{it.key to it.value}).filterKeys(::publicVariableName)
            .also { values->require(values.values.none{it.contains('\u0000')}) }
    override fun environment(ticket:Ticket)=environmentVariables(requireNotNull(owner) { "Workspace host has not been bound" },ticket)
    override fun sourceLink(trigger:Trigger):CompletionStage<Map<String,String>> {
        require(validMeta(trigger.meta));checkWorkspace(binding.workspace)
        val link=requireNotNull(conversationChannel) { "Conversation Source has not been bound" }
            .link(requireNotNull(trigger.channel).address,emptyMap())
        return CompletableFuture.completedFuture(mapOf("url" to link.url,"label" to link.label.zh))
    }
    override fun readRepository(path:String,directory:Boolean,signal:CancelSignal):CompletionStage<String> = CompletableFuture.supplyAsync({
        signal.ensureActive();checkWorkspace(binding.workspace)
        val pages=WorkspaceSourcePages(root,policy::requireFile) { signal.ensureActive();checkWorkspace(binding.workspace) }
        val ref=if(path.isEmpty() || path==".")WorkspaceSourcePages.ROOT else if(WorkspaceSourcePages.handles(path))path else WorkspaceSourcePages.ROOT+"/path/"+path
        pages.page(ref,0,directoryOnly=directory).toString()
    },io)
    override fun checkedImText(text:String)=validateImText(text)
    override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
    override fun observe(type:String,data:JSONObject)=observation(null,type,JSONObject(data.toString()))
    companion object {
        const val CONVERSATION="assistant-main"
        private const val RECEIPT="native-tool-receipt:"
        private fun publicVariableName(name:String):Boolean {
            require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable name" }
            return !Regex("KEY|PASSWORD|SECRET|TOKEN",RegexOption.IGNORE_CASE).containsMatchIn(name)
        }
        private val MAIN_NATIVE_TOOLS=setOf("skill","shell","read","read_image","job_output","job_list","job_kill","card")
        // Pinned app/sessions.ts SLEEP: only a command position, not a quoted mention in another command.
        private val MAIN_SLEEP=Regex("""(?:^|[;&|({!`\n]|\b(?:do|then|else|elif|if|while|until|time|exec|nohup|command|env)\s)\s*(?:\S*\/)?sleep\b""")
        private val JOB_TOOLS=listOf(
            ToolSpec("job_list","列出本会话和当前派工的 Shell 作业。",emptyList()),
            ToolSpec("job_output","读取 Shell 作业状态和结束后的输出。",listOf(
                ToolParam("job_id","后台作业 ID。"),ToolParam("wait","等待结束。",false,jsonType=JsonType.Boolean),
                ToolParam("timeout_ms","最多等待 5000 毫秒。",false,jsonType=JsonType.Integer))),
            ToolSpec("job_kill","请求停止本会话的 Shell 作业。",listOf(ToolParam("job_id","后台作业 ID。")))
        )
        private val CHILD_TOOLS=listOf(
            ToolSpec("subagent","派一个独立子 Agent 处理当前工作区内的子任务。结论会自动回到本会话。",listOf(
                ToolParam("task","子任务和预期结果。"),ToolParam("title","子任务名称。",false))),
            ToolSpec("list_agents","查看本会话直接委托的子 Agent。",emptyList()),
            ToolSpec("send_message","向仍在运行的子 Agent 补充任务信息。",listOf(
                ToolParam("agent_id","子 Agent ID。"),ToolParam("message","补充信息。"))),
            ToolSpec("interrupt_agent","请求停止本会话委托的子 Agent。",listOf(ToolParam("agent_id","子 Agent ID。")))
        )
        private fun mainRefusal(call:ToolCall,managed:Boolean):String? {
            if(call.name !in MAIN_NATIVE_TOOLS)return "This native tool is not available to the main session"
            val args=JSONObject(call.arguments)
            if(call.name=="shell") {
                if(MAIN_SLEEP.containsMatchIn(args.optString("command")))return "Reports and new candidates arrive as messages; end the turn instead of sleeping"
                val timeout=args.opt("timeoutSeconds")
                if((!managed || timeout!=null) && (timeout !is Int || timeout !in 1..30))
                    return "The main session requires timeoutSeconds between 1 and 30; end the turn instead of waiting"
            }
            if(call.name=="job_output" && args.optBoolean("wait")) {
                val timeout=args.opt("timeout_ms")
                if((!managed || timeout!=null) && (timeout !is Number || timeout.toDouble()>5000))
                    return "The main session cannot wait longer than 5 seconds for a job"
            }
            return null
        }
        private fun JSONObject.nullable(name:String)=if(!has(name)||isNull(name))null else getString(name)
    }
}
