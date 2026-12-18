package com.mindtravel.reduction.app.desktopsuperagent.superagent


import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Receipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.app.desktopsuperagent.host.TaskWorkMigration
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.inputLine
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCardState
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.triggerCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.superAgentResultRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.latestReport
import com.mindtravel.reduction.plugin.harness.superagent.core.latestAssignment
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.concurrent.*
import java.util.concurrent.Executor as IoExecutor

/** Desktop owns the catalog and grants; the manager owns only native runtime lifetimes. */
class DesktopWorkspaces(
    private val stateRoot:File,
    private val resolve:(AssistantWorkspaceRef)->BoundWorkspaceHost,
    private val initialSettings:(DesktopWorkspaceBinding)->SuperAgentSettings,
    private val io:IoExecutor,
    /**
     * One binding's state directory. The default keeps the historical per-workspace layout; a
     * harness with one global runtime can pass one fixed directory instead.
     */
    private val directoryFor:(String)->File = { identity -> File(File(stateRoot.canonicalFile,"superagent-workspaces"),identity) },
    /** The base folder for task work directories, artifact drafts and staging; default follows the state directory. */
    private val taskRootFor:(DesktopWorkspaceBinding)->File = { binding -> directoryFor(identity(binding)) },
    /** Runs once before the runtime starts, after the store is open and before any ticket resumes. */
    private val prepare:(DesktopWorkspaceBinding,File,File,Store)->Unit = { _,_,_,_-> },
    /** The listed coding-assistant session a worker's saved model continuation points at, if any. */
    private val agentSessionOf:(com.mindtravel.reduction.runtime.api.model.ModelContinuation)->String? = { null },
) : AutoCloseable {
    private class Entry(val identity:String,val host:BoundWorkspaceHost,val opened:CompletableFuture<WorkspaceRuntime>,val token:Any)
    private val entries=mutableMapOf<String,Entry>()
    private val retiring=mutableMapOf<Entry,CompletableFuture<Unit>>()
    private val monitor=Any()
    private var closed=false
    private var shutdown:CompletableFuture<Unit>?=null

    private fun stateDirectory(binding: DesktopWorkspaceBinding): File {
        val directory = directoryFor(identity(binding))
        require(directory.canonicalFile == directory && directory.toPath().startsWith(rootPath)) {
            "Workspace state identity follows another directory"
        }
        return directory
    }

    private val rootPath get() = stateRoot.canonicalFile.toPath()

    private fun ticketDatabase(binding: DesktopWorkspaceBinding): File {
        val database = File(stateDirectory(binding), "orchestrator.sqlite")
        require(database.canonicalFile == database && database.toPath().startsWith(rootPath))
        return database
    }

    /** The four counts and the 等你 list from one read-only transaction. */
    fun taskFacts(binding: DesktopWorkspaceBinding) = workspaceTaskFacts(ticketDatabase(binding))

    fun runtime(workspace:AssistantWorkspaceRef):CompletableFuture<WorkspaceRuntime> {
        val entry=try {
            val host=resolve(workspace);host.checkWorkspace(workspace)
            val identity=identity(host.binding)
            synchronized(monitor) {
                check(!closed) { "Desktop workspaces are shutting down" }
                val previous=entries[workspace.id]
                if(previous?.identity==identity && previous.host.binding==host.binding) {
                    previous
                } else {
                    previous?.let { stopEntry(it) }
                    val barriers=retiring.filterKeys { it.host.binding.workspace.id==workspace.id }.values.toList()
                    val barrier=CompletableFuture.allOf(*barriers.toTypedArray())
                    val registered=CompletableFuture<Unit>()
                    val token=Any()
                    val opened=barrier.thenCompose{registered}.thenApplyAsync({
                        synchronized(monitor) { check(!closed && entries[workspace.id]?.token===token) { "Workspace opening was cancelled or replaced" } }
                        host.checkWorkspace(workspace)
                        Files.createDirectories(stateRoot.toPath())
                        val directory=stateDirectory(host.binding)
                        val taskRoot=taskRootFor(host.binding).canonicalFile
                        val bound=host.binding
                        Files.createDirectories(directory.toPath())
                        WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace,directory,initialSettings(bound),taskRoot=taskRoot,
                            prepare={ store->prepare(bound,directory,taskRoot,store) }),host)
                    },io)
                    Entry(identity,host,opened,token).also { entries[workspace.id]=it;registered.complete(Unit) }
                }
            }
        } catch(failure:Throwable) { return CompletableFuture.failedFuture(failure) }
        return entry.opened.thenCompose { runtime->runtime.ready.thenApply {
            synchronized(monitor) { check(!closed && entries[workspace.id]===entry) { "Workspace was replaced while opening" } }
            entry.host.checkWorkspace(workspace);runtime
        } }.whenComplete { _,failure->if(failure!=null) {
            stopEntry(entry)
            synchronized(monitor) {
                if(entries[workspace.id]===entry) entries.remove(workspace.id)
            }
        } }
    }
    private fun inside(root: File, path: String): File? {
        if (path.isEmpty() || path.any { it.isISOControl() } || File(path).isAbsolute) return null
        val base = root.toPath().toAbsolutePath().normalize()
        val target = base.resolve(path).normalize()
        if (target == base || !target.startsWith(base)) return null
        if (Files.exists(target, java.nio.file.LinkOption.NOFOLLOW_LINKS) &&
            !target.toRealPath().startsWith(base.toRealPath())) return null
        return target.toFile()
    }

    /** Actual committed records only. A query never creates a request or converts a legacy Ticket. */
    fun read(workspace:AssistantWorkspaceRef,query:String?=null,panelOffset:Long?=null,
             resultCards: ((Ticket, JSONArray) -> Map<String,String>)? = null):CompletableFuture<JSONObject> {
        if(query!=null && query.length>MAX_QUERY_CHARS)return CompletableFuture.failedFuture(IllegalArgumentException("Workspace query exceeds $MAX_QUERY_CHARS characters"))
        return runtime(workspace).thenCompose { runtime->runtime.command {
        val search=query?.trim()?.takeIf{it.isNotEmpty()}
        if(search!=null && listOf("ticket/","trigger/","receipt/").any(search::startsWith))
            return@command resourceView(runtime,search)
        val envelope=snapshotHeader(runtime)
        val foundTriggers=if(search==null)runtime.store.read.recentTriggers(limit=READ_LIMIT+1) else runtime.store.read.search(search,READ_LIMIT+1)
        val triggers=foundTriggers.take(READ_LIMIT)
        val matching=triggers.map{it.id}.toSet()
        val tickets:List<Ticket>
        val ticketsTotal:Int
        val ticketsHasMore:Boolean
        if(search==null) {
            val page=runtime.store.read.ticketPage(panelOffset ?: 0L,READ_LIMIT)
            tickets=page.items
            ticketsTotal=page.total
            ticketsHasMore=page.total>READ_LIMIT
            if(panelOffset!=null) {
                val first=panelOffset.coerceIn(0L,page.total.toLong())
                envelope.put("offset",panelOffset).put("has_more",first+tickets.size<page.total.toLong())
            }
        } else {
            val allTickets=runtime.store.tickets.list()
            val foundTickets=allTickets.filter { ticket-> ticket.id==search ||
                ticket.origin.triggerIds.any{it in matching} || ticket.inputs.any{it.triggerId in matching} || ticket.title.contains(search,ignoreCase=true) }
            val first=(panelOffset ?: 0L).coerceIn(0L,foundTickets.size.toLong()).toInt()
            tickets=foundTickets.subList(first,minOf(first+READ_LIMIT,foundTickets.size))
            ticketsTotal=allTickets.size
            ticketsHasMore=foundTickets.size>READ_LIMIT
            if(panelOffset!=null) envelope.put("offset",panelOffset).put("has_more",first+tickets.size<foundTickets.size)
        }
        val evaluations=runtime.store.threads.active().mapNotNull{it.evaluating}
        val pendingReplies=runtime.store.receipts.waiting().filter{search==null || it.message.ticketId in tickets.map{ticket->ticket.id}}
        envelope
            .put("engine",JSONObject().put("evaluatingCount",evaluations.size).put("evaluations",JSONArray(evaluations.take(READ_LIMIT).map {
                JSONObject().put("evalId",it.id).put("thread",it.threadKey).put("deadline",it.deadline).put("triggerCount",it.triggerIds.size)
            })))
            .put("triggers",JSONArray(triggers.map { triggerCard(it).also { card->
                it.url?.let{url->card.put("source_url",preview(url)).put("source_url_chars",url.length).put("source_url_read","trigger/${it.id}/url")}
            } }))
            .put("tickets",JSONArray(tickets.map { ticket ->
                projectTicket(runtime, ticket, workspace, panelOffset!=null).also { row ->
                    if (panelOffset!=null && resultCards!=null) verifiedItems(runtime,ticket)?.let { items ->
                        if (items.any { (it as? JSONObject)?.has("cardId")==true }) {
                            val cards = resultCards(ticket,items)
                            if (cards.isNotEmpty()) row.put("resultCards",JSONObject(cards))
                        }
                    }
                }
            })).put("tickets_total",ticketsTotal)
            .put("receipt",search?.let{runtime.store.receipts.get(it)?.let(::compactReceipt)})
            .put("waiting",JSONArray(pendingReplies.take(READ_LIMIT).map(::compactReceipt))).put("waiting_total",pendingReplies.size)
            .put("limits",JSONObject().put("recordsPerList",READ_LIMIT).put("queryCharacters",MAX_QUERY_CHARS)
                .put("pageCharacters",PAGE_CHARS).put("offsetUnit","utf16")
                .put("waitingHasMore",pendingReplies.size>READ_LIMIT).put("evaluationsHasMore",evaluations.size>READ_LIMIT)
                .put("ticketsHasMore",ticketsHasMore).put("triggersHasMore",foundTriggers.size>READ_LIMIT))
            .put("health",JSONObject(runtime.board.all.entries.take(READ_LIMIT).associate { (name,health)->name to JSONObject()
                .put("state",health.state).put("detail",health.detail.take(400)).put("detail_chars",health.detail.length).put("at",health.at) }))
        } }
    }
    private fun snapshotHeader(runtime: WorkspaceRuntime): JSONObject = runtime.config.workspace.let { workspace ->
        JSONObject().put("workspaceId", workspace.id).put("workspaceBinding", workspace.bindingId)
            .put("master", masterSnapshot(runtime))
    }

    private fun resourceView(runtime: WorkspaceRuntime, resource: String): JSONObject {
        val page = readPage(runtime, resource)
        return snapshotHeader(runtime).also { result ->
            page.keys().forEach { result.put(it, page.get(it)) }
            resultDeliverables(runtime, resource)?.let { result.put("deliverables", it) }
        }
    }

    private fun verifiedItems(runtime: WorkspaceRuntime, ticket: Ticket): JSONArray? {
        val report = latestReport(ticket)?.takeIf { it.state == "ready" } ?: return null
        return runtime.store.get(ReportDeliverables.storeKey(ticket.id, report.at)) as? JSONArray
    }

    /** A ticket result lists the files it delivered, each with the reference a hand-over names. */
    private fun resultDeliverables(runtime: WorkspaceRuntime, resource: String): JSONArray? {
        val parts = resource.substringBefore('#').split('/')
        if (parts.size != 3 || parts[0] != "ticket" || parts[2] != "result") return null
        val ticket = runtime.store.tickets.get(parts[1]) ?: return JSONArray()
        val stored = verifiedItems(runtime,ticket) ?: return JSONArray()
        return JSONArray((0 until stored.length()).map { index ->
            val item = stored.getJSONObject(index)
            if (item.optString("kind") == ReportDeliverables.CARD)
                JSONObject().put("name", item.getString("name")).put("kind", item.getString("kind"))
            else JSONObject(item.toString()).put("reference",
                runtime.config.workspace.superAgentResultRef("ticket/${ticket.id}/deliverable/${index + 1}").toJson())
        })
    }

    private fun projectTicket(runtime:WorkspaceRuntime,ticket:Ticket,workspace:AssistantWorkspaceRef,panel:Boolean)=ticketCard(ticket).also { card->
        val worker=workerSnapshot(runtime,ticket,panel)
        card.put("worker",worker)
            .put("resultReference",workspace.superAgentResultRef("ticket/${ticket.id}/result").toJson())
        HostFailures.read(runtime,ticket)?.let { failure->
            val code=failure.optString("code")
            val message=failure.optString("user_message")
            val detail=failure.optString("detail")
            val display = failure.optString("message").ifEmpty { HostFailure(code, message, detail).display }
            card.put("failure",JSONObject().put("code",code)
                .put("user_message",message)
                .put("message",display)
                .put("detail_read","ticket/${ticket.id}/failure-detail"))
        }
        (runtime.store.get(TaskWorkMigration.MIGRATION_FAILURE_PREFIX + ticket.id) as? JSONObject)
            ?.takeIf { it.optString("status") == "failed" }?.let { failure->
                card.put("migrationFailure",JSONObject().put("message",failure.optString("message"))
                    .put("detail_read","ticket/${ticket.id}/migration-detail"))
            }
        if(panel) {
            card.put("origin_trigger_id",ticket.origin.triggerId)
                .put("inputs",JSONArray(ticket.inputs.map { inputLine(ticket,it,worker=true) }))
            return@also
        }
        card.put("title",preview(ticket.title)).put("title_chars",ticket.title.length).put("title_read","ticket/${ticket.id}/title")
            .put("read","ticket/${ticket.id}/result").put("result_chars",latestReport(ticket)?.summary?.length ?: 0)
            .put("inputs_total",ticket.inputs.size).put("assignments_total",ticket.assignments.size)
            .put("state",viewState(ticket,worker))
        ticket.attention?.let { value->card.getJSONObject("attention").put("question",preview(value.question))
            .put("chars",value.question.length).put("read","ticket/${ticket.id}/attention") }
        ticket.ended?.let { value->val reason=value.reason ?: value.outcome
            card.getJSONObject("ended").put("reason",preview(reason)).put("chars",reason.length).put("read","ticket/${ticket.id}/end-reason") }
    }
    /** Worker facts are projected with the ticket so a stale assignment cannot masquerade as running. */
    private fun workerSnapshot(runtime:WorkspaceRuntime,ticket:Ticket,panel:Boolean):JSONObject = runtime.inbox.atomic {
        val sessionId=workerSessionId(ticket.id)
        val running=runtime.sessions.running(sessionId)
        val turnStatus=runtime.inbox.state(sessionId,"turn-status")?.let(::JSONObject)
        val lastError=if(turnStatus?.optString("state")=="failed") runtime.inbox.state(sessionId,"last-error")?.let(::JSONObject) else null
        val worker=JSONObject().put("exists",runtime.sessions.exists(sessionId))
            .put("running",running).put("turnStatus",turnStatus ?: JSONObject.NULL)
            .put("lastError",lastError ?: JSONObject.NULL)
        if(!panel) worker.put("sessionId",sessionId).put("needsResume",!running && runtime.sessions.needsResume(sessionId))
        if(running && ticket.ended==null && ticketCardState(ticket)=="working") worker.put("progress",runtime.sessions.progress(sessionId))
        // The ticket keeps only which program session it uses; the session itself is read from its program.
        runtime.inbox.state(sessionId,"model-continuation")?.let { saved -> runCatching { JSONObject(saved) }.getOrNull() }?.let { saved ->
            val owner=com.mindtravel.reduction.runtime.api.model.ModelBinding(saved.optString("provider"),saved.optString("model"),saved.optString("configuration"))
            agentSessionOf(com.mindtravel.reduction.runtime.api.model.ModelContinuation(owner,saved.optString("payload")))
        }?.let { worker.put("agentSession",it) }
        runtime.store.ticketExecutor(ticket.id)?.let { worker.put("executor",executorId(it)) }
        worker
    }
    private fun viewState(ticket:Ticket,worker:JSONObject):String {
        val base=ticketCardState(ticket)
        if(ticket.ended!=null || base.startsWith("person/") || base=="idle" || base=="working/queued")return base
        if(base=="working" && !worker.optBoolean("running"))return "interrupted"
        return base
    }
    private fun compactReceipt(receipt:Receipt)=JSONObject().put("id",receipt.message.id).put("status",receipt.status)
        .put("kind",receipt.message.kind).put("ticket_id",receipt.message.ticketId).put("preview",preview(receipt.message.text))
        .put("total_chars",receipt.message.text.length).put("read","receipt/${receipt.message.id}")

    /** Paging copies the current original verbatim. A revision in next_query refuses mixing report versions. */
    private fun readPage(runtime:WorkspaceRuntime,query:String):JSONObject {
        val pieces=query.split('#');require(pieces.size<=2) { "Use resource#offset or the returned next_query" }
        val resource=pieces.first();val cursor=pieces.getOrNull(1)?.split('@')
        require(cursor==null || cursor.size in 1..2) { "Invalid workspace page cursor" }
        val offset=if(cursor==null)0L else requireNotNull(cursor.first().toLongOrNull()) { "Page offset must be an integer" }
        require(offset>=0) { "Page offset cannot be negative" }
        val parts=resource.split('/')
        require(parts.size>=2 && parts[1].isNotBlank()) { "Missing workspace resource identity" }
        val text=when(parts.first()) {
            "ticket"->{
                require(parts.size in 2..3) { "Unknown ticket resource" }
                val ticket=requireNotNull(runtime.store.tickets.get(parts[1])) { "Ticket not found" }
                when(parts.getOrNull(2) ?: "result") {
                    "result"->latestReport(ticket)?.summary.orEmpty()
                    "title"->ticket.title
                    "attention"->ticket.attention?.question.orEmpty()
                    "end-reason"->ticket.ended?.let{it.reason ?: it.outcome}.orEmpty()
                    "failure-detail"->HostFailures.read(runtime,ticket)?.optString("detail").orEmpty()
                    "migration-detail"->((runtime.store.get(TaskWorkMigration.MIGRATION_FAILURE_PREFIX + ticket.id) as? JSONObject)
                        ?.optString("detail").orEmpty())
                    else->throw IllegalArgumentException("Unknown ticket resource")
                }
            }
            "trigger"->{
                require(parts.size==2 || parts.size==3 && parts[2]=="url") { "Unknown trigger resource" }
                val trigger=requireNotNull(runtime.store.triggers.get(parts[1])) { "Trigger not found" }
                if(parts.size==3)trigger.url.orEmpty() else trigger.text
            }
            "receipt"->{
                require(parts.size==2) { "Unknown receipt resource" }
                requireNotNull(runtime.store.receipts.get(parts[1])) { "Receipt not found" }.message.text
            }
            else->throw IllegalArgumentException("Unknown workspace resource")
        }
        val revision=key(text)
        cursor?.getOrNull(1)?.let { require(it==revision) { "Resource changed; read it again from the beginning" } }
        val start=offset.coerceAtMost(text.length.toLong()).toInt()
        require(start==0 || start==text.length || !text[start].isLowSurrogate() || !text[start-1].isHighSurrogate()) { "Page offset splits a Unicode character" }
        var end=(start.toLong()+PAGE_CHARS).coerceAtMost(text.length.toLong()).toInt()
        if(end<text.length && end>start && text[end-1].isHighSurrogate() && text[end].isLowSurrogate())end--
        val nextQuery = if (end < text.length) "$resource#$end@$revision" else null
        return JSONObject().put("resource",resource).put("offset",offset).put("offset_unit","utf16")
            .put("text",text.substring(start,end)).put("total_chars",text.length).put("revision",revision)
            .put("next_query",nextQuery ?: JSONObject.NULL)
            .put("nextReference",nextQuery?.let { runtime.config.workspace.superAgentResultRef(it).toJson() } ?: JSONObject.NULL)
    }
    /** Session facts are independent of an Engine evaluation or the runtime's ready health entry. */
    private fun masterSnapshot(runtime:WorkspaceRuntime):JSONObject {
        val id=runtime.masterId
        val running=runtime.sessions.running(id)
        return runtime.inbox.atomic {
            val stored=runtime.inbox.session(id)
            val turnStatus=runtime.inbox.state(id,"turn-status")?.let(::JSONObject)
            val lastError=runtime.inbox.state(id,"last-error")?.let(::JSONObject)
            val nextTurn=runtime.inbox.messages(id,SessionBox.nextTurn).size
            val nextStep=runtime.inbox.messages(id,SessionBox.nextStep).size
            val needsResume=!running && runtime.sessions.needsResume(id)
            val reasons=mutableListOf<String>()
            if(needsResume) {
                turnStatus?.optString("state")?.takeIf{it in setOf("running","failed","interrupted")}?.let{reasons+=it}
                if(nextTurn+nextStep>0)reasons+="unread_input"
            }
            JSONObject().put("id",id).put("exists",runtime.sessions.exists(id)).put("persisted",stored!=null)
                .put("running",running).put("turnStatus",turnStatus ?: JSONObject.NULL)
                .put("pending",JSONObject().put("nextTurn",nextTurn).put("nextStep",nextStep))
                .put("needsResume",needsResume).put("recovery",JSONObject().put("needed",needsResume).put("reasons",JSONArray(reasons)))
                .put("lastError",lastError ?: JSONObject.NULL)
        }
    }
    fun stop(workspace:AssistantWorkspaceRef):CompletableFuture<Unit> = stopMatching(workspace) { it.host.binding.workspace==workspace }
    /** An old authority must not stop an already-installed replacement of the same persistent machine. */
    fun stop(binding:DesktopWorkspaceBinding):CompletableFuture<Unit> = stopMatching(binding.workspace) { it.host.binding==binding }
    /** A refresh can retire its old catalog entry after another call has already retired its owner. */
    fun stopIfOwned(binding:DesktopWorkspaceBinding):CompletableFuture<Unit> =
        stopMatching(binding.workspace,requireOwner=false) { it.host.binding==binding }
    private fun stopMatching(workspace:AssistantWorkspaceRef,requireOwner:Boolean=true,matches:(Entry)->Boolean):CompletableFuture<Unit> = synchronized(monitor) {
        val entry=entries[workspace.id]
        val owned=retiring.keys.filter(matches).toMutableList()
        if(entry!=null && matches(entry)) { entries.remove(workspace.id);owned+=entry }
        else if(requireOwner)require(entry==null || owned.isNotEmpty()) { "Cannot stop a replacement binding" }
        val work=owned.distinct().map { stopEntry(it,retry=true) }
        CompletableFuture.allOf(*work.toTypedArray()).thenApply { Unit }
    }
    /** A failed entry remains owned. Reads only wait; an explicit stop may retry its cleanup. */
    private fun stopEntry(entry:Entry,retry:Boolean=false):CompletableFuture<Unit> = synchronized(monitor) {
        retiring[entry]?.let { if(!retry || !it.isCompletedExceptionally)return@synchronized it }
        val result=CompletableFuture<Unit>()
        retiring[entry]=result
        entry.opened.handle { runtime,_->runtime?.stop() ?: CompletableFuture.completedFuture(Unit) }.thenCompose{it}
            .whenComplete { _,failure->
                synchronized(monitor) { if(failure==null && retiring[entry]===result)retiring.remove(entry) }
                if(failure==null)result.complete(Unit)else result.completeExceptionally(failure)
            }
        result
    }
    fun shutdown():CompletableFuture<Unit> = synchronized(monitor) {
        shutdown?.let{if(!it.isCompletedExceptionally)return@synchronized it}
        closed=true
        val work=(entries.values.toList()+retiring.keys.toList()).distinct().map { stopEntry(it,retry=true) }
        CompletableFuture.allOf(*work.toTypedArray()).thenApply { Unit }.also { shutdown=it }
    }
    override fun close() { shutdown().join() }
    companion object {
        private const val READ_LIMIT=30
        private const val MAX_QUERY_CHARS=1024
        private const val PAGE_CHARS=4000
        fun identity(binding:DesktopWorkspaceBinding)=binding.stateDirectoryName
    }
}
