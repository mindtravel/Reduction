package com.mindtravel.reduction.plugin.harness.legacy.host

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOffice
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.api.workflow.AssistantTaskHarness

import com.mindtravel.reduction.runtime.permissions.AssistantWorkspaceBindings
import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.permissions.StaffRunGrants
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.workflow.ASSISTANT_MAIN_CONVERSATION
import com.mindtravel.reduction.runtime.api.workflow.ChiefAttachment
import com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceRef
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceResultRef
import com.mindtravel.reduction.plugin.harness.legacy.core.ActivityTarget
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary
import com.mindtravel.reduction.plugin.harness.shared.TaskAnswerDelivery
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class LegacyHarness(
    private val settings: () -> StaffRunGrants,
    private val activity: LegacyActivity,
    private val orders: WorkOrders,
    private val chief: ChiefOffice,
    private val originals: com.mindtravel.reduction.runtime.api.materials.WorkspaceCardStore,
    private val cards: WorkspaceCardLibrary,
    private val hasPendingDraft: (String, String) -> Boolean,
    private val activePhone: () -> String?,
    receiveAnswer: (String, String, String, String) -> Boolean,
    private val verifySourceMessage: (ChiefDispatchOrigin) -> String,
    private val receiveNotification: (JSONObject) -> Boolean,
) : AssistantTaskHarness<AssistantWorkspaceBindings, AssistantToolsBinding, StaffRunGrants, ActivityTarget> {
    private val accessLock = Any()
    private val worker = Executors.newSingleThreadScheduledExecutor { Thread(it, "legacy-harness").apply { isDaemon = true } }
    private val activation = UUID.randomUUID().toString()
    private var monitorStarted = false
    @Volatile private var closing = false
    @Volatile private var backgroundFailure: Exception? = null
    private val delivery = TaskAnswerDelivery(orders.questions, { binding ->
        !closing && (binding.origin.isEmpty() || binding.origin == activePhone()) &&
            (binding.project.isEmpty() || binding.scope == chief.questionScope(binding.project))
    }, receiveAnswer)

    init { chief.onNotificationReady = ::wake }

    private fun checkOpen() {
        check(!closing) { "工作区已停止接收请求" }
        backgroundFailure?.let { throw it }
    }

    private fun <T> use(action: () -> T): T = synchronized(accessLock) {
        checkOpen()
        action()
    }

    override fun scope(project: String): String {
        checkOpen()
        val scope = chief.questionScope(project)
        if (scope.isEmpty()) return scope
        val mount = settings().agentDirectories.single { it.projectId == project }
        return UUID.nameUUIDFromBytes(JSONArray(listOf(activation, scope, mount.toJson(), WorkflowPolicy.workspace(project).toString()))
            .toString().toByteArray(Charsets.UTF_8)).toString()
    }

    override fun bindAssistant(
        origin: ChiefDispatchOrigin?, turn: String, access: AssistantWorkspaceBindings, target: String,
        notify: Boolean, authority: WorkspaceAuthorization?,
    ): AssistantToolsBinding {
        checkOpen()
        if (origin == null || access.bindings.isEmpty()) return AssistantToolsBinding(emptyList()) { it }
        val scopes = access.bindings.associate { it.first.projectId to it.second }
        fun maySubmit(project: String) = WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task") &&
            WorkflowPolicy.workspace(project).permitsTool("delegate_task")
        fun verify(project: String) {
            require(scopes[project] == scope(project) && scopes.containsKey(project)) { "工作区绑定已变化" }
        }
        fun <T> authorized(project: String, action: () -> T): T {
            fun perform() = use { verify(project); action() }
            return if (authority == null) perform() else authority.withCurrent(::perform)
        }
        val permitted = scopes.keys.filter(::maySubmit)
        val submit = object : ChatTool {
            override val spec = ToolSpec("send_request", "Submit the saved user message and its attachments to the selected workspace.",
                listOf(ToolParam("project", "Authorized workspace", choices = permitted)))
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val arguments = JSONObject(argumentsJson)
                require(arguments.keySet() == setOf("project"))
                val project = arguments.getString("project")
                return authorized(project) {
                    require(maySubmit(project))
                    val original = verifySourceMessage(origin)
                    val request = UUID.nameUUIDFromBytes(JSONArray(listOf("legacy-workspace-request", origin.libraryId, project,
                        chief.questionScope(project), origin.messageId)).toString().toByteArray(Charsets.UTF_8))
                    val args = JSONObject().put("request", request.toString()).put("project", project)
                        .put("goal", original).put("files", JSONArray())
                    val destination = if (notify) ChiefNotificationTarget(target, turn, origin.messageId, origin.at) else null
                    val receipt = chief.submitForConversation(args, destination, origin,
                        checkAccess = { checkOpen(); verify(project); require(maySubmit(project)) })
                    val awaiting = receipt.optBoolean("awaitingNotification")
                    receipt.put("requestReference", resultReference(project, "ticket/" + receipt.getString("id")).toJson())
                    ToolExecution(receipt.toString(), awaitingNotification = awaiting, notificationProject = project.takeIf { awaiting })
                }
            }
        }
        val query = object : ChatTool {
            override val spec = ToolSpec("read_result", "Read a workspace's committed records or follow a previously returned result.",
                listOf(ToolParam("project", "Authorized workspace", choices = scopes.keys.toList()),
                    ToolParam("query", "Task ID or workspace search", required = false),
                    ToolParam("reference", "Copy a previously returned request or result reference.", required = false, jsonType = JsonType.Object,
                        fields = listOf(ToolParam("harnessId", "Source identity"), ToolParam("workspaceId", "Workspace name"),
                            ToolParam("workspaceIdentity", "Stable workspace identity"), ToolParam("resource", "Workspace record")))))
            override fun execute(argumentsJson: String): String {
                val args = JSONObject(argumentsJson)
                require(args.keySet().all { it in setOf("project", "query", "reference") })
                require(!(args.has("query") && args.has("reference")))
                val project = args.getString("project")
                return authorized(project) {
                    val path = args.optJSONObject("reference")?.let {
                        val reference = WorkspaceResultRef.fromJson(it)
                        require(reference == resultReference(project, reference.resource)) { "结果引用不属于当前 Harness 和工作区" }
                        reference.resource
                    } ?: args.optString("query").takeIf(String::isNotBlank)
                    if (args.has("reference")) requireNotNull(args.optJSONObject("reference"))
                    read(project, path).toString()
                }
            }
        }
        return AssistantToolsBinding((if (permitted.isEmpty()) emptyList() else listOf(submit)) + query) { it }
    }

    private fun resultReference(project: String, resource: String) =
        WorkspaceResultRef("legacy", WorkspaceRef(project, chief.questionScope(project).also { require(it.isNotEmpty()) }), resource)

    override fun workspaces() = use { JSONObject().put("protocol", "legacy-workspace-v1").put("workspaces", directory(false)) }
    override fun read(project: String, query: String?, offset: Long): JSONObject = use {
        when {
            query.isNullOrBlank() -> chief.directory.tasks(project, "all", Math.toIntExact(offset))
            query.startsWith("ticket/") -> chief.receipt(project, UUID.fromString(query.removePrefix("ticket/")).toString())
            else -> chief.consultContext(project, query).put("scope", scope(project))
        }
    }
    override fun change(project: String, id: String, action: String, expectedScope: String?, authority: WorkspaceAuthorization?): JSONObject {
        fun perform() = use {
            if (expectedScope != null) require(expectedScope == scope(project))
            chief.change(project, id, if (action == "retry") "resume" else action)
            JSONObject().put("ok", true)
        }
        return if (authority == null) perform() else authority.withCurrent(::perform)
    }
    override fun panel(request: WorkspacePanelRequest, authority: WorkspaceAuthorization?): JSONObject =
        error("该工作区使用任务页")
    override fun openFolder(project: String) = use { chief.openFolder(project) }
    override fun paperOriginal(project: String, id: String, sha256: String) =
        use { chief.paperOriginal(project, id, sha256) }

    private fun directory(paired: Boolean): JSONArray {
        val rows = if (paired) chief.directory.phoneDirectory() else chief.directory.directory()
        for (index in 0 until rows.length()) {
            val row = rows.getJSONObject(index)
            if (row.has("scope")) row.put("scope", scope(row.getString("id")))
        }
        return rows
    }

    override fun taskView(action: String, args: JSONObject, paired: Boolean): Any? = use {
        val project = args.optString("project")
        fun rawScope(): JSONObject {
            if (paired) require(args.getString("scope") == scope(project)) { "工作区绑定已变化" }
            return JSONObject(args.toString()).put("scope", chief.questionScope(project))
        }
        fun <T> bound(read: () -> T): T = if (paired) chief.directory.phoneRead(rawScope(), read) else read()
        when (action) {
            "directory" -> directory(paired)
            "topics" -> JSONObject(chief.topicCatalog.labels)
            "submit", "task-submit" -> {
                require(!paired)
                if (action == "task-submit") require(args.keySet() == setOf("project", "goal", "files", "request") &&
                    args.getJSONArray("files").length() > 0)
                JSONObject().put("id", chief.submit(args))
            }
            "tasks", "list" -> if (paired) chief.directory.phoneTasks(rawScope())
                else chief.directory.tasks(project, args.optString("filter", "all"), args.optInt("offset"),
                    args.optString("topic", "all"), args.optBoolean("overview"))
            "order" -> if (paired) chief.directory.phoneOrder(rawScope()) else chief.directory.order(project, args.getString("id"))
            "detail" -> bound { chief.view(project, args.getString("id")).apply { if (paired) { remove("root"); remove("artifactDir") } } }
            "receipt" -> bound { chief.receipt(project, args.getString("id")) }
            "report" -> bound { chief.report(project, args) }
            "report-page" -> bound { chief.reportPage(rawScope()) }
            "record" -> if (args.optString("view") == "dependencies") chief.directory.dependencyRecord(rawScope())
                else if (paired) chief.directory.phoneRecord(rawScope()) else null
            "order-review-material" -> bound { chief.reviewMaterial(args) }
            "frozen-card-page" -> bound { chief.frozenCardPage(project, args, desktopArchive = !paired) }
            "task-original" -> bound { chief.taskOriginal(args) }
            "task-original-options" -> if (paired) null else chief.taskOriginalOptions(args)
            "refresh-question-wording" -> if (paired) null else chief.refreshQuestionWording(project)
            "topic", "materials", "order-review", "order-evidence", "revise-organization", "approve-organization",
            "publish-card", "approve-paper" -> {
                require(!paired) { "此操作仅供电脑本机使用" }
                when (action) {
                    "topic" -> chief.directory.setTopic(project, args.getString("target"), args.getString("topic")).let { JSONObject().put("ok", true) }
                    "materials" -> chief.materialOptions(args)
                    "order-review" -> chief.reviewOrder(args).let { JSONObject().put("ok", true) }
                    "order-evidence" -> chief.recordEvidence(args).let { JSONObject().put("ok", true) }
                    "revise-organization" -> chief.reviseOrganization(args).let { JSONObject().put("ok", true) }
                    "approve-organization" -> chief.approveOrganization(args, cards, hasPendingDraft)
                    "publish-card" -> chief.publishCard(args, originals)
                    else -> JSONObject().put("card", chief.approvePaper(project, args.getString("id"),
                        args.getString("sha256"), cards, args.optString("arxivId")))
                }
            }
            else -> null
        }
    }

    override fun questions() = use { chief.questions() }
    override fun ask(project: String, turn: String, prompt: String, choices: List<String>, subjectContext: String) =
        use { chief.askUser(project, turn, prompt, choices, subjectContext = subjectContext) }
    override fun answer(args: JSONObject, origin: String, authority: WorkspaceAuthorization?): JSONObject {
        fun perform() = use {
            require(origin.isEmpty() || origin == activePhone()) { "手机授权已变化" }
            chief.answerQuestion(args, origin) { delivery.deliver(it) }
            JSONObject().put("ok", true)
        }
        return if (authority == null) perform() else authority.withCurrent(::perform)
    }
    override fun answerSource(version: String) = use { orders.answerBinding(version)?.origin?.takeIf(String::isNotBlank) }
    override fun answerAuthorization(version: String): () -> Boolean = use {
        val binding = orders.answerBinding(version)
        val authorize = { binding != null && delivery.isAuthorized(binding) }
        authorize
    }
    override fun deliverQueuedAnswers() {
        checkOpen()
        delivery.deliverAll()
    }
    override fun pending(source: String) = use { chief.pendingNotifications(source, activePhone()) }
    override fun acknowledge(source: String, id: String, receipt: JSONObject?) = use {
        chief.acknowledgeNotification(source, id, activePhone())
    }
    override fun updatePermissions(current: StaffRunGrants, proposed: StaffRunGrants, save: () -> Unit) =
        use { activity.updatePermissions(current, proposed, save) }
    override fun activity(limit: Int) = use { activity.activity(limit) }
    override fun activityDetail(target: ActivityTarget) = use { activity.detail(target) }

    override fun refresh() = use {
        chief.syncBindings()
        if (!monitorStarted) {
            monitorStarted = true
            worker.scheduleWithFixedDelay({ background { use { activity.poll(settings()) }; publish() } },
                0, 5, TimeUnit.SECONDS)
        }
    }

    override fun wake() {
        if (closing || backgroundFailure != null) return
        try { worker.execute { background(::publish) } }
        catch (error: java.util.concurrent.RejectedExecutionException) {
            if (!closing) throw error
        }
    }

    private fun publish() {
        val events = use { chief.pendingNotifications(ChiefNotificationTarget.DESKTOP, activePhone()) }
        for (index in 0 until events.length()) {
            if (closing) return
            val event = events.getJSONObject(index)
            if (!receiveNotification(event)) return
            synchronized(accessLock) {
                if (closing) return
                chief.acknowledgeNotification(ChiefNotificationTarget.DESKTOP, event.getString("id"), activePhone())
            }
        }
    }

    private fun background(action: () -> Unit) {
        if (closing || backgroundFailure != null) return
        try { action() } catch (failure: Exception) {
            if (!closing) {
                backgroundFailure = failure
                throw failure
            }
        }
    }

    override fun close() {
        synchronized(accessLock) { closing = true; worker.shutdown() }
        check(worker.awaitTermination(30, TimeUnit.SECONDS)) { "旧版 Chief 的通知或执行监视尚未停止" }
        activity.stop(settings())
        chief.close()
    }
}
