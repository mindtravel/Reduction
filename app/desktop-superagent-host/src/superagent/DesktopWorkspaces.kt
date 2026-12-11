package com.mindtravel.reduction.app.desktopsuperagent.superagent


import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Receipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionBox
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntimeConfig
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.ticketCardState
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.workerSessionId
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.triggerCard
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantIngressReceipt
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantMessageRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.AssistantWorkspaceRef
import com.mindtravel.reduction.plugin.harness.superagent.runtime.host.assistant.submitAssistant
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
    private val directoryFor:(String)->File = { identity -> File(File(stateRoot.canonicalFile,"superagent-workspaces"),identity) }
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

    fun taskCounts(binding: DesktopWorkspaceBinding) = workspaceTaskCounts(ticketDatabase(binding))

    fun hasOpenAttention(binding: DesktopWorkspaceBinding) = workspaceHasOpenAttention(ticketDatabase(binding))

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
                        Files.createDirectories(directory.toPath())
                        WorkspaceRuntime.open(WorkspaceRuntimeConfig(workspace,directory,initialSettings(host.binding)),host)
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
    fun submit(workspace:AssistantWorkspaceRef,reference:AssistantMessageRef,brief:String):CompletableFuture<AssistantIngressReceipt> =
        runtime(workspace).thenCompose { runtime->
            val host=synchronized(monitor) { requireNotNull(entries[workspace.id]).host }
            runtime.submitAssistant(reference,brief,host.assistantIngress)
        }

    fun readReference(reference: WorkspaceResultRef): CompletableFuture<JSONObject> =
        runtime(reference.workspace).thenCompose { runtime ->
            runtime.command { resourceView(runtime, reference.resource) }
        }

    /**
     * The bytes of one verified deliverable a ticket reported, re-read under the current binding.
     * The report's own item is found first; a file that has since gone or changed is refused.
     */
    fun readDeliverable(reference: WorkspaceResultRef): CompletableFuture<ByteArray> =
        runtime(reference.workspace).thenCompose { runtime ->
            val host = synchronized(monitor) { requireNotNull(entries[reference.workspace.id]) { "工作区已关闭" } }.host
            host.checkWorkspace(reference.workspace)
            runtime.command { deliverableTarget(runtime, host, reference) }
                .thenApplyAsync({ target -> target.read() }, io)
        }

    private class DeliverableTarget(private val file: File, private val size: Long, private val sha256: String) {
        fun read(): ByteArray {
            require(file.isFile) { "交付的文件已经不在了" }
            val bytes = file.readBytes()
            require(bytes.size.toLong() == size) { "交付的文件大小已经变了" }
            val digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            require(digest == sha256) { "交付的文件内容已经变了" }
            return bytes
        }
    }

    private fun deliverableTarget(runtime: WorkspaceRuntime, host: BoundWorkspaceHost,
                                  reference: WorkspaceResultRef): DeliverableTarget {
        val parts = reference.resource.split('/')
        require(parts.size == 4 && parts[0] == "ticket" && parts[1].isNotBlank() && parts[2] == "deliverable") {
            "交付物引用无效"
        }
        val index = parts[3].toIntOrNull() ?: throw IllegalArgumentException("交付物引用无效")
        require(index >= 1) { "交付物引用无效" }
        val ticket = requireNotNull(runtime.store.tickets.get(parts[1])) { "那个工单已经不存在" }
        val report = latestReport(ticket) ?: throw IllegalArgumentException("那个工单还没有结果")
        require(report.state == "ready") { "那个工单最新的结果还不是完成状态" }
        val items = runtime.store.get(ReportDeliverables.storeKey(ticket.id, report.at)) as? JSONArray
            ?: throw IllegalArgumentException("这次结果没有可携带的文件清单")
        require(index <= items.length()) { "交付物编号不属于这次结果" }
        val item = items.getJSONObject(index - 1)
        val kind = item.getString("kind")
        require(kind == ReportDeliverables.FILE || kind == ReportDeliverables.ATTACHMENT) {
            "这是卡片交付，没有文件；请在需求正文里写卡片名称"
        }
        val folder = if (kind == ReportDeliverables.FILE) host.workspaceRoot() else {
            val directory = requireNotNull(ticket.execution?.directory?.takeIf { it.isNotBlank() }) { "那个工单没有草稿目录" }
            host.executionDirectory(directory)
        }
        val file = inside(folder, item.getString("name")) ?: throw IllegalArgumentException("交付的位置已经不在工作区里")
        require(file.isFile) { "交付的文件已经不在了" }
        return DeliverableTarget(file, item.getLong("size"), item.getString("sha256"))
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
    fun read(workspace:AssistantWorkspaceRef,query:String?=null):CompletableFuture<JSONObject> {
        if(query!=null && query.length>MAX_QUERY_CHARS)return CompletableFuture.failedFuture(IllegalArgumentException("Workspace query exceeds $MAX_QUERY_CHARS characters"))
        return runtime(workspace).thenCompose { runtime->runtime.command {
        val search=query?.trim()?.takeIf{it.isNotEmpty()}
        if(search!=null && listOf("ticket/","trigger/","receipt/").any(search::startsWith))
            return@command resourceView(runtime,search)
        val envelope=snapshotHeader(runtime)
        val foundTriggers=if(search==null)runtime.store.read.recentTriggers(limit=READ_LIMIT+1) else runtime.store.read.search(search,READ_LIMIT+1)
        val triggers=foundTriggers.take(READ_LIMIT)
        val matching=triggers.map{it.id}.toSet()
        val allTickets=runtime.store.tickets.list()
        val foundTickets=allTickets.filter { ticket-> search==null || ticket.id==search ||
            ticket.origin.triggerIds.any{it in matching} || ticket.inputs.any{it.triggerId in matching} || ticket.title.contains(search,ignoreCase=true) }
        val tickets=foundTickets.take(READ_LIMIT)
        val evaluations=runtime.store.threads.active().mapNotNull{it.evaluating}
        val pendingReplies=runtime.store.receipts.waiting().filter{search==null || it.message.ticketId in tickets.map{ticket->ticket.id}}
        envelope
            .put("engine",JSONObject().put("evaluatingCount",evaluations.size).put("evaluations",JSONArray(evaluations.take(READ_LIMIT).map {
                JSONObject().put("evalId",it.id).put("thread",it.threadKey).put("deadline",it.deadline).put("triggerCount",it.triggerIds.size)
            })))
            .put("triggers",JSONArray(triggers.map { triggerCard(it).also { card->
                it.url?.let{url->card.put("source_url",preview(url)).put("source_url_chars",url.length).put("source_url_read","trigger/${it.id}/url")}
            } }))
            .put("tickets",JSONArray(tickets.map { compactTicket(runtime, it, workspace) })).put("tickets_total",allTickets.size)
            .put("receipt",search?.let{runtime.store.receipts.get(it)?.let(::compactReceipt)})
            .put("waiting",JSONArray(pendingReplies.take(READ_LIMIT).map(::compactReceipt))).put("waiting_total",pendingReplies.size)
            .put("limits",JSONObject().put("recordsPerList",READ_LIMIT).put("queryCharacters",MAX_QUERY_CHARS)
                .put("pageCharacters",PAGE_CHARS).put("offsetUnit","utf16")
                .put("waitingHasMore",pendingReplies.size>READ_LIMIT).put("evaluationsHasMore",evaluations.size>READ_LIMIT)
                .put("ticketsHasMore",foundTickets.size>READ_LIMIT).put("triggersHasMore",foundTriggers.size>READ_LIMIT))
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

    /** A ticket result lists the files it delivered, each with the reference a hand-over names. */
    private fun resultDeliverables(runtime: WorkspaceRuntime, resource: String): JSONArray? {
        val parts = resource.substringBefore('#').split('/')
        if (parts.size != 3 || parts[0] != "ticket" || parts[2] != "result") return null
        val ticket = runtime.store.tickets.get(parts[1]) ?: return JSONArray()
        val report = latestReport(ticket)?.takeIf { it.state == "ready" } ?: return JSONArray()
        val stored = runtime.store.get(ReportDeliverables.storeKey(ticket.id, report.at)) as? JSONArray ?: return JSONArray()
        return JSONArray((0 until stored.length()).map { index ->
            val item = stored.getJSONObject(index)
            if (item.optString("kind") == ReportDeliverables.CARD)
                JSONObject().put("name", item.getString("name")).put("kind", item.getString("kind"))
            else JSONObject(item.toString()).put("reference",
                runtime.config.workspace.superAgentResultRef("ticket/${ticket.id}/deliverable/${index + 1}").toJson())
        })
    }

    private fun compactTicket(runtime:WorkspaceRuntime,ticket:Ticket,workspace:AssistantWorkspaceRef)=ticketCard(ticket).also { card->
        val worker=workerSnapshot(runtime,ticket)
        card.put("title",preview(ticket.title)).put("title_chars",ticket.title.length).put("title_read","ticket/${ticket.id}/title")
            .put("read","ticket/${ticket.id}/result").put("result_chars",latestReport(ticket)?.summary?.length ?: 0)
            .put("resultReference",workspace.superAgentResultRef("ticket/${ticket.id}/result").toJson())
            .put("inputs_total",ticket.inputs.size).put("assignments_total",ticket.assignments.size)
            .put("worker",worker)
            .put("state",viewState(ticket,worker))
        HostFailures.read(runtime,ticket)?.let { failure->
            card.put("failure",JSONObject().put("code",failure.optString("code"))
                .put("user_message",failure.optString("user_message"))
                .put("detail_read","ticket/${ticket.id}/failure-detail"))
        }
        ticket.attention?.let { value->card.getJSONObject("attention").put("question",preview(value.question))
            .put("chars",value.question.length).put("read","ticket/${ticket.id}/attention") }
        ticket.ended?.let { value->val reason=value.reason ?: value.outcome
            card.getJSONObject("ended").put("reason",preview(reason)).put("chars",reason.length).put("read","ticket/${ticket.id}/end-reason") }
    }
    /** Worker facts are projected with the ticket so a stale assignment cannot masquerade as running. */
    private fun workerSnapshot(runtime:WorkspaceRuntime,ticket:Ticket):JSONObject = runtime.inbox.atomic {
        val sessionId=workerSessionId(ticket.id)
        val running=runtime.sessions.running(sessionId)
        val turnStatus=runtime.inbox.state(sessionId,"turn-status")?.let(::JSONObject)
        val lastError=runtime.inbox.state(sessionId,"last-error")?.let(::JSONObject)
        val needsResume=!running && runtime.sessions.needsResume(sessionId)
        JSONObject().put("sessionId",sessionId).put("exists",runtime.sessions.exists(sessionId))
            .put("running",running).put("turnStatus",turnStatus ?: JSONObject.NULL)
            .put("lastError",lastError ?: JSONObject.NULL).put("needsResume",needsResume)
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
