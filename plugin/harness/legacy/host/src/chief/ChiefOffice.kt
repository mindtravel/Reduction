package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardOrganizationWork
import com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementAction
import com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementAuthorization
import com.mindtravel.reduction.plugin.harness.legacy.host.management.ManagementCapability
import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagementHost
import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagementRequests
import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagementTools
import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManager
import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagerHostAdapter
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.LegacyOrderEvidence
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceCallAudit
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.LegacyWorkspaceServices
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.MaterialKind
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.SelectedMaterial
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketMaterialAccess
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketToolResources
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketTopics
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceArtifactAccess
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceQuestions
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceTicketProtocol
import com.mindtravel.reduction.runtime.chat.model.toModelInput

import com.mindtravel.reduction.runtime.chat.model.ToolLifetime

import com.mindtravel.reduction.runtime.lifecycle.loop.ModelLoop

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessPolicy

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessHooks

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools

import com.mindtravel.reduction.runtime.loading.tool.ToolProblem

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceShellTool

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan

import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess

import com.mindtravel.reduction.runtime.tool.asHarnessTools

import com.mindtravel.reduction.runtime.tool.ToolCardSnapshot

import com.mindtravel.reduction.runtime.tool.ToolMaterials

import com.mindtravel.reduction.runtime.tool.ToolCatalog

import com.mindtravel.reduction.runtime.tool.ToolBinding

import com.mindtravel.reduction.runtime.workspace.PaperOriginal




import com.mindtravel.reduction.runtime.workspace.TicketPaperArtifacts


import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.WorkspaceSourcePages
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
import com.mindtravel.reduction.plugin.harness.shared.WorkspaceCardExchange

import com.mindtravel.reduction.runtime.loading.tool.deliverySnapshot

import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.runtime.loading.tool.PdfSource

import com.mindtravel.reduction.plugin.harness.legacy.node.domain.QuestionWording

import com.mindtravel.reduction.plugin.harness.shared.QuestionPresentation

import com.mindtravel.reduction.plugin.harness.shared.QuestionStore
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardPlan
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceHandoff
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAttachmentCapture
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary
import com.mindtravel.reduction.runtime.permissions.WorkspaceOfficeSettings
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.PackagedNodeHarness
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.StaffResult
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.WorkspaceNodeAttempt
import com.mindtravel.reduction.plugin.harness.legacy.node.engine.NodeReview
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Explicit desktop handoffs only. A project lane owns one ticket at a time; staff cannot dispatch. */
class ChiefOffice(
    private val dir: File,
    private val settings: () -> WorkspaceOfficeSettings,
    private val gateway: ChatGateway,
    private val orders: WorkOrders,
    private val materials: PersonalMaterials,
    private val ledger: LegacyOrderEvidence,
    private val services: LegacyWorkspaceServices,
    private val toolPlugins: CompanyToolPlugins,
    private val protectedRoots: List<File>,
    directoryFactory: (ChiefOffice) -> StaffDirectory,
    private val updateWorkspaceAccess: ((String, String, Boolean) -> Unit)?,
    private val chatAttachments: WorkspaceAttachmentCapture?,
) {
    internal val topicCatalog = TicketTopics { services.configDirectory }
    internal fun localPath(path: String) = services.localPath(path)

    private val hostChannel = FileChannel.open(Files.createDirectories(dir.toPath()).resolve("host.lock"),
        StandardOpenOption.CREATE, StandardOpenOption.WRITE)
    private val hostLock = try {
        val lock = try { hostChannel.tryLock() } catch (_: OverlappingFileLockException) { null }
        lock ?: error("工作区主管已在其他进程运行")
    } catch (failure: Throwable) {
        hostChannel.close()
        throw failure
    }
    private val store = try {
        services.ticketStore(dir, topicCatalog) { ticket ->
            val project = ticket.getString("project")
            val bound = File(ticket.getString("root"))
            WorkspaceArtifactAccess(bound, cardPolicy(project, bound)) {
                check(root(project).toFile() == bound && cardGrants(project).usePersonalCards == ticket.optBoolean("usePersonalCards")) {
                    "工作区的交付读取授权已变化"
                }
            }
        }
    } catch (error: Throwable) {
        try { hostChannel.close() } catch (close: Throwable) { error.addSuppressed(close) }
        throw error
    }
    private val inbox = WorkspaceQuestions(store,orders)
    private val managementJournal by lazy { services.journal(File(dir, "management")) }
    private val taskManager by lazy {
        TaskManager(store, orders, managementJournal,
            onTaskChanged = { id ->
                runCatching { store.detail(id) }.getOrNull()?.let { refreshDocuments(it.getString("project"), it.getString("root")) }
                schedule()
            },
            onCancellationRequested = { id ->
                activeExecutions[id]?.cancel()
                runCatching { store.detail(id) }.getOrNull()?.let { refreshDocuments(it.getString("project"), it.getString("root")) }
                schedule()
            })
    }
    private val pool = Executors.newFixedThreadPool(4) { r -> Thread(r,"workspace-chief").apply { isDaemon=true } }
    private val lanes = mutableSetOf<String>()
    private val activeExecutions = ConcurrentHashMap<String, CancelSignal>()
    private val unconfirmedShells = ConcurrentHashMap.newKeySet<String>()
    private val closeLock = Any()
    @Volatile private var stopping = false
    @Volatile private var taskManagementHost: TaskManagementHost? = null
    @Volatile private var taskManagementAuthorization: (() -> ManagementAuthorization?)? = null

    private val organizer=CardOrganizationWork(materials) { services.context(it) }
    val directory by lazy { directoryFactory(this) }
    private val documents=ChiefReportFiles(File(dir,"reports"),store,::workspaceOrders)
    private fun workspaceOrders(project:String,root:String):List<JSONObject> {
        val tickets=store.summaries(project,root)
        val grouped=(0 until tickets.length()).map(tickets::getJSONObject).filter { it.has("orderId") }.groupBy { it.getString("orderId") }
        return orders.rows(project).onEach { orders.applyProgress(it,grouped[it.getString("id")].orEmpty()) }
    }
    private fun refreshDocuments(project:String,root:String) {
        runCatching { documents.refresh(project,root) }.onFailure {
            System.err.println("Chief report export failed: "+it.javaClass.simpleName)
        }
    }
    init {
        try {
            store.recover()
            for((project,root) in store.reportScopes())refreshDocuments(project,root)
            syncBindings()
            installTaskManagement(TaskManagerHostAdapter(taskManager))
            schedule()
        } catch (error: Throwable) {
            try { close() } catch (close: Throwable) { if (close !== error) error.addSuppressed(close) }
            throw error
        }
    }

    fun syncBindings() {
        val currentSettings = settings()
        for ((id, cancellation) in activeExecutions) {
            val ticket = store.detail(id)
            if (ticket.getString("status") != "running") continue
            val project = ticket.getString("project")
            if (readableRoot(project, currentSettings) == ticket.getString("root")) continue
            val epoch = ticket.getInt("epoch")
            try {
                store.requestCancellation(id) { current ->
                    check(activeExecutions[id] === cancellation)
                    check(current.getInt("epoch") == epoch && current.getString("status") == "running")
                    check(readableRoot(project, settings()) != current.getString("root"))
                }
            } catch (changed: IllegalStateException) {
                // A completed or replaced execution cannot revoke a newer owner.
                if (activeExecutions[id] === cancellation && store.isAttemptRunning(id, epoch)) throw changed
            } finally {
                // Intent is not a stopped receipt: the owner still reports executionReturned after cleanup.
                cancellation.cancel()
            }
        }
        for(grant in projects()){
            val folder=services.localPath(grant.path)
            if(folder.isAbsolute && folder.isDirectory)refreshDocuments(grant.projectId,folder.canonicalPath)
        }
        onNotificationReady?.invoke()
    }

    fun recordEvidence(args:JSONObject) {
        val project=args.getString("project")
        val base=root(project).toString()
        val order=args.getString("order")
        val request=UUID.fromString(args.getString("request")).toString()
        val ticket=args.optString("ticket")
        if(ticket.isNotEmpty()){
            val t=store.detail(ticket)
            require(t.getString("project")==project && t.getString("root")==base && t.getString("status")=="done") { "只能关联当前工作区已经交付的尝试" }
            require(t.optString("orderId").let { it.isEmpty() || it==order }) { "这次尝试已经归入另一张工单" }
        }
        orders.addEvidence(project,order,base,request,args.getString("source"),args.getString("note").trim(),
            if(ticket.isEmpty()) "" else "chief/$ticket")
        refreshDocuments(project,base)
    }
    private fun projects() = settings().agentDirectories.filter { it.projectId.isNotBlank() }
    private fun root(project: String): Path {
        val cfg=settings()
        return boundRoot(project,cfg)
    }
    private fun boundRoot(project:String,cfg:WorkspaceOfficeSettings):Path {
        require(project.isNotBlank()) { "请选择已绑定的工作区" }
        val grant=cfg.agentDirectories.singleOrNull { it.projectId==project } ?: error("工作区未绑定或绑定重复")
        return services.localPath(grant.path).toPath().toRealPath().also { require(Files.isDirectory(it)) }
    }
    private fun cardGrants(project: String) = WorkflowPolicy.workspace(project)
    private fun cardAllowed(project: String, action: String, name: String): Boolean =
        WorkflowPolicy.allows(WorkflowRole.PERSONAL, "card") && cardGrants(project).permits(action, name)

    private fun cardPolicy(project: String, root: File) =
        services.workspace(project, root).authorization

    fun materialsEnabled(project:String)=WorkflowPolicy.workspace(project).permitsTool("read_selected_materials") && WorkflowPolicy.personalProject(project) && WorkflowPolicy.allows(WorkflowRole.PERSONAL,"read_selected_materials")
    fun materialOptions(args:JSONObject):JSONObject {
        val project=args.getString("project")
        root(project)
        require(materialsEnabled(project)) { "当前工作区未启用应用资料" }
        return materials.options(args.getString("kind"),args.optString("query"),args.optInt("offset",0))
    }
    fun organizeEnabled(project:String)=materialsEnabled(project) && WorkflowPolicy.workspace(project).permitsTool("organize_cards") && WorkflowPolicy.allows(WorkflowRole.PERSONAL,"organize_cards")
    fun reviseOrganization(args:JSONObject) {
        val project=args.getString("project")
        val id=args.getString("id")
        val request=UUID.fromString(args.getString("request")).toString()
        val batch=args.getString("batch")
        val feedback=args.optString("feedback").trim()
        require(feedback.length<=2000 && organizeEnabled(project))
        val scope=root(project).toString()
        store.update(id) { t ->
            WorkspaceTicketProtocol.requireCurrent(t)
            require(t.getString("project")==project && t.getString("root")==scope)
            val receipts=t.optJSONObject("revisionRequests") ?: JSONObject()
            val key=digest(JSONArray(listOf(batch,feedback)).toString().toByteArray())
            if(receipts.has(request)){
                require(receipts.getString(request)==key) { "该请求已用于其他修改意见" }
                return@update
            }
            require(t.getString("status")=="done" && t.getString("proposalBatch")==batch) { "请查看当前整理建议" }
            val proposals=t.getJSONArray("proposals")
            val accepted=(0 until proposals.length()).map(proposals::getJSONObject).filter { it.has("receipt") }.map { it.getInt("card") }.toSet()
            val refs=t.optJSONArray("organizationMaterials") ?: t.getJSONArray("materials")
            val remaining=(0 until refs.length()).filter { refs.getJSONObject(it).getString("kind")=="card" && it !in accepted && !refs.getJSONObject(it).optBoolean("approved") }
            require(remaining.isNotEmpty()) { "选中的卡片都已经确认" }
            val current=materials.capture(project,scope,remaining.map { SelectedMaterial(MaterialKind.CARD,refs.getJSONObject(it).getString("key")) })
            val byName=(0 until current.length()).map(current::getJSONObject).associateBy { it.getString("key") }
            for(i in remaining)refs.put(i,byName.getValue(refs.getJSONObject(i).getString("key")))
            for(i in accepted)refs.getJSONObject(i).put("approved",true)
            t.put("revisionRequests",receipts.put(request,key)).put("revisionNote",feedback)
                .put("status","queued").put("phase","已提交修改意见").put("summary","正在按当前原文重新拟定建议。")
            t.put("toolCall", toolCall("organize_cards", JSONObject()))
            t.remove("proposals");t.remove("proposalBatch");t.remove("result")
        }
        schedule()
    }

    fun approveOrganization(args:JSONObject,cards:WorkspaceCardLibrary,hasPendingDraft:(String,String)->Boolean):JSONObject {
        val project=args.getString("project")
        val id=args.getString("id")
        val slot=args.get("card")
        require(slot is Int && organizeEnabled(project)) { "请选择个人工作区中的整理提案" }
        val scope=root(project).toString()
        var receipt=""
        store.update(id) { t ->
            require(t.getString("project")==project && t.getString("root")==scope && t.getString("status")=="done") { "提案不在当前工作区" }
            require(t.getString("proposalBatch")==args.getString("batch")) { "请查看当前版本的整理建议" }
            val proposals=t.getJSONArray("proposals")
            val proposal=(0 until proposals.length()).map(proposals::getJSONObject).single { it.getInt("card")==slot }
            val firstApproval=!proposal.has("receipt")
            synchronized(cards) {
                val target = (t.optJSONArray("organizationMaterials") ?: t.getJSONArray("materials")).getJSONObject(slot).getString("key")
                require(cardAllowed(project, "edit", cards.pathOf(target))) { "工作区没有该卡的编辑权限" }
                if (firstApproval) {
                    val saved = requireNotNull(cards.document(target)) { "卡片已删除" }
                    require(!hasPendingDraft(target, saved)) { "这张卡有尚未保存的编辑，请先保存或撤销草稿，再核对整理建议" }
                }
                receipt=organizer.confirm(project,scope,t,slot,args.getString("revision"),cards)
                if(firstApproval) {
                    val name=(t.optJSONArray("organizationMaterials") ?: t.getJSONArray("materials")).getJSONObject(slot).getString("key")
                    val delivery = cards.deliverySnapshot(name)
                    CardDeliveries.record(workDir(project,id), t, delivery.cardId, delivery)
                    t.getJSONObject("deliveredCards").getJSONObject(delivery.cardId).put("href", "#card=" + delivery.cardId)
                }
            }
            val applied=(0 until proposals.length()).count { proposals.getJSONObject(it).has("receipt") }
            if(applied==proposals.length()) t.put("phase","卡片整理已确认").put("summary","已确认 "+applied+" 张卡的整理建议。")
            else t.put("summary","已确认 "+applied+" 张卡，其余整理建议待确认。")
        }
        refreshDocuments(project,scope)
        return JSONObject().put("receipt",receipt)
    }

    private fun researchEnabled(project: String, tool: String) = toolPlugins.permits(tool) && WorkflowPolicy.workspace(project).permitsTool(tool) &&
        (WorkflowPolicy.allows(WorkflowRole.STAFF, tool) || WorkflowPolicy.personalProject(project) && WorkflowPolicy.allows(WorkflowRole.PERSONAL, tool))
    fun canSavePaper(project: String) = WorkflowPolicy.allows(WorkflowRole.PERSONAL, "card") &&
        cardGrants(project).let { it.permitsTool("card") && "edit" in it.card }
    fun discoveryEnabled(project: String) = researchEnabled(project, "alphaxiv_discover")
    fun paperEnabled(project: String) = researchEnabled(project, "arxiv_pdf")
    private fun workDir(project: String, ticket: String) = File(dir,"work/"+digest(project.toByteArray()).take(20)+"/"+ticket)

    private fun projectOriginals(project: String) = File(dir, "source-originals/" + digest(project.toByteArray()))
    private fun taskOriginals(project: String, ticket: String) = TaskOriginals(projectOriginals(project), workDir(project, ticket))

    private fun originalAccess(ticket: JSONObject, ref: TaskOriginals.Ref) {
        val project = ticket.getString("project")
        val bound = root(project)
        require(bound.toString() == ticket.getString("root")) { "工单与当前工作区不匹配" }
        val policy = cardPolicy(project, bound.toFile())
        val cardTitle = ref.cardTitle
        if (cardTitle == null) {
            if (ref.source == "chat_attachment" || ref.kind == "output" && ref.source == "work") policy.requireBinding()
            else {
                val pages = WorkspaceSourcePages(bound.toFile(), policy::requireFile, policy::requireBinding)
                policy.requireSnapshotFile(pages.snapshotPath(ref.path, artifact = ref.kind == "output").toFile())
            }
        } else policy.requireDelivery(cardTitle)
    }

    private fun originals(ticket: JSONObject): JSONArray {
        val project = ticket.getString("project")
        val id = ticket.getString("id")
        return JSONArray(taskOriginals(project, id).references(ticket).filter {
            runCatching { originalAccess(ticket, it) }.isSuccess
        }.map { it.json(project, id) })
    }

    fun taskOriginal(args: JSONObject): JSONObject {
        val project = args.getString("project")
        val id = UUID.fromString(args.getString("ticket")).toString()
        val ticket = store.detail(id)
        require(ticket.getString("project") == project && ticket.getString("root") == root(project).toString()) {
            "工单与当前工作区不匹配"
        }
        val originals = taskOriginals(project, id)
        val originalId = args.getString("id")
        val sha = args.optString("sha256")
        val ref = requireNotNull(originals.references(ticket).singleOrNull { it.id == originalId && (sha.isEmpty() || it.sha256 == sha) }
            ?: if (sha.isNotEmpty()) store.reportOriginal(project, ticket.getString("root"), id, originalId, sha) else null) {
            "找不到工单原件"
        }
        require(!args.has("sha256") || args.getString("sha256") == ref.sha256) { "原件版本已变化，请重新打开工单" }
        originalAccess(ticket, ref)
        return originals.page(ref, args.optLong("offset", 0)).also { originalAccess(ticket, ref) }
    }

    fun taskOriginalOptions(args: JSONObject): JSONObject {
        val project = args.getString("project")
        val bound = root(project).toFile()
        val policy = cardPolicy(project, bound)
        val pages = WorkspaceSourcePages(bound, policy::requireFile, policy::requireBinding)
        return pages.originalOptions(args.optString("ref").ifEmpty { WorkspaceSourcePages.ROOT }, args.optInt("offset", 0))
    }
    private fun paperReceipt(project: String, ticket: JSONObject, sha: String, identifier: String = ""): JSONObject {
        require(paperEnabled(project) && ticket.getString("project")==project && ticket.getString("root")==root(project).toString()) { "工单已离开授权工作区" }
        require(ticket.getString("status")=="done" && sha.isNotBlank())
        return TicketPaperArtifacts.list(ticket).firstOrNull { it.getString("pdfSha256") == sha && (identifier.isEmpty() || it.getString("arxivId") == identifier) } ?: error("请核对原件版本")
    }
    fun paperOriginal(project: String, id: String, sha: String): ByteArray {
        val ticket = store.detail(id)
        val row = paperReceipt(project, ticket, sha)
        val path = TicketPaperArtifacts.folder(workDir(project,id), ticket, row.getString("arxivId")).toPath()
        return PaperOriginal.verifiedOriginal(path.resolve("original.pdf"),sha)
    }

    fun approvePaper(project: String, id: String, sha: String, cards: WorkspaceCardLibrary, identifier: String = ""): String {
        require(canSavePaper(project)) { "当前工作区未启用卡片保存" }
        var name = ""
        store.update(id) { ticket ->
            val row = paperReceipt(project, ticket, sha, identifier)
            require(cardAllowed(project, "edit", PaperOriginal.cardName(row.getString("arxivId")))) { "工作区没有该卡的编辑权限" }
            name = row.optString("card")
            if (name.isEmpty()) synchronized(cards) {
                val identifier = row.getString("arxivId")
                val path = TicketPaperArtifacts.folder(workDir(project,id), ticket, identifier).toPath()
                val papers = TicketPaperArtifacts.list(ticket)
                val saved = services.publishPaper(cards, identifier, path.resolve("original.pdf"), sha)
                val delivery = cards.deliverySnapshot(saved)
                name = delivery.title
                CardDeliveries.record(workDir(project,id),ticket,delivery.cardId,delivery)
                ticket.getJSONObject("deliveredCards").getJSONObject(delivery.cardId).put("href", "#card=" + delivery.cardId)
                papers.first { it.getString("arxivId") == identifier }.put("card", name).put("personalCardId", saved)
                ticket.put("papers",JSONArray(papers)).put("reviewedAt", System.currentTimeMillis())
            }
        }
        refreshDocuments(project,store.detail(id).getString("root"))
        return name
    }

    fun publishCard(args: JSONObject, library: com.mindtravel.reduction.runtime.api.materials.WorkspaceCardStore): JSONObject {
        val project = args.getString("project")
        val ticket = UUID.fromString(args.getString("id")).toString()
        val scope = root(project).toString()
        val revision = args.getString("packageRevision")
        require(revision.matches(Regex("[0-9a-f]{64}"))) { "需要完整交付包的版本" }
        val deliveryId = args.getString("cardId")
        var href = ""
        store.update(ticket) { work ->
            require(work.getString("project") == project && work.getString("root") == scope && work.getString("status") == "done") {
                "请选择当前工作区已完成的交付"
            }
            val receipt = CardDeliveries.list(work).objects().single {
                it.getString("id") == deliveryId && it.optString("packageRevision") == revision
            }
            require(cardAllowed(project, "deliver", receipt.getString("title"))) { "工作区没有该卡的交付权限" }
            href = receipt.optString("href")
            if (href.isEmpty()) {
                val personalId = WorkspaceCardExchange.publish(workDir(project, ticket), ticket, revision, library)
                href = "#card=" + personalId.value
                work.getJSONObject("deliveredCards").getJSONObject(deliveryId).put("href", href)
            }
        }
        return JSONObject().put("href", href)
    }

    fun topics() = store.topics()
    fun setTopic(target:String,topic:String) = store.setTopic(target,topic)
    fun openFolder(project:String) {
        val folder = boundRoot(project,settings()).toFile()
        services.openFolder(folder)
    }

    fun workspaces() = JSONArray(projects().map { JSONObject().put("id",it.projectId).put("path",it.path) })

    /**
     * Desktop buttons and authenticated phone requests install the same manager the Chief tools use.
     * The platform supplies the subject/role/action grant; no model argument can widen it.
     */
    fun installTaskManagement(host: TaskManagementHost, authorization: (() -> ManagementAuthorization?)? = null) {
        taskManagementHost = host
        taskManagementAuthorization = authorization
    }

    /** One shared entry for desktop and phone management actions; it never creates a Staff ticket or Shell call. */
    fun manageTasks(authorization: ManagementAuthorization, action: String, args: JSONObject): JSONObject {
        val host = taskManagementHost
            ?: throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("missing_capability", "当前宿主没有提供任务管理服务")
        return TaskManagementRequests.dispatch(host, authorization, action, args)
    }

    private fun managementTools(checkAccess: () -> Unit): ToolRegistry =
        TaskManagementTools({ taskManagementHost }, { currentManagementAuthorization() }, checkAccess).register()

    private fun currentManagementAuthorization(): ManagementAuthorization? {
        val provider = taskManagementAuthorization
        if (provider != null) return provider()
        return managementAuthorizationFor("desktop", "chief")
    }

    /**
     * Host-issued management grant for one desktop or authenticated phone entry. A caller may
     * narrow it to one bound project; it can never create a binding the desktop has not got.
     */
    fun managementAuthorizationFor(principal: String, role: String, project: String? = null,
                                   deviceId: String? = null, global: Boolean = false): ManagementAuthorization? {
        val cfg = settings()
        val bindings = cfg.agentDirectories
            .filter { it.projectId.isNotBlank() && (project == null || it.projectId == project) }
            .mapNotNull { grant -> readableRoot(grant.projectId, cfg)?.let { root -> grant.projectId to setOf(root) } }
            .toMap()
        if (bindings.isEmpty()) return null
        val manager = role == "chief" || role == "host"
        val scopeMaterial = JSONObject().put("bindings", JSONObject(
            bindings.toSortedMap().mapValues { (_, roots) -> JSONArray(roots.sorted()) }))
            .put("role", role)
        val epoch = digest(scopeMaterial.toString().toByteArray(Charsets.UTF_8)).take(15).toLong(16)
        return ManagementAuthorization(
            principal = principal,
            role = role,
            global = global && manager && project == null,
            bindings = bindings,
            capabilities = if (manager) ManagementCapability.entries.toSet() else emptySet(),
            actions = if (manager) ManagementAction.entries.toSet() else emptySet(),
            epoch = epoch,
            deviceId = deviceId
        )
    }
    private fun readableRoot(project: String, cfg: WorkspaceOfficeSettings): String? {
        val binding = cfg.agentDirectories.singleOrNull { it.projectId == project } ?: return null
        val path = services.localPath(binding.path).toPath()
        if (!path.isAbsolute || !Files.isDirectory(path)) return null
        return runCatching { path.toRealPath().toString() }.getOrNull()
    }

    fun summaries(project: String?, forDirectory: Boolean = false): JSONArray {
        val cfg = settings()
        val projects = project?.let(::listOf) ?: cfg.agentDirectories.map { it.projectId }.filter(String::isNotBlank).distinct()
        val result = JSONArray()
        for (id in projects) {
            val scope = readableRoot(id,cfg) ?: continue
            val tickets = store.summaries(id,scope)
            if (tickets.objects().any { it.has("userQuestion") }) {
                val visible = mutableMapOf<String,String>()
                inbox.executionQuestions(id, scope, tickets, includeContext = false) { job, question ->
                    if (job != null && question.getString("kind") == "input" && !question.optBoolean("answered")) {
                        visible[job.getString("id")] = question.getString("text")
                        if (forDirectory) job.put("needsInput", true)
                    }
                }
                for (job in tickets.objects()) {
                    job.remove("userQuestion")
                    visible[job.getString("id")]?.let { job.put("userQuestion",it) }
                }
            }
            for (i in 0 until tickets.length()) result.put(tickets.getJSONObject(i))
        }
        return result
    }

    fun orderPapers(project: String, order: String, linked: List<String>): JSONArray =
        readableRoot(project,settings())?.let { store.orderPapers(project,it,order,linked) } ?: JSONArray()

    fun orderDelivery(project: String, order: String, title: String): JSONObject? =
        readableRoot(project,settings())?.let { scope ->
            store.orderDelivery(project,scope,order,title)?.also { delivery ->
                val ticket = store.detail(delivery.getString("ticket"))
                val cards = CardDeliveries.list(ticket)
                if (cards.length() > 0) delivery.put("cardDeliveries", cards)
                delivery.put("originals", originals(ticket))
            }
        }

    fun reviewMaterial(args: JSONObject): JSONObject {
        val project = args.getString("project")
        val scope = boundRoot(project,settings()).toString()
        val order = args.getString("order")
        val title = orders.detail(project,order).getString("title")
        return when (args.getString("kind")) {
            "report" -> store.reviewReport(project,scope,order,title,args)
            "evidence" -> orders.reviewEvidence(order,scope,if(args.has("before"))args.getString("before").toLong() else null)
            else -> error("未知审核材料")
        }
    }

    private fun scopeToken(project:String,scope:String)=digest(JSONArray(listOf(orders.origin,scope,project)).toString().toByteArray())
    fun questionScope(project:String):String = readableRoot(project,settings())?.let { scopeToken(project,it) }.orEmpty()

    /** A mention gets a read-only briefing for one current binding. It cannot dispatch or acknowledge work. */
    fun consultContext(project:String,question:String):JSONObject {
        require(question.length in 1..8000) { "请输入要问主管的问题" }
        val scope=readableRoot(project,settings()) ?: error("该工作区未绑定")
        val reports=store.reportIndex(project,scope)
        val ordered=reports.sortedByDescending { it.goal.isNotBlank() && question.contains(it.goal) }
        val recent=ordered.take(16).mapIndexed { index,r ->
            JSONObject().put("title",r.goal.take(160)).put("status",r.status).put("phase",r.phase)
                .put("summary",r.summary.take(360)).apply {
                    if(index<2 && r.revision.isNotBlank() && r.goal.isNotBlank() && question.contains(r.goal)){
                        val full=store.reportText(project,scope,r.ticket,r.revision)
                        put("excerpt",full.take(2400)).put("reportChars",full.length)
                    }
                }
        }
        val tasks=workspaceOrders(project,scope).sortedByDescending { question.contains(it.getString("title")) }.take(32).map { t ->
            JSONObject().put("title",t.getString("title")).put("status",t.getString("status"))
        }
        return JSONObject().put("workspace",project).put("tasks",JSONArray(tasks)).put("reports",JSONArray(recent))
            .put("reportCount",reports.size).put("scope",scopeToken(project,scope))
    }

    fun askUser(project:String,turn:String,prompt:String,choices:List<String>,consultScope:String?=null,subjectContext:String=""):JSONObject {
        val scope=if(consultScope!=null)readableRoot(project,settings()) ?: error("该工作区未绑定") else if(project.isEmpty()) "" else root(project).toString()
        require(prompt.isNotBlank() && prompt.length<=500 && choices.size<=6 && choices.all { it.length in 1..120 })
        if(consultScope!=null)require(project.isNotBlank() && scopeToken(project,scope)==consultScope) { "工作区绑定已变化" }
        val key=JSONArray(listOf("question",project,scope,turn,prompt,JSONArray(choices)))
        if(consultScope!=null)key.put(consultScope)
        val version=digest(key.toString().toByteArray())
        orders.saveQuestion(version,project,scope,prompt,JSONArray(choices),if(consultScope==null)"super" else "chief",
            QuestionPresentation.origin(subjectContext.take(1000)))
        return JSONObject().put("project",project).put("order",version).put("version",version)
    }

    fun questions(project:String? = null, includeSource:Boolean=false, includeOriginal:Boolean=false):JSONArray {
        val cfg=settings()
        val bindings=projects().map { it.projectId }.distinct().filter { project==null || it==project }
            .mapNotNull { name -> readableRoot(name,cfg)?.let { scope -> name to scope } }
        return inbox.list(project,bindings,includeSource,includeOriginal)
    }

    /** Upgrade outstanding older questions once, without changing their owners, decisions or receipts. */
    fun refreshQuestionWording(project:String):JSONObject {
        val cfg=settings()
        val assistant = ModelEndpoint(cfg.roleModels.assistant.plugin, cfg.roleModels.assistant.api(), cfg.roleModels.assistant.missingApi())
        val scope=root(project).toString()
        val list=questions(project,includeOriginal=true)
        val pending=(0 until list.length()).map(list::getJSONObject).filter {
            !it.has("subject") && !it.optBoolean("answered") && orders.wording(it.getString("sourceVersion"))==null
        }
        var updated=0
        for(batch in pending.chunked(8)){
            val inputs=JSONArray(batch.mapIndexed { index,q ->
                JSONObject().put("slot",index).put("kind",q.getString("kind")).put("title",q.getString("title"))
                    .put("source",q.optString("context").take(2400)).put("originalQuestion",q.optString("originalQuestion"))
                    .put("requested",q.optString("requested")).put("latestNote",q.optString("latestNote"))
                    .put("staffFindings",q.optJSONArray("staffFindings") ?: JSONArray())
            })
            val copy=mutableMapOf<String,WorkOrders.Wording>()
            var remaining=inputs
            repeat(2){
                if(remaining.length()==0)return@repeat
                val payload=JSONObject().put("items",remaining)
                if(it>0)payload.put("correction","只重写本批列出的 slot，按原 kind 选择一个字段。input 的具体问句最多 68 字，以一个问号结尾；review 的成果名最多 36 字。没有合适的待决事项时给 skip:true。")
                val raw=ask(assistant,services.promptBody("workflow/question-wording"),payload)
                val items=json(raw).getJSONArray("items")
                val counts=(0 until items.length()).mapNotNull { i->items.optJSONObject(i)?.optInt("slot",-1) }.groupingBy { slot->slot }.eachCount()
                for(i in 0 until items.length()){
                    val item=items.optJSONObject(i) ?: continue
                    val slot=item.optInt("slot",-1)
                    val q=batch.getOrNull(slot) ?: continue
                    if(counts[slot]!=1 || copy.containsKey(q.getString("sourceVersion")))continue
                    val prompt=QuestionWording.input(item.optString("question"))
                    val subject=QuestionWording.approval(item.optString("reviewSubject"))
                    val candidate=when {
                        prompt!=null && q.getString("kind")=="input" -> WorkOrders.Wording("input",prompt)
                        subject!=null && q.getString("kind")=="review" -> WorkOrders.Wording("review",subject)
                        item.optBoolean("skip") && !q.has("originalQuestion") && q.getString("kind")=="input" -> WorkOrders.Wording("input","")
                        else -> null
                    }
                    if(candidate!=null)copy[q.getString("sourceVersion")]=candidate
                }
                remaining=JSONArray((0 until inputs.length()).map(inputs::getJSONObject)
                    .filter { row->batch[row.getInt("slot")].getString("sourceVersion") !in copy })
            }
            require(readableRoot(project,settings())==scope) { "工作区已变化" }
            // Obsolete versions are never displayed. Recheck before persisting while a reviewer may be answering.
            val current=questions(project,includeSource=true)
            val live=(0 until current.length()).map(current::getJSONObject).filterNot { it.optBoolean("answered") }.mapNotNull { it.optString("sourceVersion").takeIf(String::isNotBlank) }.toSet()
            val valid=copy.filterKeys { it in live }
            orders.saveWording(valid);updated+=valid.size
        }
        return JSONObject().put("updated",updated).put("remaining",pending.size-updated)
    }

    @Synchronized fun answerQuestion(args:JSONObject, origin: String = "", deliver:(QuestionStore.AnswerDelivery)->Unit) {
        val project=args.getString("project")
        val order=args.getString("order")
        val version=args.getString("version")
        val decision=args.getString("decision")
        val note=args.optString("note").trim()
        require(decision in setOf("accepted","returned","input","archive") && note.length<=2000)
        orders.archivedItem(version)?.let {
            require(decision=="archive" && note.isEmpty() && it==listOf(project,order)) { "此问题已收起" }
            return
        }
        val saved=JSONArray(listOf(project,order,decision,note)).toString()
        (store.reviewAnswer(version) ?: orders.answer(version))?.let {
            require(it==saved) { "这一版问题已经答复" }
            orders.pendingDeliveries().find { pending -> pending.version == version }?.let(deliver)
            return
        }
        val items=questions(project,includeOriginal=true)
        val q=(0 until items.length()).map(items::getJSONObject).singleOrNull { it.getString("order")==order && it.getString("version")==version }
            ?: error("任务已有更新，请查看最新问题")
        require(!args.has("questionText") || args.getString("questionText")==q.getString("text")) { "问题已更新，请重新打开" }
        val displayed=args.optString("displayedDecision")
        require(displayed.isEmpty() || displayed==q.optString("decision")) { "问题已更新，请重新打开" }
        if (decision=="archive") {
            require(q.getString("kind")=="input" && !q.optBoolean("answered") && note.isEmpty()) { "请选择尚待回答的问题" }
            orders.archive(q)
            return
        }
        if(q.getString("kind")=="review") {
            require(decision!="input")
            reviewOrder(JSONObject().put("project",project).put("order",order).put("ticket",q.getString("ticket"))
                .put("revision",q.getString("revision")).put("decision",decision).put("note",note),
                OrderReviews.Answer(version, saved, displayed.ifBlank { q.getString("text") }, q.optString("originalQuestion", q.getString("text"))))
        } else {
            require(decision=="input" && note.isNotBlank()) { "请填写回复" }
            val title=q.getString("title")
            val instruction=if(q.optString("subject")=="chat") "请按这次答复继续对话。" else if(q.optString("subject")=="chief") "请查阅已有执行，在原任务上跟进。" else "请跟进这张原工单，交办时使用原工单标题。"
            val prompt=displayed.ifBlank { q.getString("text") }
            val context=q.optString("event").takeIf { displayed.isNotBlank() && displayed!=q.getString("text") && it.isNotBlank() }
                ?.let { "$it\n" }.orEmpty()
            val text=(if(q.optString("subject")=="chat") "助手的问题：" else "工作区「$project」任务「$title」。")+context+prompt+"\n用户答复："+note+"\n"+instruction
            val message=if(q.optString("subject")=="mention"){
                val address=if(project.any(Char::isWhitespace)) "@{$project}" else "@$project"
                "$address 上次的问题："+context+prompt+"\n用户答复："+note
            }else text
            val scope = if (project.isEmpty()) "" else questionScope(project).also { require(it.isNotEmpty()) { "工作区已变化" } }
            val delivery = QuestionStore.AnswerDelivery(version, QuestionStore.AnswerBinding(project, scope, origin), message, note)
            orders.markAnswered(version, saved, prompt, q.optString("originalQuestion", q.getString("text")), delivery)
            deliver(delivery)
            return
        }
    }

    fun reviewOrder(args: JSONObject) = reviewOrder(args, null)

    @Synchronized private fun reviewOrder(args: JSONObject, answer: OrderReviews.Answer?) {
        val project = args.getString("project")
        val root = root(project).toString()
        val order = args.getString("order")
        val original = orders.detail(project,order)
        require(original.getString("stage")!="done") { "这项工单已经验收" }
        store.reviewOrder(project,root,order,original.getString("title"),args,original.getString("acceptance"),answer)
        refreshDocuments(project,root)
        schedule()
    }
    fun view(project: String, id: String) = store.detail(id,includeCardReferences=true).also { t ->
        require(t.getString("project")==project && t.getString("root")==readableRoot(project,settings())) { "工单与当前工作区不匹配" }
        val refs=t.getJSONArray("sources")
        for (i in 0 until refs.length()) refs.getJSONObject(i).apply { remove("text"); remove("reportScope") }
        val links=CardDeliveries.list(t)
        t.put("originals", originals(t))
        t.put("toolCalls",store.calls(id))
        t.remove("deliveredCards")
        if(links.length()>0)t.put("cardDeliveries",links)
    }

    fun frozenCardPage(project:String,args:JSONObject,desktopArchive:Boolean=false):JSONObject {
        val scope=root(project).toString()
        val id=UUID.fromString(args.getString("ticket")).toString()
        val t=store.detail(id)
        require(t.getString("project")==project && t.getString("root")==scope) { "请选择当前工作区的交付" }
        val target = requireNotNull(CardDeliveries.listed(t,args.getString("deliveryCard"))) { "找不到已交付的卡片" }
        val status=t.getString("status")
        require(status=="done" || desktopArchive && status=="paused" && target.has("archiveKey")) { "请选择已交付的版本" }
        require(cardAllowed(project, "deliver", target.getString("title"))) { "工作区没有该卡的交付权限" }
        return CardDeliveries.page(workDir(project,id),t,args)
    }

    fun report(project:String,args:JSONObject):JSONObject {
        if(args.has("cardPage") || args.has("deliveryCard")) return frozenCardPage(project,args)
        val scope=root(project).toString()
        val result=store.report(project,scope,args)
        if(args.optString("ticket").isEmpty()){
            val page=args.optInt("reportPage",0)
            val pending=workspaceOrders(project,scope).filter { it.getString("status")!="已验收" }
            val start=(page.toLong()*ChiefReports.INDEX_PAGE).coerceAtMost(pending.size.toLong()).toInt()
            result.put("orders",JSONArray(pending.drop(start).take(ChiefReports.INDEX_PAGE).map {
                JSONObject().put("title",it.getString("title")).put("status",it.getString("status"))
            }))
            if(pending.size-start>ChiefReports.INDEX_PAGE)result.put("nextPage",page+1)
        }
        return result
    }

    fun pendingReports(project:String):Int {
        val scope = readableRoot(project,settings()) ?: return 0
        return store.pendingReports(project,scope)
    }

    fun reportPage(args: JSONObject): JSONObject {
        require(args.keySet().all { it in setOf("project","scope","ticket","revision","reportPage") })
        val project = args.getString("project")
        val scope = root(project).toString()
        require(args.getString("revision").matches(Regex("[0-9a-f]{64}"))) { "请选择已封存的报告版本" }
        val id = UUID.fromString(args.getString("ticket")).toString()
        val ticket = store.detail(id)
        require(ticket.getString("project") == project && ticket.getString("root") == scope) { "工单与当前工作区不匹配" }
        return store.report(project, scope, args, trackReading = false).also {
            require(root(project).toString() == scope) { "工作区绑定已变化" }
        }
    }

    var onNotificationReady: (() -> Unit)?
        get() = store.onNotificationReady
        set(value) { store.onNotificationReady = value }

    private fun notificationBindings(): JSONArray {
        val cfg = settings()
        if (!WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task")) return JSONArray()
        return JSONArray(cfg.agentDirectories.map { it.projectId }.filter(String::isNotBlank).distinct().mapNotNull { project ->
            readableRoot(project, cfg)?.let { root -> JSONObject().put("project", project).put("root", root) }
        })
    }

    fun pendingNotifications() = pendingNotifications(ChiefNotificationTarget.DESKTOP)
    fun pendingNotifications(source: String, counterpart: String? = null) = store.pendingNotifications(source, notificationBindings(), counterpart)

    fun acknowledgeNotification(id: String) = acknowledgeNotification(ChiefNotificationTarget.DESKTOP, id)
    fun diagnosticEvidence(request: JSONObject): JSONObject = store.diagnosticEvidence(request)
    fun acknowledgeNotification(source: String, id: String, counterpart: String? = null) = store.acknowledgeNotification(source, id, notificationBindings(), counterpart)

    fun submitForConversation(args: JSONObject, target: ChiefNotificationTarget?, origin: ChiefDispatchOrigin? = null,
                              checkAccess: () -> Unit = {}, commit: (() -> String) -> String = { action -> action() }): JSONObject {
        val id = submit(args, target, origin, checkAccess, commit)
        return JSONObject().put("id", id).put("project", args.getString("project")).apply {
            if (target != null && store.notificationBound(id, target)) put("awaitingNotification", true)
        }
    }

    fun receipt(project:String,id:String):JSONObject {
        val ticket=store.detail(id,includeCardReferences=true)
        require(ticket.getString("project")==project && ticket.getString("root")==root(project).toString()) { "工单与当前工作区不匹配" }
        val result=ticket.optString("result")
        return JSONObject().put("ticket",id).put("project",project).put("goal",ticket.getString("goal").take(320))
            .put("status",ticket.getString("status")).put("phase",ticket.getString("phase"))
            .apply {
                ticket.optJSONObject("workOrder")?.optString("title")?.let { put("orderTitle", it) }
                if (result.isNotBlank()) { put("result",result.take(4000)); put("resultChars",result.length) }
                if (ticket.has("error")) put("error",ticket.getString("error").take(500))
                ticket.optJSONObject("deliveryProgress")?.let { put("deliveryProgress",it) }
                if (ticket.optString("failureKind") == "delivery_plan") {
                    put("deliveryContract",ticket.getJSONObject("deliveryContract"))
                }
                val links=CardDeliveries.list(ticket)
                if(links.length()>0)put("cardDeliveries",links)
                ticket.optJSONArray("cardReferences")?.let { put("cardReferences",it) }
            }
    }

    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    private fun forwardedReports(target: String, refs: JSONArray): List<JSONObject> {
        require(materialsEnabled(target) && canSavePaper(target) && refs.length() in 1..4) {
            "跨工作区汇报须交给有制卡权限的个人工作区，每次一至四份"
        }
        return (0 until refs.length()).map { index ->
            val ref=refs.getJSONObject(index)
            require(ref.keySet()==setOf("project","ticket","revision"))
            val source=ref.getString("project")
            require(source!=target)
            val binding=root(source).toString()
            val ticket=UUID.fromString(ref.getString("ticket")).toString()
            val revision=ref.getString("revision")
            require(revision.matches(Regex("[a-f0-9]{64}")))
            val (title,text)=store.deliveredReport(source,binding,ticket,revision)
            check(digest(text.toByteArray(Charsets.UTF_8))==revision) { "来源汇报版本校验失败" }
            JSONObject().put("path","$source · $title").put("text",text).put("sha256",revision)
                .put("reportProject",source).put("reportTicket",ticket).put("reportScope",scopeToken(source,binding))
        }.distinctBy { it.getString("reportTicket") to it.getString("sha256") }
            .sortedWith(compareBy({it.getString("reportProject")},{it.getString("reportTicket")},{it.getString("sha256")}))
    }
    private fun sources(project: String, base: Path, names: List<String>) = JSONArray(names.map { name ->
        val policy = cardPolicy(project, base.toFile())
        val pages = WorkspaceSourcePages(base.toFile(), policy::requireFile, policy::requireBinding)
        pages.inspectSource(name, TaskOriginals.inputLimit(name)) { captured ->
            TaskOriginals.captureInput(projectOriginals(project), name, captured)
        }
    })
    fun submit(args: JSONObject, target: ChiefNotificationTarget? = null, origin: ChiefDispatchOrigin? = null,
               checkAccess: () -> Unit = {}, commit: (() -> String) -> String = { action -> action() }): String {
        checkAccess()
        require(!args.has("chatAttachments") && !args.has("attachments")) { "随单附件只能由宿主绑定本次消息" }
        val request=UUID.fromString(args.getString("request")).toString()
        val project=args.getString("project")
        val base=root(project)
        val goal=args.getString("goal").trim()
        require(goal.length in 1..8000) { "请填写 1 至 8000 字的交付目标" }
        val input=args.getJSONArray("files")
        require(input.length()<=4) { "每单最多附 4 份项目文件" }
        val names=(0 until input.length()).map { input.getString(it).trim().replace('\\','/') }.distinct().sorted()
        val handoff=WorkspaceHandoff.from(args).toJson()
        val requestedPaper = args.optString("arxivId").ifBlank {
            if (paperEnabled(project) && names.isEmpty() && origin?.attachments.orEmpty().isEmpty()) runCatching { PaperOriginal.identify(goal) }.getOrNull().orEmpty() else ""
        }
        val identifier = requestedPaper.takeIf { it.isNotBlank() }?.let {
            require(paperEnabled(project) && names.isEmpty()) { "原文 PDF 工单需要启用该工具的个人工作区" }
            PaperOriginal.identify(it)
        }
        val discover = args.optString("skill") == "alphaxiv_discover"
        require(args.optString("skill") in setOf("", "alphaxiv_discover","organize_cards")) { "未知研究技能" }
        if(discover) require(discoveryEnabled(project) && names.isEmpty() && identifier == null && goal.length <= 3000) { "检索需要个人工作区和单独提交的公开研究问题" }
        val selected=if(args.has("materials"))SelectedMaterial.parse(args.getJSONArray("materials")) else emptyList()
        val organize=args.optString("skill")=="organize_cards"
        if(organize)require(organizeEnabled(project) && selected.any { it.kind==MaterialKind.CARD } && identifier==null && names.isEmpty()) { "请在个人工作区明确选择要整理的卡片" }
        if(selected.isNotEmpty())require(materialsEnabled(project) && !discover && identifier==null) { "应用资料只能交给启用该能力的个人工作区，不能附在外部检索或 PDF 下载上" }
        val requestedCall = when {
            discover -> toolCall("alphaxiv_discover", JSONObject().put("query", goal))
            organize -> toolCall("organize_cards", JSONObject())
            identifier != null -> toolCall("arxiv_pdf", JSONObject().put("id", identifier))
            else -> null
        }
        val parent = args.optString("parentTicket").takeIf(String::isNotEmpty)?.let {
            store.detail(UUID.fromString(it).toString()).also { prior ->
                require(prior.getString("project") == project && prior.getString("root") == base.toString()) { "接续任务不属于当前工作区绑定" }
            }
        }
        val explicitTitle=args.optString("orderTitle").trim()
        val forwarded=if(args.has("sourceReports")) {
            require(!discover && !organize && identifier==null) { "跨工作区汇报只能用于内部制卡任务" }
            forwardedReports(project,args.getJSONArray("sourceReports"))
        } else emptyList()
        val usePersonalCards = cardGrants(project).usePersonalCards
        val declared = if (args.has("deliveryContract")) args.getJSONObject("deliveryContract") else null
        val contractHash = declared?.let { digest(StaffDeliveries.canonical(it).toByteArray(Charsets.UTF_8)) }.orEmpty()
        val intent = WorkspaceTicketProtocol.intent(project, base.toString(), goal, names, parent?.getString("id").orEmpty(),
            forwarded, explicitTitle, handoff, selected, identifier, args.optString("skill"), usePersonalCards, contractHash, origin)
        fun checkAttachmentAccess() {
            checkAccess()
            require(root(project) == base) { "附件目标工作区授权已变化" }
            cardPolicy(project,base.toFile()).requireBinding()
        }
        val attachments = if (origin != null && origin.attachments.isNotEmpty()) {
            require(!discover && !organize && identifier == null) { "消息附件须交给工作区处理，不能附在独立检索或下载请求上" }
            requireNotNull(chatAttachments) { "当前宿主不能读取聊天原件" }
                .capture(origin,projectOriginals(project),::checkAttachmentAccess)
        } else JSONArray()
        val existing = commit { checkAttachmentAccess(); store.existing(request,intent,target).orEmpty() }
        if (existing.isNotEmpty()) return existing
        val order=orders.byTitle(project,explicitTitle.ifBlank { goal })
        if(explicitTitle.isNotEmpty())require(order!=null) { "该工作区没有这项待办" }
        val refs=sources(project,base,names)
        forwarded.forEach(refs::put)
        val selectedRefs=if(selected.isEmpty())JSONArray() else materials.capture(project,base.toString(),selected)
        val ticket=JSONObject().put("project",project).put("root",base.toString()).put("usePersonalCards",usePersonalCards)
            .put("artifactSource","work")
            .apply { if (requestedCall != null) put("toolCall", requestedCall) }
            .put("goal",goal).put("topic",topicCatalog.requireTopic(args.optString("topic","unknown"))).put("sources",refs).apply {
                if (attachments.length() > 0) put("chatAttachments",attachments)
                parent?.let { put("parentTicket",it.getString("id")) }
                if(selectedRefs.length()>0)put("materials",selectedRefs)
                if(organize)put("inputRevision",digest(selectedRefs.toString().toByteArray()))
                if(handoff.length()>0)put("handoff",handoff)
                if(identifier!=null) put("arxivId",identifier)
                if(discover || organize)put("skill",args.getString("skill"))
                if(order!=null) {
                    val record=orders.detail(project,order)
                    put("orderMembers",record.getJSONArray("members"))
                    val criteria=JSONObject().put("title",record.getString("title")).put("deliverable",record.getString("deliverable"))
                        .put("acceptance",record.getString("acceptance"))
                    val hashes=JSONArray((0 until refs.length()).map { refs.getJSONObject(it).getString("sha256") })
                    for(i in 0 until selectedRefs.length())hashes.put(selectedRefs.getJSONObject(i))
                    criteria.put("evidence",orders.evidence(order,base.toString()))
                    put("orderId",order).put("orderRevision",digest(JSONArray(listOf(order,criteria,hashes)).toString().toByteArray()))
                    val latest = store.orderDelivery(project,base.toString(),order,record.getString("title"))
                    val review = latest?.optJSONObject("review")
                    if (review?.optString("decision")=="returned") {
                        OrderReviews.addFeedback(criteria,latest.getString("ticket"),review.getString("note"),review.getLong("at"))
                    }
                    criteria.put("stage",record.getString("stage"))
                    put("workOrder",criteria)
                }
                if (declared != null) put("declaredContractHash", contractHash)
                put("deliveryContract", WorkspaceTicketProtocol.originalDelivery(this, declared).toJson())
            }
        val id=commit { checkAttachmentAccess(); store.submit(request,intent,ticket,target) }
        schedule()
        refreshDocuments(project,base.toString())
        return id
    }
    fun change(project: String,id: String,action: String) {
        if(action=="cancel") {
            store.requestCancellation(id) { ticket ->
                require(ticket.getString("project")==project && ticket.getString("root")==readableRoot(project,settings())) { "工单与当前工作区不匹配" }
            }
            activeExecutions[id]?.cancel()
            schedule()
            refreshDocuments(project,store.detail(id).getString("root"))
            return
        }
        store.update(id) { t ->
            require(t.getString("project")==project && t.getString("root")==readableRoot(project,settings())) { "工单与当前工作区不匹配" }
            when(action) {
                "resume" -> {
                    WorkspaceTicketProtocol.requireCurrent(t)
                    require(t.getString("status")=="paused") { "只有暂停的工单可以继续" }
                    require(root(project).toString()==t.getString("root")) { "工作区已改绑" }
                    t.put("networkRetries",0).put("status","queued").put("phase","已重新排队").remove("error")
                    t.remove("userQuestion"); t.remove("questionSource"); t.remove("failedPhase")
                    t.remove("failureKind")
                }
                else -> error("未知操作")
            }
        }
        schedule()
        refreshDocuments(project,store.detail(id).getString("root"))
    }

    private fun diagnosticFor(ticket: JSONObject, component: String) =
        services.diagnostics?.context(
            ticket.optString("diagnosticTraceId").ifBlank { ticket.getString("id") },component,
            JSONObject().put("ticket",ticket.getString("id")).put("project",ticket.getString("project"))
                .put("epoch",ticket.optInt("epoch")).apply {
                    ticket.optString("diagnosticConversationId").takeIf(String::isNotBlank)?.let { put("conversationId",it) }
                    if(ticket.optBoolean("diagnosticExternalOrigin") || ticket.has("diagnosticConversationId"))
                        ticket.optString("diagnosticTraceId").takeIf(String::isNotBlank)?.let { put("originMessageId",it) }
                },spanId=if(component=="task.attempt") ChiefTickets.diagnosticAttemptSpan(ticket.getString("id"),ticket.optInt("epoch"))
                    else UUID.randomUUID().toString())

    @Synchronized private fun schedule() {
        if (stopping) return
        for (project in store.queuedProjects()) if (lanes.add(project)) pool.execute {
            try {
                while (true) {
                    val claimed = synchronized(this) {
                        if (stopping) null else store.claim(project)?.let { ticket ->
                            ticket to CancelSignal().also { activeExecutions[ticket.getString("id")] = it }
                        }
                    } ?: break
                    val (ticket, cancellation) = claimed
                    val id = ticket.getString("id")
                    val diagnostic = diagnosticFor(ticket,"task.attempt")
                    try {
                        if(!store.isAttemptRunning(id,ticket.getInt("epoch"))) cancellation.cancel()
                        cancellation.ensureActive()
                        execute(ticket, cancellation)
                    } catch (e: Exception) {
                        diagnostic?.failure("task.exception",e)
                        if (cancellation.isCancelled) continue
                        store.update(id) { current ->
                            if(current.optString("status")!="running" || current.getInt("epoch")!=ticket.getInt("epoch"))return@update
                            current.put("failedPhase",current.optString("phase")).put("status","paused").put("phase","执行中断")
                                .put("error",e.message?.take(500) ?: "执行中断")
                            if (e is ChiefNetworkRetry.Exhausted) current.put("failureKind", ChiefNetworkRetry.Exhausted.KIND)
                            if (e is com.mindtravel.reduction.runtime.loading.tool.ToolProblem && e.code == "permission") current.put("failureKind","permission")
                        }
                    } finally {
                        val cleanup=runCatching { services.discardShellInputs(workDir(project,id)) }.onFailure {
                            System.err.println("Shell input cleanup failed: " + it.javaClass.simpleName)
                        }
                        refreshDocuments(project,ticket.getString("root"))
                        runCatching { store.executionReturned(id,ticket.getInt("epoch"),cleanup.isSuccess) }.onFailure {
                            diagnostic?.failure("task.exception",it)
                        }
                        activeExecutions.remove(id, cancellation)
                    }
                }
            } finally { synchronized(this) { lanes.remove(project); schedule() } }
        }
    }

    /** The selected host retains the file lease until its task lanes have actually returned. */
    fun close() = synchronized(closeLock) {
        if (!hostChannel.isOpen) return@synchronized
        val active = synchronized(this) {
            stopping = true
            onNotificationReady = null
            pool.shutdown()
            activeExecutions.values.toList()
        }
        active.forEach(CancelSignal::cancel)
        check(pool.awaitTermination(30, TimeUnit.SECONDS)) { "旧版 Chief 的任务尚未停止" }
        check(unconfirmedShells.isEmpty()) { "旧版 Chief 的 Shell 缺少停止回执：${unconfirmedShells.sorted().joinToString()}" }
        store.recover()
        hostLock.release()
        hostChannel.close()
    }

    private data class ModelEndpoint(val profile: String, val api: ModelApi?, val missing: Boolean) {
        val model get() = api?.model ?: requireNotNull(ModelPlugins.profile(profile)?.model) { "请配置角色对应的模型" }

        fun request(system: String, input: JSONObject, tools: List<ToolSpec> = emptyList()): ChatRequest {
            require(!missing) { "请配置角色对应的模型" }
            val messages=listOf(ChatMessage(Role.SYSTEM, system), ChatMessage(Role.USER, input.toString()))
            return ChatRequest(api?.key.orEmpty(), model,
                messages, tools, modelPlugin = profile, apiBase = api?.baseUrl.orEmpty(),
                pluginOptions = api?.pluginOptions ?: ModelPluginOptions(),
                diagnosticSources = com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials.snapshot(messages,
                    "task_prompt_assembly", input.optString("ticket").ifBlank { input.optString("id").ifBlank { "workspace-model/$profile" } }))
        }
    }

    private fun ask(endpoint: ModelEndpoint, system: String, input: JSONObject,
        cancellation: CancelSignal = CancelSignal(), diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null): String {
        val request=endpoint.request(system,input).copy(cancellation = cancellation, diagnostic = diagnostic)
        val result=StringBuilder()
        gateway.stream(request) {
            cancellation.ensureActive()
            when(it) {
                is ChatStreamEvent.Content -> { require(result.length+it.text.length<=64000) { "节点输出过长" }; result.append(it.text) }
                is ChatStreamEvent.ToolCallDelta -> error("此角色只接受文本交付")
                is ChatStreamEvent.Failure -> error(it.message)
                else -> Unit
            }
        }
        cancellation.ensureActive()
        return result.toString().trim().also { require(it.isNotBlank()) { "模型没有交回内容" } }
    }
    private fun json(text: String) = JSONObject(text.removePrefix("```json").removePrefix("```").removeSuffix("```").trim())
    private fun execute(ticket: JSONObject, cancellation: CancelSignal) {
        WorkspaceTicketProtocol.requireCurrent(ticket)
        val id=ticket.getString("id")
        val project=ticket.getString("project")
        val epoch=ticket.getInt("epoch")
        val cfg=settings()
        val chief=ModelEndpoint(cfg.roleModels.chief.plugin,cfg.roleModels.chief.api(),cfg.roleModels.chief.missingApi())
        val staff=ModelEndpoint(cfg.roleModels.staff.plugin, cfg.roleModels.staff.api(), cfg.roleModels.staff.missingApi())
        val rootName=ticket.getString("root")
        val goal=ticket.getString("goal")
        val selected=ticket.optJSONArray("materials") ?: JSONArray()
        fun checkScope() {
            check(cardGrants(project).usePersonalCards == ticket.optBoolean("usePersonalCards")) { "工作区绑定的卡库已变化，请重新交办" }
            check(root(project).toString()==rootName) { "工作区已改绑，请检查授权" }
            if(selected.length()>0)check(materialsEnabled(project)) { "应用资料授权已变化" }
            val sources=ticket.getJSONArray("sources")
            for(i in 0 until sources.length()) {
                val ref=sources.getJSONObject(i)
                if(!ref.has("reportProject"))continue
                val source=ref.getString("reportProject")
                check(materialsEnabled(project) && canSavePaper(project) &&
                    scopeToken(source,root(source).toString())==ref.getString("reportScope")) { "来源工作区或制卡权限已变化" }
            }
        }
        var verifyNodeProvider: () -> Unit = {}
        fun checkActive() {
            cancellation.ensureActive()
            verifyNodeProvider()
            val current = store.detail(id)
            check(current.getInt("epoch") == epoch && current.getString("status") == "running") { "任务已经停止" }
            checkScope()
        }
        checkActive()
        val originalInputs = taskOriginals(project, id)
        for (ref in originalInputs.references(ticket).filter { it.kind == "input" }) {
            originalAccess(ticket, ref)
            originalInputs.verify(ref)
        }
        materials.verify(project,rootName,selected)
        val diagnostic = diagnosticFor(ticket,"workspace")
        diagnostic?.event("task.inputs", ticket)
        val retry = ChiefNetworkRetry(cancellation, ::checkActive, { number ->
            store.update(id) { current ->
                check(current.optString("status") == "running" && current.getInt("epoch") == epoch)
                current.put("networkRetries", current.optInt("networkRetries") + 1)
                services.logMessage("工作区连接重试 $number/3")
            }
        })
        lateinit var catalog: ToolCatalog
        lateinit var shell: WorkspaceShellTool
        lateinit var cardActions: WorkspaceCardPlan
        var nodeContext: TicketContext? = null
        var shellActor = WorkspaceActor.STAFF
        fun newAudit() = WorkspaceCallAudit(store, id, epoch,
            { name, args -> catalog.authorize(name, args) }, { name, args -> catalog.effect(name, args) })
        val audit = newAudit()
        var activeAudit = audit
        var activeShellAudit = newAudit()

        fun <T> modelTurn(stage: String, role: WorkspaceActor, context: TicketContext,
                          trace: DiagnosticSpan?, block: (HarnessTools) -> T): T =
            store.withToolTurn(id, epoch, stage, role) { turn ->
                val previousAudit = activeAudit
                val previousShellAudit = activeShellAudit
                val previousActor = shellActor
                val previousContext = nodeContext
                val previousTrace = shell.diagnostic
                activeAudit = newAudit().also { it.begin(turn, role); it.diagnostic = trace }
                activeShellAudit = newAudit().also { it.begin(turn, role); it.diagnostic = trace }
                shellActor = role
                nodeContext = context
                shell.diagnostic = trace
                try { block(catalog.asHarnessTools(trace)) }
                finally {
                    activeAudit = previousAudit
                    activeShellAudit = previousShellAudit
                    shellActor = previousActor
                    nodeContext = previousContext
                    shell.diagnostic = previousTrace
                }
            }

        fun askScoped(endpoint: ModelEndpoint, system: String, prompt: JSONObject, stage: String): String {
            checkActive()
            val role = if (endpoint === chief) WorkspaceActor.CHIEF else WorkspaceActor.STAFF
            val bound = bindChiefDiagnosticContext(diagnostic, "workspace.model", "model",
                JSONObject().put("actor", role.value), JSONObject().putOpt("model", endpoint.api?.model ?: ModelPlugins.profile(endpoint.profile)?.model)
                    .put("provider", endpoint.profile).put("role", role.value))
            val context = services.context(1200)
            return modelTurn(stage, role, context, bound) { tools ->
                val request = endpoint.request(system, prompt, tools.declarations()).copy(cancellation = cancellation, diagnostic = bound)
                val hooks = object : HarnessHooks {
                    override fun beforeModelRequest() = checkActive()
                    override fun beforeToolExecution(): Boolean { checkActive(); return true }
                }
                ToolLifetime.Run().use { lifetime ->
                    val boundRequest = request.copy(toolLifetime = lifetime)
                    val session = lifetime.session(gateway, boundRequest)
                    val policy = object : HarnessPolicy { override val propagateFailures = true }
                    val answer = ModelLoop(session, tools, hooks, policy = policy, retry = retry.policy()).run(boundRequest.toModelInput())
                    requireNotNull(answer).trim().also { require(it.isNotBlank() && it.length <= 64000) { "模型没有交回有效内容" } }
                }
            }
        }
        fun chiefReply(context: TicketContext, input: JSONObject, system: String, output: ToolSpec,
                       validate: ((JSONObject) -> Unit)? = null): String {
            input.put("chatAttachments", context.attachments(ticket.optJSONArray("chatAttachments") ?: JSONArray()))
            checkActive()
            val pages = context.reading(input, structuredRead = true)
            val bound = bindChiefDiagnosticContext(diagnostic, "chief." + output.name, "chief_response",
                JSONObject().put("actor", "chief"), JSONObject().put("role", "chief").put("tool", output.name)
                    .putOpt("model", chief.api?.model ?: ModelPlugins.profile(chief.profile)?.model).put("provider", chief.profile))
            val phase = output.name + "/" + input.optJSONObject("node")?.optString("id").orEmpty()
            return modelTurn(phase, WorkspaceActor.CHIEF, context, bound) { tools ->
                ChiefResponseTools.BusinessTurn(tools, checkAccess = ::checkActive).use { business ->
                    ChiefResponseTools.request(gateway, chief.request(system, pages.prompt()).copy(cancellation = cancellation,
                        diagnostic = bound), output, pages.canRead, business, management = managementTools(::checkActive),
                        materials = pages, correctionLimit = 1, retryPolicy = retry.policy()) { validate?.invoke(it) }
                }
            }
        }
        fun save(fn:(JSONObject)->Unit): JSONObject = store.update(id) { t ->
            check(t.getInt("epoch")==epoch && t.getString("status")=="running") { "执行编号已失效" }
            cancellation.ensureActive()
            checkScope(); fn(t)
        }
        val projectRoot = File(rootName)
        val workspaceTools = services.workspace(project, projectRoot)
        val cardPolicy = workspaceTools.authorization
        val contract = WorkspaceTicketProtocol.originalDelivery(ticket)
        if (!ticket.has("deliveryContract")) {
            val frozen = contract.toJson()
            save { it.put("deliveryContract", frozen) }
            ticket.put("deliveryContract", frozen)
        }
        val artifacts = WorkspaceArtifactAccess(File(rootName), cardPolicy) { cancellation.ensureActive(); checkScope() }
        val current = { store.detail(id) }
        val base = workDir(project, id)
        val sourcePages = WorkspaceSourcePages(projectRoot, cardPolicy::requireFile, ::checkActive)
        val originalShellGrant = WorkflowPolicy.workspace(project)
        val resources = TicketToolResources(cfg, base, originalInputs, ticket, current, ::save, retry,
            scope = { questionScope(project) }, paperEnabled = { paperEnabled(project) },
            discoveryEnabled = { discoveryEnabled(project) },
            prepareResearch = { input -> json(askScoped(chief, services.promptSource("skill/alphaxiv-research"), input, "research-query")) },
            materials = TicketMaterialAccess(materials::page, materials::original, organizer::propose,
                { input -> askScoped(staff, services.promptBody("workflow/organize"), input, "card-proposal") },
                { materialsEnabled(project) }, { organizeEnabled(project) }),
            workspacePage = { ref, offset -> requireNotNull(nodeContext).workspacePage(ref, offset) },
            filePdf = { ref, inspect ->
                if (WorkspaceSourcePages.handles(ref)) sourcePages.inspectPdf(ref, inspect)
                else {
                    val index = ref.takeIf { it.startsWith("file/") }?.removePrefix("file/")?.toIntOrNull()
                        ?: throw IllegalArgumentException("请使用工作区目录或随单文件提供的 PDF 引用")
                    val original = requireNotNull(originalInputs.references(ticket).singleOrNull { it.id == "input-$index" }) { "工单没有该 PDF 原件" }
                    require(original.name.endsWith(".pdf", ignoreCase = true)) { "请选择工单 PDF 原件" }
                    originalAccess(ticket, original)
                    originalInputs.inspectInput(original) { file -> inspect(PdfSource(file, original.name, ref, original.sha256)) }
                        .also { originalAccess(ticket, original) }
                }
            },
            reconcileCard = { cardId, livePath -> save { t ->
                val delivered = t.optJSONObject("deliveredCards")
                if (delivered?.optJSONObject(cardId)?.getString("title") != livePath) delivered?.remove(cardId)
            }; Unit },
            removeDelivery = { cardId -> save { t -> CardDeliveries.record(base, t, cardId, null) }; Unit },
            requireAttempt = { activeAudit.requireRunningCall() },
            checkShell = {
                catalog.authorize("shell", JSONObject())
                if (WorkflowPolicy.workspace(project) != originalShellGrant) throw ToolProblem("permission", "本次 Shell 的工作区授权已变化")
            },
            mayManageWorkspace = { shellActor == WorkspaceActor.CHIEF },
            updateWorkspaceAccess = updateWorkspaceAccess?.let { update ->
                { writable -> checkActive(); update(project, rootName, writable); checkActive() }
            }, unconfirmedShell = { unconfirmedShells.add(id) },
            bound = { boundShell, plan -> shell = boundShell; cardActions = plan })
        val workspaceAccess = requireNotNull(WorkspaceAccess.read(project, cfg, services::localPath))
        val archivedSourceRows = ticket.getJSONArray("sources").objects().filterNot { it.has("reportProject") }
        val materialRefs = JSONObject().put("sources", JSONArray(archivedSourceRows))
            .put("chatAttachments", ticket.optJSONArray("chatAttachments") ?: JSONArray())
        val binding = ToolBinding(project, workspaceAccess, TaskOriginals.workFolder(base), File(base, "tool-state"),
            ToolMaterials(projectOriginals(project), materialRefs), cancellation,
            grants = { WorkflowPolicy.workspace(project) }, checkActive = ::checkActive,
            authorize = { name, _ ->
                checkScope()
                if (name in setOf("calculator", "web_search", "github_repository")) {
                    val role = if (shellActor == WorkspaceActor.CHIEF) WorkflowRole.CHIEF else WorkflowRole.STAFF
                    if (!WorkflowPolicy.allows(role, name)) throw ToolProblem("permission", "当前角色未获准使用 $name")
                }
            },
            nestedExecutionId = { parent, index ->
                UUID.nameUUIDFromBytes(JSONArray(listOf(parent.executionId, index)).toString().toByteArray(Charsets.UTF_8)).toString()
            },
            operationId = { _, args -> activeAudit.lifecycleOperationId(args) },
            freezeCard = { cardId, card ->
                val saved = save { t ->
                    CardDeliveries.record(base, t, cardId, card)
                    val receipt = t.getJSONObject("deliveredCards").getJSONObject(cardId)
                    if (cardPolicy.usePersonalCards) receipt.put("href", "#card=" + cardId)
                    activeAudit.stamp(receipt)
                }
                ToolCardSnapshot(cardId, card.title, card.hash, saved.getJSONObject("deliveredCards").getJSONObject(cardId).getString("packageRevision"))
            },
            protectedRoots = protectedRoots + projectRoot, diagnostic = diagnostic,
            aroundCall = { invocation, raw, trace, execute ->
                val previousTrace = shell.diagnostic
                if (invocation.tool == "shell") shell.diagnostic = trace
                try { (if (invocation.tool == "shell") activeShellAudit else activeAudit).callWithContext(invocation.tool, raw, trace, execute) }
                finally { shell.diagnostic = previousTrace }
            })
        catalog = workspaceTools.factory(resources).create(binding)
        val requested = ticket.optJSONObject("toolCall")
        // A built-in shortcut can finish directly only when the original request has no additional file obligations.
        val direct = requested?.takeIf { contract.requirements.isEmpty() }
        val documents=ChiefContext(ticket,store,orders,materials,ledger,::workspaceOrders) { offset ->
            directory.tasks(project,"all",offset,overview=true)
        }
        var nodes=ticket.getJSONArray("nodes")
        fun verifyCoverage(plan: JSONArray) {
            val slots = plan.objects().flatMap { it.getJSONArray("deliverables").objects() }
            contract.requirePlanCoverage(slots)
            if (requested != null && direct == null) {
                val kind = when (requested.getString("name")) {
                    "arxiv_pdf" -> "pdf"
                    "organize_cards" -> "preview"
                    else -> "text"
                }
                require(slots.any { it.getString("kind") == kind }) { "原工单所选操作还需要交付 $kind" }
            }
        }
        fun pausePlan(gap: String) {
            save { t ->
                val entries = contract.requirements.flatMap { it.entries }.map { it.path }
                val detail = if (entries.isEmpty()) gap else "$gap；原题要求包内交付：" + entries.joinToString("、")
                t.put("status","paused").put("phase","交付计划待修正").put("failureKind","delivery_plan")
                    .put("error",detail).put("summary",detail)
            }
        }
        fun revisedNodes(currentPlan: JSONArray, omissions: JSONArray): JSONArray {
            val revised = ChiefResponseTools.withOmissions(currentPlan, omissions) {
                StaffDeliveries.authorizePlan(it, cardPolicy, cardActions)
            }
            verifyCoverage(revised)
            return revised
        }
        val resumingPlan = nodes.length() > 0
        if (direct != null) {
            // Explicit UI selections use the same workspace authority and audit as model calls.
            val last = nodes.optJSONObject(nodes.length()-1)
            val directKey = direct.getString("name")+"-"+(ticket.optJSONObject("revisionRequests")?.length() ?: 0)
            val newStep = last == null || (last.optString("status") == "done" && last.optString("directKey") != directKey)
            if (newStep) {
                nodes.put(JSONObject().put("id","tool-"+nodes.length()).put("title",direct.getString("name"))
                    .put("actor", "chief").put("task",goal).put("deps",JSONArray()).put("status","pending").put("attempts",0))
            }
            val named = direct.getJSONObject("arguments")
            val type = when (direct.getString("name")) { "arxiv_pdf" -> "pdf"; "organize_cards" -> "preview"; else -> "text" }
            if (newStep && type == "preview" && last?.optString("status") == "done") {
                for (prior in nodes.objects().dropLast(1)) prior.optJSONArray("deliverables")?.let { list ->
                    prior.put("deliverables", JSONArray(list.objects().filter { it.optString("kind") != "preview" }))
                }
            }
            val selectedCards = (ticket.optJSONArray("organizationMaterials") ?: selected).objects()
                .filter { it.optString("kind") == "card" && !it.optBoolean("approved") }
            val expected = if (type == "preview" && selectedCards.isNotEmpty()) JSONArray(selectedCards.mapIndexed { index, card ->
                JSONObject().put("id","preview-$index").put("kind","preview").put("subject",card.getString("key"))
            }) else StaffDeliveries.single("result",type,named.optString("id").ifBlank { goal.take(300) })
            nodes.getJSONObject(nodes.length()-1).put("deliverables",expected).put("directKey",directKey)
            save { it.put("nodes", nodes).put("toolCall", direct) }
        } else if (nodes.length()==0) {
            save { it.put("phase","主管编排").put("chiefModel",chief.model) }
            val context=services.context(240)
            val planInput=documents.plan(context).put("cardPermissions",cardPolicy.cardPermissions())
            requested?.let { planInput.put("requestedTool", it) }
            planInput.put("workspaceTools", JSONArray(catalog.specs().map { it.name })).put("toolOrigins", catalog.origins())
            planInput.put("shellEnvironment",shell.environment()).put("workspaceAccessManagement",
                "Chief 可单独调用 shell 的 workspaceWritable 参数修改当前工作区读写设置。Staff 继承该设置。")
            val proposed = try {
                json(chiefReply(context, planInput, PLAN, ChiefResponseTools.plan) { submission ->
                    val planned = submission.getJSONArray("nodes")
                    verifyCoverage(planned)
                    for (node in planned.objects()) for (item in node.getJSONArray("deliverables").objects())
                        StaffDeliveries.authorizePlan(item, cardPolicy, cardActions)
                }).getJSONArray("nodes")
            } catch (invalid: ChiefSubmissionException) {
                val problem = invalid.cause
                if (problem is com.mindtravel.reduction.runtime.loading.tool.ToolProblem) throw problem
                if (contract.requirements.isEmpty()) throw invalid
                pausePlan(invalid.message ?: "主管计划未覆盖原工单的交付要求")
                return
            }
            require(proposed.length() in 1..6) { "DAG 需要 1 至 6 个节点" }
            val workflow=AgentWorkflow()
            val specs = proposed.objects().associate { it.getString("id") to it.getJSONArray("deliverables") }
            if (planInput.has("requiredOutput")) require(specs.values.any { rows -> rows.objects().any { it.getString("kind") == "card" } }) { "本次要求交付卡片，请在计划中声明" }
            specs.values.forEach { rows -> rows.objects().forEach { StaffDeliveries.authorizePlan(it,cardPolicy,cardActions) } }
            val graphSpec = JSONArray(proposed.objects().map { JSONObject(it.toString()).apply { remove("deliverables"); remove("actor") } })
            val checked=workflow.define("ticket",goal,graphSpec.toString())
            require(checked.ok) { checked.message }
            val defaultActor = if (proposed.length() == 1) WorkspaceActor.CHIEF else WorkspaceActor.STAFF
            val actors = proposed.objects().associate { item ->
                item.getString("id") to WorkspaceActor.valueOf(item.optString("actor", defaultActor.value).uppercase())
            }
            for (n in workflow.plan("ticket")!!.nodes.values) {
                require(n.title.length<=160 && n.task.length<=3000) { "节点描述过长" }
                nodes.put(JSONObject().put("id",n.id).put("title",n.title).put("task",n.task)
                    .put("actor", actors.getValue(n.id).value).put("deliverables",specs.getValue(n.id)).put("deps",JSONArray(n.dependsOn)).put("status","pending").put("attempts",0))
            }
            save { it.put("nodes",nodes) }
        }
        // An interrupted ticket from an older version can already have successful nodes and tool receipts.
        // The Chief may append missing obligations; replanning must not erase that work or replay it.
        val uncovered = try { verifyCoverage(nodes); null }
            catch (e: IllegalArgumentException) { e.message ?: "计划未覆盖原工单的交付要求" }
        if (uncovered != null) {
            if (direct != null) { pausePlan(uncovered); return }
            val repairContext = services.context(1200)
            val repair = documents.plan(repairContext).put("cardPermissions",cardPolicy.cardPermissions())
                .put("existingNodes", nodes).put("deliveryPlanError", uncovered)
                .put("requestedCorrection", "通过 submit_report.omissions 给已有节点补充缺少的交付项。保留原计划、工单要求和已交付结果。")
            var amended = nodes
            try {
                chiefReply(repairContext, repair, REPORT, ChiefResponseTools.report) {
                    amended = revisedNodes(nodes, it.optJSONArray("omissions") ?: JSONArray())
                }
            } catch (invalid: ChiefSubmissionException) {
                pausePlan(invalid.message ?: uncovered)
                return
            }
            nodes = amended
            save { it.put("nodes", nodes) }
        }
        var graph=(0 until nodes.length()).associate { i -> nodes.getJSONObject(i).let { it.getString("id") to it } }
        val ticketDir=workDir(project,id)
        val visited = mutableSetOf<String>()
        fun progress() = StaffDeliveries.assess(store.detail(id),ticketDir,store.calls(id),artifacts)
        val resumeProgress = progress()
        for (item in resumeProgress.getJSONArray("missing").objects()) {
            // A completed restore can consume its trash entry before the ticket receives the receipt.
            // Saved lifecycle plans already contain the authorized source path; the call reconciles by operation id.
            if (resumingPlan) StaffDeliveries.authorizePlan(JSONObject(item.toString()),cardPolicy,
                if (item.getString("kind") == "card_action") null else cardActions)
            graph.getValue(item.getString("node")).let { if (it.optString("status") == "done") it.put("status","pending") }
        }
        // A write may have committed its receipt just before the previous process stopped.
        val missingOwners = resumeProgress.getJSONArray("missing").objects().map { it.getString("node") }.toSet()
        val recovered = graph.values.filter { n ->
            n.optString("status") in setOf("running","partial") && n.getString("id") !in missingOwners &&
                n.optJSONArray("deliverables")?.objects()?.let { rows -> rows.isNotEmpty() && rows.all { it.getString("kind") != "text" } } == true
        }
        if (recovered.isNotEmpty() && direct == null) {
            recovered.forEach { n ->
                val refs = JSONArray(resumeProgress.getJSONArray("fulfilled").objects().filter { it.getString("node") == n.getString("id") })
                val text = n.optString("output").ifBlank { refs.toString() }
                n.put("status","done").put("output",text).put("stopReason","returned")
                    .put("staffResult",StaffResult(text,fulfilled=refs).json())
            }
            save { it.put("nodes",nodes).put("deliveryProgress",resumeProgress) }
        }
        fun superviseNode(node: JSONObject, trigger: String, observed: JSONArray = JSONArray()): JSONObject {
            checkActive()
            val calls = JSONArray(store.calls(id).objects().filter { it.getString("node") == node.getString("id") })
            val context = services.context(1200)
            val input = documents.workspaceInput(context).put("role", "chief")
                .put("controlProtocol", "这是节点监督阶段。请调用 supervise_node，依据真实回执选择 continue、adjust、pause 或 stop。次数不是停止理由；继续不重放已确认工具，结果不确定的写入先核对回执。")
                .put("trigger", trigger).put("node", JSONObject(node.toString()).apply { remove("supervisions") })
                .put("deliveryProgress", progress())
                .put("toolCalls", context.text("supervision/calls", calls.toString()))
                .put("observedResults", context.text("supervision/results", observed.toString()))
            val decision = json(chiefReply(context, input, REPORT, ChiefResponseTools.supervise))
            save { current ->
                val history = node.optJSONArray("supervisions") ?: JSONArray().also { node.put("supervisions", it) }
                history.put(JSONObject().put("trigger", trigger).put("attempt", node.getInt("attempts"))
                    .put("callIds", JSONArray(calls.objects().map { it.getString("callId") }))
                    .put("callDigest", StaffDeliveries.digest(calls.toString().toByteArray(Charsets.UTF_8)))
                    .put("observedResultDigest", StaffDeliveries.digest(observed.toString().toByteArray(Charsets.UTF_8)))
                    .put("observedCallIds", JSONArray(observed.objects().map { it.getString("callId") }))
                    .put("decision", JSONObject(decision.toString())))
                if (decision.getString("action") in setOf("continue", "adjust"))
                    node.put("chiefGuidance", decision.optString("guidance").ifBlank { decision.getString("reason") })
                current.put("nodes", nodes).put("phase", "主管监督 · " + node.getString("title"))
            }
            return decision
        }
        fun stopByChief(decision: JSONObject): Nothing {
            checkActive()
            store.requestCancellation(id) { current ->
                check(current.getInt("epoch") == epoch && current.getString("status") == "running")
            }
            cancellation.cancel()
            throw java.util.concurrent.CancellationException("Chief 已停止执行：" + decision.getString("reason"))
        }
        fun pauseByChief(decision: JSONObject) {
            val checkedProgress = progress()
            save { current ->
                current.put("status", "paused").put("phase", "主管决定暂停").put("deliveryProgress", checkedProgress)
                    .put("chiefAssessment", decision.getString("reason")).put("error", decision.getString("reason"))
                    .put("result", decision.getString("reason")).put("summary", decision.getString("reason").take(360))
                if (decision.optString("question").isNotBlank())
                    current.put("userQuestion", decision.getString("question")).put("questionSource", "chief")
            }
        }
        execution@ while (true) {
        while(graph.values.any { it.optString("status")!="done" }) {
            val node=graph.values.firstOrNull { n ->
                n.optString("status")!="done" && n.getString("id") !in visited && n.getJSONArray("deps").let { deps ->
                    (0 until deps.length()).all { graph.getValue(deps.getString(it)).optString("status")=="done" }
                }
            } ?: break
            val nodeId=node.getString("id")
            visited += nodeId
            val actor = WorkspaceActor.valueOf(node.getString("actor").uppercase())
            shellActor = actor
            val endpoint = if (actor == WorkspaceActor.CHIEF) chief else staff
            val provider = if (direct == null) toolPlugins.packages.requireActive("harness") else null
            val attempt = WorkspaceNodeAttempt()
            verifyNodeProvider = {
                if (direct == null) {
                    val current = toolPlugins.packages.requireActive("harness")
                    check(current?.epoch == provider?.epoch) { "节点执行期间 Harness 已切换" }
                }
            }
            node.put("harness",provider?.id ?: "builtin").put("harnessVersion",provider?.version ?: 1)
            node.put("status","running").put("attempts",node.getInt("attempts")+1).put("model",direct?.getString("name") ?: endpoint.model)
            save { it.put("nodes",nodes).put("phase",actor.value.replaceFirstChar { c -> c.uppercase() }+" · "+node.getString("title")) }
            val context=services.context(1200,WorkspaceSourcePages(File(rootName),cardPolicy::requireFile,::checkActive))
            val upstream=JSONObject()
            val deps=node.getJSONArray("deps")
            for(i in 0 until deps.length()) upstream.put(deps.getString(i),context.workspaceText("node/"+deps.getString(i),graph.getValue(deps.getString(i)).getString("output")))
            nodeContext = context
            val bindings = projects().map { binding ->
                JSONObject().put("id",binding.projectId).apply { if (binding.projectId == project) put("path",binding.path).put("writable",binding.writable) }
            }
            val prompt=documents.workspaceInput(context).put("workspaceBindings", JSONArray(bindings)).put("assignment",node.getString("task")).put("upstream",upstream)
                .put("role",actor.value).put("recipient","chief")
                .put("chatAttachments",context.attachments(ticket.optJSONArray("chatAttachments") ?: JSONArray()))
                .put("cardPermissions",cardPolicy.cardPermissions())
                .put("shellEnvironment",shell.environment())
            prompt.put("executionLog",context.workspaceText("execution/log",store.executionLog(id).toString()))
            node.optString("chiefGuidance").takeIf(String::isNotBlank)?.let { prompt.put("chiefGuidance", it) }
            fun forNode(p:JSONObject, key:String) = JSONArray(p.getJSONArray(key).objects().filter { it.getString("node") == nodeId })
            val before = progress()
            audit.begin(node, actor, forNode(before,"missing"))
            shell.beginNode()
            val shellAudit = newAudit()
            activeAudit = audit
            activeShellAudit = shellAudit
            shellAudit.begin(node, actor, forNode(before, "missing"))
            val nodeDiagnostic = bindChiefDiagnosticContext(diagnostic,"workspace.node","node",JSONObject().put("node",nodeId)
                .put("attempt",node.getInt("attempts")).put("actor",actor.value),
                JSONObject().put("node",nodeId).put("attempt",node.getInt("attempts")).put("actor",actor.value)
                    .put("model",node.getString("model")).put("harness",node.getString("harness"))
                    .put("harnessVersion",node.getInt("harnessVersion")).put("status",node.getString("status"))
                    .put("executionKind",if(direct==null) "model" else "direct_tool").putOpt("tool",direct?.getString("name")))
            val harness = provider?.let { PackagedNodeHarness(toolPlugins.packages, it, nodeDiagnostic) }
            audit.diagnostic = nodeDiagnostic
            shellAudit.diagnostic = nodeDiagnostic
            shell.diagnostic = nodeDiagnostic
            val registry = catalog.asHarnessTools(nodeDiagnostic)
            prompt.put("deliverables",forNode(before,"missing")).put("alreadyDelivered",forNode(before,"fulfilled"))
            if (node.getInt("attempts") > 1) prompt.put("previousToolCalls",context.workspaceText("node/$nodeId/tool-calls",
                JSONArray(store.calls(id).objects().filter { it.optString("node") == nodeId }).toString()))
            var staffResult = StaffResult("")
            try {
                attempt.use {
                if (direct != null) {
                    val callId = UUID.randomUUID().toString()
                    val response = catalog.execute(ToolCall(callId, direct.getString("name"), direct.getJSONObject("arguments").toString()),
                        callId, "shortcut-" + callId, nodeDiagnostic).execution
                    staffResult = if (response.status == com.mindtravel.reduction.runtime.loading.tool.ToolExecution.Status.SUCCEEDED) StaffResult(response.text)
                        else StaffResult("", "failed", response.text)
                } else context.complete(prompt) { request ->
                    fun model(input: JSONObject): StaffResult {
                        val page = endpoint.request(WORK, input, registry.declarations()).copy(cancellation = cancellation, diagnostic = nodeDiagnostic)
                        val canRead = input.has("readProtocol")
                        return attempt.runPage(page, registry, canRead, ::checkActive, {
                            if (!audit.needsSupervision && !shellAudit.needsSupervision) NodeReview()
                            else {
                                val observed = JSONArray(audit.supervisionEvidence().objects() + shellAudit.supervisionEvidence().objects())
                                val decision = superviseNode(node, "repeated_failure", observed)
                                when (decision.getString("action")) {
                                    "continue", "adjust" -> {
                                        audit.acknowledgeSupervision(); shellAudit.acknowledgeSupervision()
                                        NodeReview(instruction = "［Chief 监督指导］" + node.getString("chiefGuidance"))
                                    }
                                    "pause" -> NodeReview(pauseReason = decision.getString("reason"))
                                    "stop" -> stopByChief(decision)
                                    else -> error("未知主管监督决定")
                                }
                            }
                        }) { outgoing ->
                            // A failed stream must not replay a partially received tool call.
                            retry.run { buildList { gateway.stream(outgoing) { add(it) } } }
                        }
                    }
                    staffResult = harness?.run(request,registry,::checkActive,::model) ?: model(request)
                    staffResult.pageRequest?.toString().orEmpty()
                }
                }
            } catch (e: java.util.concurrent.CancellationException) {
                throw e
            } catch (e: Exception) {
                checkActive()
                val reason = if (e is ChiefNetworkRetry.Exhausted) ChiefNetworkRetry.Exhausted.KIND else "failed"
                staffResult = StaffResult("", reason, e.message?.take(500) ?: "执行中断")
            }
            val output = staffResult.text
            val number=graph.keys.indexOf(nodeId)+1
            val subdir=File(ticketDir,"node-$number")
            val callRows = store.calls(id)
            save { t ->
                Files.createDirectories(subdir.toPath())
                val temp=Files.createTempFile(subdir.toPath(),"result-",".tmp")
                try {
                    Files.writeString(temp,output)
                    Files.move(temp,File(subdir,"result.md").toPath(),StandardCopyOption.ATOMIC_MOVE,StandardCopyOption.REPLACE_EXISTING)
                } finally { Files.deleteIfExists(temp) }
                if (staffResult.stopReason == "returned" && output.isNotBlank() &&
                    node.optJSONArray("deliverables")?.objects()?.any { it.getString("kind") == "text" } == true) node.put("textDelivery",output)
                node.put("stopReason",staffResult.stopReason).put("output",output).put("artifact","node-$number/result.md")
                t.put("nodes",nodes)
                val checked = StaffDeliveries.assess(t,ticketDir,callRows,artifacts)
                val fulfilled = forNode(checked,"fulfilled")
                val missing = forNode(checked,"missing")
                val done = missing.length() == 0 && (staffResult.stopReason == "returned" || fulfilled.length() > 0)
                val gaps = missing.objects().filter { it.getString("kind") in setOf("file","zip") }
                val reason = gaps.joinToString("；") { it.optString("reason").ifBlank { it.getString("subject") } }
                val result = if (!done && staffResult.stopReason == "returned")
                    staffResult.copy(stopReason="missing_artifact", blocker=reason.ifBlank { "缺少已核验的交付回执" }) else staffResult
                if (!done && direct == null && staffResult.stopReason == "returned" && gaps.isNotEmpty() &&
                    gaps.all { it.optBoolean("retryable", true) } && !node.optBoolean("fileRepairUsed")) {
                    node.put("fileRepairUsed", true)
                    visited.remove(nodeId)
                }
                node.put("status",if(done) "done" else "partial").put("stopReason",result.stopReason)
                    .put("staffResult", result.copy(fulfilled=fulfilled,missing=missing).json())
                t.put("deliveryProgress",checked)
            }
            if (staffResult.stopReason == "chief_paused") {
                val decision = node.getJSONArray("supervisions").let { it.getJSONObject(it.length() - 1).getJSONObject("decision") }
                pauseByChief(decision)
                return
            }
            if (staffResult.stopReason == ChiefNetworkRetry.Exhausted.KIND) {
                checkActive()
                if (store.pauseEmptyNetworkNode(id, epoch)) return
            }
        }
        verifyNodeProvider = {}
        val finalProgress = progress()
        val incomplete = graph.values.firstOrNull { it.optString("status") != "done" }
        if (incomplete != null || finalProgress.getJSONArray("missing").length() > 0) {
            if (direct != null) {
                val summary = StaffDeliveries.summary(finalProgress)
                save { it.put("status", "paused").put("phase", "交付待补齐").put("deliveryProgress", finalProgress)
                    .put("summary", summary).put("result", summary).put("error", summary) }
                return
            }
            val reviewNode = graph.values.firstOrNull { n ->
                n.optString("status") != "done" && n.getJSONArray("deps").let { deps -> (0 until deps.length()).all { graph.getValue(deps.getString(it)).optString("status") == "done" } }
            } ?: incomplete ?: graph.getValue(finalProgress.getJSONArray("missing").getJSONObject(0).getString("node"))
            val decision = superviseNode(reviewNode, "incomplete_delivery")
            when (decision.getString("action")) {
                "continue", "adjust" -> {
                    reviewNode.put("status", "partial")
                    visited.remove(reviewNode.getString("id"))
                    save { it.put("nodes", nodes).put("deliveryProgress", finalProgress).put("phase", "主管要求继续") }
                    continue@execution
                }
                "pause" -> { pauseByChief(decision); return }
                "stop" -> stopByChief(decision)
                else -> error("未知主管监督决定")
            }
        }
        if (direct != null) {
            val output = nodes.getJSONObject(nodes.length()-1).getString("output")
            val text = runCatching { JSONObject(output).getString("deliveryText") }.getOrNull() ?: output
            save { it.put("status","done").put("result",text).put("phase","已交付").put("deliveryProgress",finalProgress)
                .put("summary",text.take(360)).put("artifactDir",ticketDir.absolutePath) }
            return
        }
        save { it.put("phase",OrderReviews.FINAL_SYNTHESIS_PHASE) }
        val context=services.context(1200)
        val outputs=JSONObject()
        graph.forEach { (key,n) -> outputs.put(key,context.text("node/$key",n.getString("output"))) }
        val reportInput=documents.workspaceInput(context).put("outputs",outputs).put("execution",ChiefTickets.executionSummary(nodes))
            .put("role","chief").put("recipient","assistant").put("deliveryProgress",finalProgress)
            .put("executionLog",context.workspaceText("execution/log",store.executionLog(id).toString()))
        val cardsDelivered=CardDeliveries.list(store.detail(id))
        reportInput.put("toolCalls",context.text("calls",store.calls(id).toString()))
        if(cardsDelivered.length()>0)reportInput.put("deliveredCards",cardsDelivered)
        val rawReport = chiefReply(context, reportInput, REPORT, ChiefResponseTools.report)
        val report = ChiefDelivery.parse(rawReport)
        val omissions = JSONObject(rawReport).optJSONArray("omissions")?.objects().orEmpty()
        if (omissions.isNotEmpty()) {
            nodes = revisedNodes(nodes, JSONArray(omissions))
            graph = (0 until nodes.length()).associate { i -> nodes.getJSONObject(i).let { it.getString("id") to it } }
            val omissionCalls = store.calls(id)
            save { current ->
                current.put("nodes", nodes).put("result", report.report)
                    .put("deliveryProgress", StaffDeliveries.assess(current, ticketDir, omissionCalls, artifacts))
            }
            val reviewNode = graph.getValue(omissions.first().getString("node"))
            val decision = superviseNode(reviewNode, "omitted_delivery")
            when (decision.getString("action")) {
                "continue", "adjust" -> {
                    omissions.forEach { visited.remove(it.getString("node")) }
                    continue@execution
                }
                "pause" -> { pauseByChief(decision); return }
                "stop" -> stopByChief(decision)
                else -> error("未知主管监督决定")
            }
        }
        if(reportInput.has("requiredOutput")) {
            check(cardsDelivered.length()>0) { "个人工作区已收到材料，还需要生成或选择一张卡片才能交付" }
        }
        if (report.question.isNotBlank()) {
            save { it.put("status","paused").put("phase","等用户决定").put("failedPhase","完成交付")
                .put("error",report.summary).put("userQuestion",report.question).put("questionSource","chief").put("deliveryProgress",finalProgress) }
            return
        }
        val finalCalls = store.calls(id)
        save {
            verifyCoverage(it.getJSONArray("nodes"))
            val verified = StaffDeliveries.assess(it,ticketDir,finalCalls,artifacts)
            val reportedFiles = finalProgress.getJSONArray("fulfilled").objects()
                .filter { row -> row.getString("kind") in setOf("file","zip") }
                .associateBy { row -> row.getString("node") to row.getString("id") }
            val confirmed = JSONArray()
            for (row in verified.getJSONArray("fulfilled").objects()) {
                val prior = reportedFiles[row.getString("node") to row.getString("id")]
                if (prior != null && !prior.getJSONObject("receipt").similar(row.getJSONObject("receipt"))) {
                    row.put("observedRevision", row.getJSONObject("receipt").getString("revision")).remove("receipt")
                    row.put("reason","主管汇报期间文件版本发生变化，请继续原工单复核 " + row.getString("subject"))
                    verified.getJSONArray("missing").put(row)
                } else confirmed.put(row)
            }
            verified.put("fulfilled", confirmed)
            if (verified.getJSONArray("missing").length() > 0) {
                val gaps = verified.getJSONArray("missing").objects().joinToString("；") { row ->
                    row.optString("reason").ifBlank { row.getString("subject") }
                }
                it.put("status","paused").put("phase","交付待补齐").put("deliveryProgress",verified)
                    .put("error","交付复核未通过：$gaps")
                return@save
            }
            if(report.reviewSubject.isNotBlank())it.put("reviewSubject",report.reviewSubject)
            it.put("summary",report.summary).put("result",report.report).put("deliveryProgress",verified).put("status","done").put("phase","已交付").put("artifactDir",ticketDir.absolutePath) }
        return
        }
    }

    private val PLAN get() = services.promptBody("workflow/plan")
    private val WORK get() = services.promptBody("workflow/work")
    private val REPORT get() = services.promptBody("workflow/report")

    private companion object {
        fun toolCall(name: String, arguments: JSONObject) = JSONObject().put("name",name).put("arguments",arguments)
    }
}
