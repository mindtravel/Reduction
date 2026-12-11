package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentChildren
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentExecutionDirectories
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentShellJobs
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceToolReceipts


import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceShellMount
import com.mindtravel.reduction.runtime.api.workflow.additionalShellRoots
import com.mindtravel.reduction.runtime.platform.executionFile
import com.mindtravel.reduction.runtime.platform.shellPath

import com.mindtravel.reduction.app.desktopsuperagent.superagent.BoundWorkspaceHost
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceRoleModels
import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.model.ModelSelections
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerBackground
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ticketOfSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.NativeSessionsHost
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.Localized
import com.mindtravel.reduction.plugin.harness.superagent.runtime.sources.SourceKind
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONObject

/** Concrete native assembly. All platform authority is supplied by Desktop, never discovered globally. */
class DesktopSuperAgentWorkspaceHost(
    override val binding: DesktopWorkspaceBinding,
    private val authority: WorkspaceHostAuthority,
    private val sessions: WorkspaceHostSessions,
    private val storage: WorkspaceHostStorage,
    private val diagnostics: WorkspaceHostDiagnostics,
    private val execution: WorkspaceHostExecution,
    private val tools: WorkspaceHostTools,
) : BoundWorkspaceHost {
    private val access = WorkspaceAccessPolicy(binding, storage.originals, storage.repository, authority.checkCurrent, execution.io)
    private val root get() = access.root
    private val failures = HostFailures({ type, value -> diagnostics.observation(null, type, value) }, diagnostics.hostCause, diagnostics.hostNotice)
    private val models = WorkspaceRoleModels({ settings().roleModels }, ModelSelections(com.mindtravel.reduction.app.desktopcommon.host.installedModelPlugins), sessions.gateway, diagnostics.span, diagnostics.observation, failures)
    private val executionPaths=ConcurrentHashMap<String,String>()
    private val executionFiles=ConcurrentHashMap<String,File>()
    @Volatile private var owner:WorkspaceRuntime?=null
    private val receipts = WorkspaceToolReceipts(binding, root, ::executionFile)
    private val source = WorkspaceConversationSource(binding,storage.originals,sessions.ingress,sessions.attachments,::checkWorkspace)
    private val toolBindings = WorkspaceToolBindings(
        binding, storage.repository::current, storage.toolFactory, authority.grants, storage.originals, execution.protectedRoots,
        source, receipts, ::ticket, ::executionFile, ::environmentVariables, tools.orchestration, diagnostics.span,
        storage.cardExists, authority.ticketGrant, tools.workerHarnessTools
    )
    private val platform get() = execution.platform
    private val io get() = execution.io
    private fun settings() = authority.settings()
    private var shellJobs: SuperAgentShellJobs? = null
    private var subagents: SuperAgentChildren? = null

    override fun checkWorkspace(workspace: AssistantWorkspaceRef) = access.checkWorkspace(workspace)
    override fun openDatabase(file:File)=JdbcSqliteDatabase(file)

    /** The source owner authenticates the caller; this layer additionally checks the actual injected library. */
    override val assistantIngress get() = source.assistantIngress

    override fun validateRoleModel(runtime: WorkspaceRuntime, role: SessionRole, candidate: RoleModel) {
        checkWorkspace(runtime.config.workspace)
        check(owner == null || owner === runtime) { "Model validation targets another runtime" }
        models.validate(role, candidate)
    }

    override fun modelsView(provider: String?): JSONObject {
        checkWorkspace(binding.workspace)
        return models.catalog(provider)
    }

    override fun configured() = models.configured(owner)

    /** What a chat turn must be told when the selected role models cannot start the master session. */
    internal fun roleModelProblem(): String? = models.configurationProblem(owner)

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
                if (subagents?.binding(info.id)==null) sessions.prompt(runtime,info)
                else "Complete the delegated task in this workspace using the granted tools. Give the parent agent your findings in the final message."
            override fun failureDetail(info:SessionInfo,failure:Throwable) = models.failureDetail(failure)
            override fun openModel(info:SessionInfo):ModelSession {
                ticket(runtime,info)
                return models.open(runtime, info) { ticket(runtime, info) }
            }
            override fun tools(info:SessionInfo,cancellation:CancelSignal):HarnessTools=
                tools.wrap(info,toolBindings.bind(runtime,info,cancellation,shellJobs,subagents))
            override fun recoverToolResult(info:SessionInfo,intent:SessionToolIntent):HarnessToolResult? {
                ticket(runtime,info)
                return receipts.recover(runtime,info,intent)
            }
            override fun observe(info:SessionInfo,type:String,data:JSONObject)=diagnostics.observation(info,type,JSONObject(data.toString()))
            override fun modelRequest(info:SessionInfo,input:ModelInput) = models.modelRequest(info,input)
        }
    }

    override fun sourceKinds(runtime: WorkspaceRuntime): List<SourceKind> {
        sessions.onOpen(runtime)
        return source.sourceKinds(runtime)
    }

    private val executionDirectories = SuperAgentExecutionDirectories(
        platform, execution.commandRunner, binding.project, root, execution.protectedRoots, ::settings, authority.grants, { checkWorkspace(binding.workspace) },
        ::executionFile, ::environmentVariables, execution.commandAccess, io, ::observe, failures,
    )

    override fun directories(runtime: WorkspaceRuntime): WorkspaceDirectories = executionDirectories.bind(runtime)

    override fun background(runtime:WorkspaceRuntime): WorkerBackground {
        if(execution.enableShellJobs) shellJobs=SuperAgentShellJobs(io,runtime.control)
        if(execution.enableSubagents) subagents=SuperAgentChildren(runtime) { owner ->
            shellJobs?.stopOwner(owner) ?: CompletableFuture.completedFuture(Unit)
        }
        return NativeWorkerBackground(runtime.sessions,shellJobs ?: execution.jobs,subagents ?: execution.children,runtime.control,requireConfirmedStop=shellJobs!=null)
    }
    override fun stopNativeWork(runtime: WorkspaceRuntime): CompletionStage<Unit> =
        CompletableFuture.allOf(shellJobs?.stop()?.toCompletableFuture() ?: CompletableFuture.completedFuture(Unit),
            subagents?.stop()?.toCompletableFuture() ?: CompletableFuture.completedFuture(Unit)).thenApply { Unit }
    private fun executionFile(path:String)=executionFiles.computeIfAbsent(path){platform.executionFile(it)}.canonicalFile
    /** Platform assembly uses the same real Windows/WSL conversion as tools and preparation. */
    override fun executionDirectory(path:String):File { checkWorkspace(binding.workspace);return executionFile(path) }
    override fun workspaceRoot():File { checkWorkspace(binding.workspace);return root }
    /** Upstream declared public values only; ambient worker process variables never enter prompt text. */
    override fun publicEnvironment(runtime:WorkspaceRuntime,ticket:Ticket?):List<PromptVariable> {
        checkWorkspace(runtime.config.workspace)
        val config=runtime.store.settings()
        val variables=mutableListOf<PromptVariable>()
        if(ticket!=null) {
            val directory=ticket.execution?.directory.orEmpty()
            val mapped=if(directory.isEmpty())"" else executionPaths.computeIfAbsent(executionFile(directory).path) {
                platform.shellPath(it)
            }
            variables+=PromptVariable("DSH_SUPERAGENT_DIR",mapped,Localized("这个工单的草稿目录。Shell 从内置工作区 /workspace 开始；用户授权的文件夹在 DSH_SUPERAGENT_FOLDERS 里","This ticket's draft directory. The shell starts in the built-in workspace /workspace; the person's folders are listed in DSH_SUPERAGENT_FOLDERS"),"executor")
            variables+=PromptVariable("DSH_SUPERAGENT_NAME",ticket.execution?.name.orEmpty(),Localized("工单的短名，也是执行目录的名字","The ticket's short name, also its directory's name"),"executor")
            variables+=PromptVariable("DSH_SUPERAGENT_TICKET",ticket.id,Localized("工单 id","The ticket id"),"executor")
            variables+=PromptVariable("DSH_SUPERAGENT_FOLDERS",authorizedFolders(),Localized("用户授权给执行器的文件夹：名字 = Shell 里的路径（可写或只读）；none 表示没有授权的文件夹","The folders the person authorized for this executor: name = its path in the Shell (writable or read-only); none means no folder was authorized"),"executor")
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
    /** The person's folders by the Shell path and grant the executor actually receives. */
    private fun authorizedFolders():String {
        val current=settings()
        fun real(raw:String):java.nio.file.Path = runCatching {
            platform.localPath(raw).canonicalFile.toPath().toRealPath()
        }.getOrElse { platform.localPath(raw).canonicalFile.toPath() }
        val mounts=WorkspaceAccess.readAll(current,platform::localPath).map{WorkspaceShellMount(real(it.root),it.writable)}
        val folders=additionalShellRoots(mounts,root.toPath())
        if(folders.isEmpty())return "none"
        return folders.joinToString("; "){folder->
            val name=current.agentDirectories.firstOrNull{real(it.path)==folder.source}?.projectId
                ?.takeIf(String::isNotBlank) ?: folder.source.fileName?.toString().orEmpty()
            "$name = ${folder.mountPath} (${if(folder.writable)"writable" else "read-only"})"
        }
    }
    /** Physical process environment shares the public facts and additionally receives explicit host-owned ambient values. */
    fun environmentVariables(runtime:WorkspaceRuntime,ticket:Ticket?=null):Map<String,String> =
        (execution.workerEnvironment+publicEnvironment(runtime,ticket).associate{it.key to it.value}).filterKeys(::publicVariableName)
            .also { values->require(values.values.none{it.contains('\u0000')}) }
    override fun environment(ticket:Ticket)=environmentVariables(requireNotNull(owner) { "Workspace host has not been bound" },ticket)
    override fun sourceLink(trigger: Trigger): CompletionStage<Map<String, String>> =
        CompletableFuture.completedFuture(emptyMap())
    override fun readRepository(path: String, directory: Boolean, signal: CancelSignal) =
        access.readRepository(path, directory, signal)
    override fun checkedImText(text:String)=sessions.validateImText(text)
    override fun terminalMessages(ticket:Ticket,request:String)=emptyList<OutboundMessage>()
    override fun observe(type:String,data:JSONObject) {
        if(type=="ticket.ended") {
            val event=data.optJSONObject("data") ?: data
            val ticketId=event.optString("ticketId")
            val by=event.optString("by");val outcome=event.optString("outcome")
            val runtime=owner
            if(ticketId.isNotEmpty() && runtime!=null && (by=="human" || outcome=="stopped"))
                failures.stopped(runtime,ticketId,event.optString("reason").ifEmpty{outcome.ifEmpty{"stopped"}})
        }
        diagnostics.observation(null,type,JSONObject(data.toString()))
    }
    companion object {
        const val CONVERSATION="assistant-main"
        private fun publicVariableName(name:String):Boolean {
            require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable name" }
            return !Regex("KEY|PASSWORD|SECRET|TOKEN",RegexOption.IGNORE_CASE).containsMatchIn(name)
        }

    }
}
