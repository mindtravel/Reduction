package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentChildren
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentShellJobs
import com.mindtravel.reduction.app.desktopsuperagent.superagent.SuperAgentWorkspaceTools
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceToolPolicy
import com.mindtravel.reduction.app.desktopsuperagent.superagent.WorkspaceToolReceipts
import com.mindtravel.reduction.app.desktopsuperagent.superagent.workspaceToolArtifacts

import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.model.AgentSessionDirectory
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission
import com.mindtravel.reduction.runtime.api.workflow.TicketWorkspaceLayout
import com.mindtravel.reduction.runtime.tool.ToolFactory
import com.mindtravel.reduction.runtime.tool.ToolBinding
import com.mindtravel.reduction.runtime.tool.ToolInvocation
import com.mindtravel.reduction.runtime.tool.ToolCardSnapshot
import com.mindtravel.reduction.runtime.tool.ToolMaterials

import com.mindtravel.reduction.app.desktopsuperagent.superagent.DesktopWorkspaceBinding
import com.mindtravel.reduction.app.desktopsuperagent.host.ToolBatchGuard

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.host.ToolTask
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolGroup
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary
import com.mindtravel.reduction.runtime.loading.tool.ConversationCardAccess
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import com.mindtravel.reduction.runtime.tool.registry.ToolAuthorization
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.ToolFailureCause
import com.mindtravel.reduction.runtime.api.model.ToolFailureEffect
import com.mindtravel.reduction.runtime.api.model.ToolFailures
import com.mindtravel.reduction.runtime.api.model.ToolRequirement
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.model.validateModelCalls
import com.mindtravel.reduction.data.storage.library.MessageId
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.DeliveryMode
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.tools.OrchestrationTools
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngress
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.core.liveTicket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import java.io.File
import java.nio.file.Files
import org.json.JSONArray
import org.json.JSONObject

/** The main session's own engine tools; registered into its harness group, never into a ticket's. */
private val MAIN_SESSION_TOOLS = setOf("orchestrator_route", "orchestrator_read", "orchestrator_ticket_note")
private const val ACKNOWLEDGEMENT_TOOL = "orchestrator_ack"

internal class WorkspaceToolBindings(
    private val binding: DesktopWorkspaceBinding,
    private val workspace: () -> WorkspaceAccess,
    private val factory: ToolFactory,
    private val grants: () -> WorkspaceGrant,
    private val originalStore: PersonalStore,
    private val protectedRoots: List<File>,
    private val source: WorkspaceConversationSource,
    private val receipts: WorkspaceToolReceipts,
    private val ticket: (WorkspaceRuntime, SessionInfo) -> Ticket?,
    private val executionFile: (String) -> File,
    private val environmentVariables: (WorkspaceRuntime, Ticket?) -> Map<String,String>,
    private val orchestrationTools: (WorkspaceRuntime, SessionInfo, CancelSignal, ((Ticket, String) -> Unit)?) -> HarnessTools,
    private val diagnostic: (SessionInfo) -> DiagnosticSpan,
    private val cardId: (String) -> String?,
    private val cardLibrary: WorkspaceCardLibrary,
    /** The persisted ticket authorization; null keeps the legacy workspace-only gate. */
    private val ticketGrant: ((Ticket?) -> TicketGrant)? = null,
    /** The ticket's workspace names; empty means the ticket named none. */
    private val ticketWorkspaces: (Ticket) -> List<String> = { emptyList() },
    /** The same live workspace mapping the Shell and file tools use, without the draft fallback. */
    private val deliveryLayout: (List<String>, File) -> TicketWorkspaceLayout = { _, draft ->
        TicketWorkspaceLayout(com.mindtravel.reduction.runtime.api.workflow.ShellWorkspace(
            draft.toPath(), WorkspacePermission.WRITE), emptyList())
    },
    private val releaseTask: (CancelSignal) -> Unit = {},
    private val openSettings: (String) -> Boolean = { false },
    /** Every coding-assistant session on this computer; the main session lists and steers them with one tool. */
    private val agentSessions: AgentSessionDirectory? = null,
) {
    fun bind(runtime:WorkspaceRuntime, info:SessionInfo, cancel:CancelSignal,
            shellJobs:SuperAgentShellJobs?, subagents:SuperAgentChildren?):HarnessTools {
        val initial=ticket(runtime,info);val assignment=initial?.let(::latestAssignment)?.id
        val main=info.role==SessionRole.orchestrator
        // Acknowledging needs the task source to carry a real reply channel; desktop conversation
        // triggers have none, so offering the tool there only produces failed calls.
        val sourceHasChannel = initial != null &&
            (initial.origin.triggerIds + initial.inputs.mapNotNull { it.triggerId }).distinct()
                .any { runtime.store.triggers.get(it)?.channel != null }
        val child=subagents?.binding(info.id)
        val childService=if(main) null else subagents
        val managedJobs = shellJobs
        val sessions = agentSessions?.takeIf { main && !it.isEmpty }
        // The main session's small card edit, for the user message it is answering.
        val quickEditCards = (cardLibrary as? ConversationCardAccess)?.takeIf { main }
        val quickEditSpec = quickEditCards?.quickEditTool("", null)?.spec
        fun quickEdit(): ChatTool {
            val trigger = runtime.store.read.recentTriggers(limit = 50).firstOrNull { it.source == AssistantIngress.SOURCE }
            val messageId = trigger?.meta?.get("originMessageId") as? String ?: throw ToolProblem("unavailable", "没有正在回答的消息")
            val pointer = originalStore.transaction { message(MessageId(messageId))?.pointerContext }
            return checkNotNull(quickEditCards?.quickEditTool(messageId, pointer))
        }
        fun freshTicket(): Ticket? {
            cancel.ensureActive()
            runtime.lifetime.ensureActive()
            val current = WorkspaceStageProbe.measure("ticket.validate") { ticket(runtime, info) }
            check(current == null || liveTicket(current) && latestAssignment(current)?.id == assignment) { "Assignment ended or was replaced" }
            return current
        }
        fun currentGrant(current: Ticket?): TicketGrant =
            if (main) ticketGrant?.invoke(null)?.readOnly()
                ?: TicketGrant.legacy(WorkspaceToolPolicy.grants(grants(), main = true))
            else ticketGrant?.invoke(current) ?: TicketGrant.legacy(grants())
        data class Validation(val ticket: Ticket?, val grant: TicketGrant)
        val validationRound = ThreadLocal<Validation?>()
        fun freshValidation(): Validation {
            cancel.ensureActive()
            val current = freshTicket()
            return Validation(current, currentGrant(current))
        }
        fun validatedTicket(): Ticket? = validationRound.get()?.ticket ?: freshTicket()
        fun roleGrant(): TicketGrant = validationRound.get()?.grant ?: currentGrant(freshTicket())
        fun <T> oneValidation(validation: () -> Validation, work: () -> T): T {
            if (validationRound.get() != null) return work()
            val current = validation()
            validationRound.set(current)
            try { return work() } finally { validationRound.remove() }
        }
        fun roleGrants() = roleGrant().workspace
        // The harness registers its own group from the tools it actually offers. Its members are
        // the engine's declarations plus the job and child tools the host adds; the grant carries
        // only the group id, so a new orchestration tool changes this one registration.
        val harnessGroup = if (main) ToolGroup(
            TicketGrant.HARNESS_MAIN, CapabilityProvider.HARNESS, CapabilityRisk.READ,
            OrchestrationTools.roleToolNames(worker = false)
                .filter { it in MAIN_SESSION_TOOLS }.toSet() + "submit_reply" +
                (if (sessions == null) emptySet() else setOf(AgentSessionDirectory.TOOL.name)) +
                listOfNotNull(quickEditSpec?.name)
        ) else ToolGroup(
            "harness.worker.mutate", CapabilityProvider.HARNESS, CapabilityRisk.MUTATE,
            (if (child == null) OrchestrationTools.roleToolNames(worker = true)
                .let { if (sourceHasChannel) it else it - ACKNOWLEDGEMENT_TOOL } + "skill" else emptySet<String>()) +
                (if (managedJobs == null) emptySet() else WorkspaceToolPolicy.JOB_TOOLS.map { it.name }.toSet()) +
                (if (childService == null) emptySet() else WorkspaceToolPolicy.CHILD_TOOLS.map { it.name }.toSet())
        )
        val harnessGroups = mapOf(harnessGroup.id to harnessGroup)
        val harnessGroupOf: Map<String, ToolGroup> = harnessGroup.members.associateWith { harnessGroup }
        fun harnessAllows(name: String, grant: TicketGrant = roleGrant()): Boolean {
            if (name == ACKNOWLEDGEMENT_TOOL && !sourceHasChannel) return false
            val group = harnessGroupOf[name] ?: return grant.permitsCapability(name)
            return ToolAuthorization.decide(grant, group, name, harnessGroups.keys).allowed
        }
        fun assignmentActive() {
            validatedTicket()
        }
        fun active() { cancel.ensureActive(); assignmentActive() }
        val reportLocation: () -> ReportDeliverables.Location = location@{
            if (main) return@location ReportDeliverables.Location.Unavailable("主会话", "主会话没有可核对的工作区文件夹")
            val draft = executionFile(info.directory)
            val stored = initial?.id?.let { runtime.store.tickets.get(it) }
                ?: return@location ReportDeliverables.Location.Unavailable("", "任务不存在，无法核对交付物")
            val names = ticketWorkspaces(stored)
            if (names.isEmpty()) return@location ReportDeliverables.Location.Draft(
                WorkspaceAccess(draft.canonicalFile.path, WorkspacePermission.WRITE, emptyList()))
            val name = names.first()
            val layout = try { deliveryLayout(names, draft) } catch (error: IllegalArgumentException) {
                val reason = if (error.message?.contains("重名") == true) "任务的工作区「$name」重名，无法核对交付物"
                else "任务的工作区「$name」已不存在或未授权，无法核对交付物"
                return@location ReportDeliverables.Location.Unavailable(name, reason)
            }
            val primary = layout.workspace
            ReportDeliverables.Location.Workspace(name, WorkspaceAccess(primary.source.toString(), primary.access,
                primary.excluded.map { it.toString() }, primary.protectGit))
        }
        val core = if (child == null) VerifiedReportTools(orchestrationTools(runtime, info, cancel, null),
            ReportDeliverables(reportLocation, if (main) null else executionFile(info.directory)) { name ->
                if (roleGrants().permits("read", name) && grants().permits("read", name)) cardId(name) else null
            }, checkCards = { items ->
                if (!main && initial != null) {
                    active()
                    cardLibrary.missingCardDelivery(
                        runtime.store.ticketDeliverables(initial.id), items.mapNotNull { it.cardId })?.let {
                        throw ReportDeliverables.Refused(it)
                    }
                    active()
                }
            }) { items ->
            orchestrationTools(runtime, info, cancel) { stored, relayId ->
                val report = requireNotNull(com.mindtravel.reduction.plugin.harness.superagent.core.latestReport(stored))
                val key = ReportDeliverables.storeKey(stored.id, report.at)
                runtime.store.set(key, ReportDeliverables.encode(items))
                if (items.any { it.cardId != null }) {
                    val messageId = runtime.sessions.promptedId(relayId)
                    runtime.store.set(ReportDeliverables.relayKey(messageId), JSONObject()
                        .put("ticket", stored.id).put("report", key))
                }
            }
        } else object:HarnessTools {
            override fun declarations()=emptyList<ToolSpec>()
            override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult = error("Subagents have no orchestration tools")
        }
        var native:SuperAgentWorkspaceTools?=null
        var materials:ToolMaterials?=null
        var materialKey:String?=null
        val currentCall=ThreadLocal<SessionToolIntent>()
        fun nativeTools(snapshot: ToolMaterials, signal: CancelSignal, check: () -> Unit, folder: File,
                        started: (() -> Unit)? = null, trace: DiagnosticSpan? = null,
                        validation: (() -> Validation)? = null,
                        outcome: (ToolInvocation, ToolExecution, List<ToolCardSnapshot>, List<ChatImage>) -> Unit): SuperAgentWorkspaceTools {
            val execution = if (main) File(runtime.config.taskRoot, "orchestrator-work") else executionFile(info.directory)
            Files.createDirectories(execution.toPath())
            val access = workspace()
            val artifactOwner = initial?.id ?: info.id
            val workspaceTicket = initial?.id
            val artifacts = workspaceToolArtifacts(runtime, binding.project, access.root, artifactOwner, goal = {
                // The worker's source is an explicit Ticket binding. A master needs an unambiguous original.
                val triggers = materialTriggers(runtime, info)
                if (initial == null) triggers.singleOrNull()?.text.orEmpty()
                else triggers.joinToString("\n") { it.text }.ifBlank { initial.title }
            }, checkCurrent = check)
            val inputDirectory = receipts.inputDirectory(runtime,
                initial?.let { workerSessionId(it.id) } ?: info.id)
            val verify: () -> TicketGrant = if (validation == null) ::roleGrant
                else { { validationRound.get()?.grant ?: validation().grant } }
            return oneValidation(validation ?: ::freshValidation) { SuperAgentWorkspaceTools(factory.create(ToolBinding(
                project = binding.project, workspace = access, executionDirectory = execution,
                stateDirectory = folder, inputDirectory = inputDirectory, materials = snapshot, signal = signal, grants = { verify().workspace },
                ticketGrant = verify, checkActive = check,
                authorize = { _, _ -> },
                nestedExecutionId = { parent, ordinal -> key("nested-card", parent.executionId, ordinal.toString()) },
                operationId = { invocation, _ -> key("superagent-card-operation", invocation.executionId) },
                freezeCard = { id, card -> receipts.freeze(folder, id, card) },
                recordOutcome = { invocation, result -> outcome(invocation, result.execution, result.snapshots, result.pictures) },
                protectedRoots = protectedRoots + runtime.config.stateDirectory,
                environment = { environmentVariables(runtime, initial) },
                workspaces = { workspaceTicket?.let { runtime.store.tickets.get(it) }?.let(ticketWorkspaces) ?: emptyList() },
                processStarted = started, diagnostic = trace, workRecord = artifacts,
                main = main, replyKey = { assignment.orEmpty() },
                assignedWorker = {
                    !main && child == null && assignment != null && ticket(runtime,info)?.let {
                        it.id == workspaceTicket && liveTicket(it) && latestAssignment(it)?.id == assignment
                    } == true
                },
                task = initial?.let { ToolTask(it.id, it.title, userAsked = it.origin.triggerIds.any { trigger ->
                    runtime.store.triggers.get(trigger)?.let { t -> t.source == AssistantIngress.SOURCE && t.human } == true
                }) },
                openSettings = if (main) openSettings else null
            ))) }
        }
        fun recordNative(caller: SessionToolIntent, invocation: ToolInvocation, result: ToolExecution,
                         snapshots: List<ToolCardSnapshot>, pictures: List<ChatImage>, folder: File) {
            val exact=if(caller.executionId==invocation.executionId)caller else SessionToolIntent(invocation.executionId,invocation.requestId,
                ToolCall(invocation.callId,invocation.tool,JSONObject().put("nestedIn",caller.executionId).toString()))
            receipts.persist(runtime,info,exact,HarnessToolResult(result.text,result.status==ToolExecution.Status.SUCCEEDED,
                result.errorCode,pictures,result.notificationProject),JSONArray(snapshots.map { JSONObject().put("id",it.id).put("title",it.title).put("sha256",it.sha256).put("packageRevision",it.packageRevision) }),
                JSONArray(result.receipts.map { JSONObject().put("kind",it.kind).put("ref",it.ref).put("revision",it.revision)
                .put("cardTitle",it.cardTitle).putOpt("previousRevision",it.previousRevision) }),folder)
        }
        fun confirmedEmptyManifest(trigger: Trigger): Boolean =
            (trigger.meta["attachments"] as? List<*>)?.isEmpty() == true
        fun native():SuperAgentWorkspaceTools {
            cancel.ensureActive()
            val current=validatedTicket()
            val allTriggers=materialTriggers(runtime,info,current)
            val triggers=if(main) allTriggers.filterNot(::confirmedEmptyManifest) else allTriggers
            val sourceVersions=if(triggers.isEmpty())emptyList() else originalStore.transaction {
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
                    source.captureOriginal(runtime,trigger,objects,::active,required=!main).forEach { snapshot.put(it) }
                }
                val material = JSONObject().put("chatAttachments",snapshot)
                val frozen = ToolMaterials(objects,material)
                val folder = receipts.toolDirectory(runtime,info)
                native=nativeTools(frozen,cancel,::active,folder) { invocation,result,snapshots,pictures ->
                    recordNative(requireNotNull(currentCall.get()),invocation,result,snapshots,pictures,folder)
                }
                materials=frozen
                materialKey=snapshotKey
            }
            return requireNotNull(native)
        }
        val allExtraSpecs: List<ToolSpec> =
            (if (managedJobs==null) emptyList() else WorkspaceToolPolicy.JOB_TOOLS).plus(if (childService==null) emptyList() else WorkspaceToolPolicy.CHILD_TOOLS)
                .plus(if (sessions==null) emptyList() else listOf(AgentSessionDirectory.TOOL))
                .plus(listOfNotNull(quickEditSpec))
        val allExtraNames: Set<String> = allExtraSpecs.mapTo(linkedSetOf()) { it.name }
        fun extraSpecs(): List<ToolSpec> {
            if (allExtraSpecs.isEmpty()) return emptyList()
            val grant = roleGrant()
            return allExtraSpecs.filter { grant.workspace.permitsTool(it.name) && harnessAllows(it.name, grant) }
        }
        // Every role sees only the engine tools its own group carries: a tool the ticket does not
        // grant is neither listed nor callable, and the workspace's own deny list still applies.
        val visibleCore = object : HarnessTools {
            private fun shown(name: String) = harnessAllows(name)
            override fun declarations(): List<ToolSpec> {
                val grant = roleGrant()
                return core.declarations().filter { harnessAllows(it.name, grant) }
            }
            override fun prepare(calls: List<ToolCall>) = core.prepare(calls.filter { shown(it.name) })
            override fun presentation(call: ToolCall) = core.presentation(call)
            override fun execute(call: ToolCall, executionId: String, requestId: String) =
                core.execute(call, executionId, requestId)
        }
        val coreNames: Set<String> by lazy { core.declarations().mapTo(linkedSetOf()) { it.name } }
        fun record(intent: SessionToolIntent, answer: HarnessToolResult) =
            receipts.persist(runtime,info,intent,answer,JSONArray(),JSONArray())
        fun runShell(intent: SessionToolIntent, toolset: SuperAgentWorkspaceTools? = null,
                     starting: TicketGrant? = null): HarnessToolResult {
            val args = JSONObject(intent.call.arguments)
            fun refuse(reason: String) = HarnessToolResult(
                ToolFailures.text(intent.call.name, ToolFailureCause.Reason(reason), ToolFailureEffect.NOT_EXECUTED, null),
                false, "invalid_arguments").also { record(intent, it) }
            val explicit = args.opt("run_in_background") ?: false
            val duration = args.opt("timeoutSeconds") ?: WorkspaceToolPolicy.DEFAULT_SHELL_TIMEOUT_SECONDS
            if (explicit !is Boolean) return refuse("run_in_background 必须是布尔值")
            if (duration !is Int || duration < 1) return refuse("timeoutSeconds 必须是正整数")
            val command = args.opt("command") as? String
            if (command.isNullOrBlank()) return refuse("command 不能为空")
            if (toolset == null) native()
            val frozen = requireNotNull(materials)
            val startingTicketGrant = starting ?: roleGrant()
            val startingGrant = startingTicketGrant.workspace
            val shellGroup = ToolGroup("workspace.mutate", CapabilityProvider.WORKSPACE, CapabilityRisk.MUTATE, setOf("shell"))
            fun shellAllowed(grant: TicketGrant) = ToolAuthorization.decide(
                grant, shellGroup, "shell", setOf(shellGroup.id)).allowed
            fun authorizedValidation(): Validation {
                val current = freshValidation()
                if (current.grant.workspace != startingGrant || current.grant != startingTicketGrant || !shellAllowed(current.grant))
                    throw ToolProblem("permission","Shell job authorization changed")
                return current
            }
            fun authorizedGrant(): TicketGrant = validationRound.get()?.grant ?: authorizedValidation().grant
            fun authorized() { authorizedGrant() }
            val id = key("native-shell-job",intent.executionId)
            val jobTrace = diagnostic(info).child("shell.job", JSONObject()
                .put("executionCallId", intent.executionId).put("jobId", id).put("sessionId", info.id)
                .putOpt("ticketId", initial?.id).putOpt("assignmentId", assignment))
            val folder = File(receipts.toolDirectory(runtime,info),"jobs/$id")
            val nativeCall = intent.call.copy(arguments=JSONObject().put("command",command).toString())
            return checkNotNull(managedJobs).start(id,info.id,assignment,args.optString("summary").ifBlank { command.lineSequence().first().take(120) },
                if (explicit) 0L else duration.toLong()*1000L,cancel,::authorized,{ record(intent,it) },
                { view -> runtime.sessions.prompt(info.id,"shell-job:$id","Shell job $id ended.\n$view",DeliveryMode.Steer,authorize=::authorized) },
                trace = { type, facts -> jobTrace.event(type, facts.put("command", command.take(4096))) }
            ) { signal, started ->
                val adapter = nativeTools(frozen,signal,::authorized,folder,started,jobTrace,::authorizedValidation) { invocation,result,snapshots,pictures ->
                    if (invocation.executionId != intent.executionId) recordNative(intent,invocation,result,snapshots,pictures,folder)
                }
                adapter.execute(nativeCall,intent.executionId,intent.requestId)
            }
        }
        return object:HarnessTools, ToolBatchGuard {
            override fun checkBatch() { active() }
            private fun rememberHandoff(call: ToolCall, result: HarnessToolResult) {
                if (call.name != "orchestrator_route" || !result.succeeded) return
                val decisions = runCatching { JSONObject(result.text).optJSONArray("results") }.getOrNull() ?: return
                for (index in 0 until decisions.length()) {
                    val row = decisions.optJSONObject(index) ?: continue
                    if (row.optString("kind") !in setOf("accept", "attach") || row.has("refused") || !row.has("ticket")) continue
                    val triggerId = row.optString("trigger_id").takeIf { it.isNotEmpty() } ?: continue
                    if (runtime.store.get("native-material:$triggerId") != null) continue
                    val trigger = runtime.store.triggers.get(triggerId) ?: continue
                    source.captureOriginal(runtime, trigger, File(runtime.config.stateDirectory, "originals"), ::active, required = false)
                }
            }
            /**
             * Which part declares which tools, read once. Listing a part's tools rechecks every
             * tool against the workspace's state, so a step that lists per call, per part and
             * per lookup repeats that check many times over; each step lists once and looks up here.
             */
            private inner class Listing {
                val owners: List<Pair<HarnessTools, List<ToolSpec>>> =
                    buildList {
                        add(visibleCore); add(native())
                        // Only the orchestrator answers what the assistant asks the workspace.
                                            }.map { it to it.declarations() }
                val extra: List<ToolSpec> = extraSpecs()
                init {
                    val names=owners.flatMap{it.second}.map{it.name}
                    require(names.size==names.distinct().size) { "Core and native tool declarations collide" }
                }
                val all: List<ToolSpec> get() = owners.flatMap { it.second } + extra
                fun owner(name: String): HarnessTools = owners.single { (_, specs) -> specs.any { it.name == name } }.first
            }
            private fun failureSchema(name: String): JSONObject? =
                runCatching { Listing().all.firstOrNull { it.name == name } }.getOrNull()?.let(ToolFailures::schemaOf)
            private fun failureText(call: ToolCall, reason: String): String =
                ToolFailures.text(call.name, ToolFailureCause.Reason(reason), ToolFailureEffect.NOT_EXECUTED, failureSchema(call.name))
            /**
             * The listing the model was last shown. Its calls are checked, presented and run
             * against that same listing: a call answers what was declared, and listing again
             * for each of those steps rechecked every tool several times a round.
             */
            @Volatile private var shownListing:Listing?=null
            private fun listing():Listing { active(); return shownListing ?: Listing().also{shownListing=it} }
            override fun declarations():List<ToolSpec> = oneValidation(::freshValidation) {
                active()
                Listing().also{shownListing=it}.all
            }
            override fun prepare(calls:List<ToolCall>) = oneValidation(::freshValidation) {
                val listing=listing()
                validateModelCalls(calls,listing.all,ToolRequirement.AUTO)
                for((owner,specs) in listing.owners) {
                    val names=specs.map{it.name}.toSet()
                    owner.prepare(calls.filter{it.name in names && !(managedJobs!=null && it.name=="shell")})
                }
            }
            override fun presentation(call:ToolCall):ToolPresentation = oneValidation(::freshValidation) {
                val listing=listing()
                if(listing.extra.any{it.name==call.name}) ToolPresentation(call.name)
                    else listing.owner(call.name).presentation(call)
            }
            override fun repeatable(call: ToolCall): Boolean =
                runCatching { native().effect(call) }.getOrNull()?.let { !it.needsReconciliation } ?: false
            override fun release() { releaseTask(cancel) }
            /**
             * What the model wrote in a call is checked like any argument: a value a tool refuses comes
             * back as a failed call that says why, so the model corrects it and the work goes on.
             * Cancellation and a replaced assignment are host facts and still end the turn.
             */
            override fun execute(call:ToolCall,executionId:String,requestId:String):HarnessToolResult {
                val intent=SessionToolIntent(executionId,requestId,call)
                return try { run(call,executionId,requestId,intent) } catch(refused:IllegalArgumentException) {
                    active()
                    val reason=refused.message?.takeUnless { it=="Failed requirement." } ?: "参数不符合这个工具的要求"
                    HarnessToolResult(failureText(call, reason), false, "invalid_arguments").also { answer ->
                        if(!receipts.stored(runtime, executionId)) record(intent, answer)
                    }
                } catch(missing:org.json.JSONException) {
                    active()
                    HarnessToolResult(failureText(call, missing.message ?: "参数不是完整的 JSON 对象"), false, "invalid_arguments").also { answer ->
                        if(!receipts.stored(runtime, executionId)) record(intent, answer)
                    }
                }
            }
            private fun run(call:ToolCall,executionId:String,requestId:String,intent:SessionToolIntent):HarnessToolResult {
                if (managedJobs != null && call.name == "shell" && !JSONObject(call.arguments).has("workspaceWritable")) {
                    check(!receipts.stored(runtime, executionId)) { "Tool execution already has a durable receipt; recover it instead" }
                    if (main) WorkspaceToolPolicy.mainRefusal(call)?.let { reason ->
                        val denied = HarnessToolResult(failureText(call, reason), false, "permission")
                        receipts.persist(runtime, info, intent, denied, JSONArray(), JSONArray())
                        return denied
                    }
                    var toolset: SuperAgentWorkspaceTools? = null
                    var starting: TicketGrant? = null
                    try {
                        oneValidation(::freshValidation) {
                            val current = native()
                            toolset = current
                            current.authorize(call)
                            starting = roleGrant()
                        }
                    } catch (denied: ToolProblem) {
                        return HarnessToolResult(ToolFailures.textFor(denied, call.name, failureSchema(call.name)), false, denied.code).also { record(intent, it) }
                    }
                    return runShell(intent, toolset, starting)
                }
                // One ticket and grant read answers every gate of this call. The tool itself runs
                // outside that round, so a stop or a revoked grant still ends it at its next check.
                val step: () -> HarnessToolResult = oneValidation(::freshValidation) { gate(call, executionId, requestId, intent) }
                return step()
            }
            private fun gate(call:ToolCall,executionId:String,requestId:String,intent:SessionToolIntent): () -> HarnessToolResult {
                active()
                check(!receipts.stored(runtime, executionId)) { "Tool execution already has a durable receipt; recover it instead" }
                fun deny(): HarnessToolResult {
                    val denied = HarnessToolResult(failureText(call, "任务未授权工具组"), false, "denied")
                    receipts.persist(runtime,info,intent,denied,JSONArray(),JSONArray())
                    return denied
                }
                if (call.name in coreNames && !harnessAllows(call.name)) return deny().let { { it } }
                if (call.name in allExtraNames) {
                    if (extraSpecs().none { it.name == call.name }) return deny().let { { it } }
                    val blocked=if(main)WorkspaceToolPolicy.mainRefusal(call) else null
                    return { (when {
                        blocked!=null -> HarnessToolResult(failureText(call, blocked),false,"permission")
                        WorkspaceToolPolicy.JOB_TOOLS.any { it.name==call.name } -> checkNotNull(managedJobs).executeTool(call, info.id, assignment, cancel)
                        call.name==quickEditSpec?.name -> try {
                            HarnessToolResult(quickEdit().executeWithOutcome(call.arguments).text, true)
                        } catch (problem: ToolProblem) {
                            HarnessToolResult(ToolFailures.textFor(problem, call.name, failureSchema(call.name)), false, problem.code)
                        }
                        call.name==AgentSessionDirectory.TOOL.name -> try {
                            HarnessToolResult(checkNotNull(sessions).perform(JSONObject(call.arguments), cancel).toString(), true)
                        } catch (failure: IllegalArgumentException) { throw failure }
                        catch (failure: java.util.concurrent.CancellationException) { throw failure }
                        catch (failure: Exception) {
                            HarnessToolResult(failureText(call, AgentSessionDirectory.reason(failure)), false, "agent_session_failed")
                        }
                        else -> checkNotNull(childService).executeTool(intent, info, child?.root ?: info.id, assignment, cancel, { harnessAllows("subagent") }, ::assignmentActive)
                    }).also { record(intent,it) } }
                }
                val listing=listing()
                if(listing.all.none { it.name==call.name }) {
                    // A tool the role's groups do not grant is refused by the one decision function,
                    // even when a caller reaches execution without the model seeing a declaration.
                    val denied=runCatching { native().authorize(call) }.exceptionOrNull()
                    val problem = denied as? ToolProblem
                    val text = if (problem != null) ToolFailures.textFor(problem, call.name, failureSchema(call.name))
                        else failureText(call, "工具未授权")
                    val result=HarnessToolResult(text, false, problem?.code ?: "denied")
                    receipts.persist(runtime,info,intent,result,JSONArray(),JSONArray())
                    return { result }
                }
                val target=listing.owner(call.name)
                if(main && target!==core)WorkspaceToolPolicy.mainRefusal(call)?.let { reason->
                    val denied=HarnessToolResult(failureText(call, reason),false,"permission")
                    receipts.persist(runtime,info,intent,denied,JSONArray(),JSONArray())
                    return { denied }
                }
                return {
                    currentCall.set(intent)
                    try {
                        val result=target.execute(call,executionId,requestId)
                        rememberHandoff(call,result)
                        if(target===core)receipts.persist(runtime,info,intent,result,JSONArray(),JSONArray())
                        result
                    } finally { currentCall.remove() }
                }
            }
        }
    }
    private fun materialTriggers(runtime:WorkspaceRuntime,info:SessionInfo,current:Ticket?=ticket(runtime,info)):List<Trigger> {
        return if(current==null)runtime.store.read.recentTriggers(limit=50).filter{it.source==AssistantIngress.SOURCE}
        else (current.origin.triggerIds+current.inputs.mapNotNull{it.triggerId}).distinct().mapNotNull(runtime.store.triggers::get)
            .filter{it.source==AssistantIngress.SOURCE}
    }
}
