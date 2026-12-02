package com.mindtravel.reduction.plugin.harness.legacy.host.management

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.loading.tool.ToolReceipt
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * The JSON-shaped seam between Chief tools / desktop and phone entries and TaskManager.
 *
 * Subagent A's TaskManager owns selection, owner transactions, receipts and journal recovery.
 * This adapter only carries an already host-issued [ManagementAuthorization] to it; it never
 * lets a model argument grant a role, scope, action or authorization epoch.
 */
interface TaskManagementHost {
    fun list(authorization: ManagementAuthorization, request: JSONObject): JSONObject
    fun read(authorization: ManagementAuthorization, ref: String): JSONObject
    fun prepare(authorization: ManagementAuthorization, request: JSONObject): JSONObject
    fun apply(authorization: ManagementAuthorization, operationId: String, request: JSONObject): JSONObject
    fun resume(authorization: ManagementAuthorization, operationId: String, request: JSONObject): JSONObject
    fun operation(authorization: ManagementAuthorization, operationId: String): JSONObject
}

/**
 * Shared request rules. Chief tools and the authenticated desktop/phone entries both call this
 * object, so filtering, pagination and batch semantics cannot drift apart.
 */
object TaskManagementRequests {
    private val authorityFields = setOf(
        "principal", "subject", "role", "claims", "authorization", "authorizationEpoch", "epoch",
        "actions", "capabilities", "permissions", "bindings", "targetBinding", "global",
        "actingAs", "deviceId", "grant"
    )

    fun dispatch(host: TaskManagementHost, authorization: ManagementAuthorization, action: String,
                 arguments: JSONObject): JSONObject {
        val args = sanitize(arguments)
        return when (action) {
            "task_list", "task-list", "list" -> list(host, authorization, args)
            "task_read", "task-read", "read" -> read(host, authorization, args.getString("ref"))
            "task_manage", "task-manage", "manage" -> when (val mode = args.getString("mode")) {
                "prepare" -> prepare(host, authorization, args)
                "apply" -> apply(host, authorization, args)
                "resume" -> resume(host, authorization, args)
                else -> throw IllegalArgumentException("未知管理阶段：$mode")
            }
            "task_operation", "task-operation", "operation" -> operation(host, authorization, args.getString("operationId"))
            else -> throw IllegalArgumentException("未知管理操作：$action")
        }
    }

    fun list(host: TaskManagementHost, authorization: ManagementAuthorization, request: JSONObject): JSONObject {
        requireCapability(authorization, ManagementCapability.LIST)
        val list = sanitize(request)
        val kinds = list.optString("kind", "all")
        if (kinds.isNotBlank() && kinds != "all") ManagementTargetKind.parse(kinds)
        require(list.optInt("limit", 50) in 1..200) { "每页数量须在 1 至 200 之间" }
        return host.list(authorization, list)
    }

    fun read(host: TaskManagementHost, authorization: ManagementAuthorization, ref: String): JSONObject {
        requireCapability(authorization, ManagementCapability.READ)
        require(ref.isNotBlank()) { "请使用任务列表返回的引用" }
        return host.read(authorization, ref)
    }

    fun prepare(host: TaskManagementHost, authorization: ManagementAuthorization, request: JSONObject): JSONObject {
        requireCapability(authorization, ManagementCapability.MANAGE)
        val prepared = sanitize(request)
        val action = ManagementAction.parse(prepared.getString("action"))
        requireAction(authorization, action)
        val targets = prepared.optJSONArray("targets") ?: throw IllegalArgumentException("请列出要操作的目标")
        require(targets.length() > 0) { "请至少选择一个目标" }
        for (index in 0 until targets.length()) {
            val target = targets.optJSONObject(index) ?: throw IllegalArgumentException("目标引用格式无效")
            require(target.optString("ref").isNotBlank()) { "请使用任务列表返回的宿主引用" }
        }
        val keep = prepared.optJSONArray("keep") ?: JSONArray()
        for (index in 0 until keep.length()) {
            require(keep.optString(index).isNotBlank()) { "保留引用格式无效" }
        }
        return host.prepare(authorization, prepared)
    }

    fun apply(host: TaskManagementHost, authorization: ManagementAuthorization, request: JSONObject): JSONObject {
        requireCapability(authorization, ManagementCapability.MANAGE)
        val operationId = request.optString("operationId").trim()
        require(operationId.isNotEmpty()) { "请使用 prepare 返回的操作标识" }
        return host.apply(authorization, operationId, sanitize(request))
    }

    fun resume(host: TaskManagementHost, authorization: ManagementAuthorization, request: JSONObject): JSONObject {
        requireCapability(authorization, ManagementCapability.MANAGE)
        val operationId = request.optString("operationId").trim()
        require(operationId.isNotEmpty()) { "请使用原操作标识" }
        return host.resume(authorization, operationId, sanitize(request))
    }

    fun operation(host: TaskManagementHost, authorization: ManagementAuthorization, operationId: String): JSONObject {
        requireCapability(authorization, ManagementCapability.OPERATION)
        require(operationId.isNotBlank()) { "请使用操作标识" }
        return host.operation(authorization, operationId)
    }

    fun sanitize(arguments: JSONObject): JSONObject {
        val denied = arguments.keySet().filter { it in authorityFields }
        if (denied.isNotEmpty()) {
            throw ToolProblem("permission", "管理参数不接受模型自造权限字段：" + denied.joinToString("、"))
        }
        return JSONObject(arguments.toString()).apply { remove("summary") }
    }

    private fun requireCapability(authorization: ManagementAuthorization, capability: ManagementCapability) {
        if (!authorization.permits(capability))
            throw ToolProblem("permission", "当前管理主体没有 ${capability.name.lowercase()} 授权")
    }

    private fun requireAction(authorization: ManagementAuthorization, action: ManagementAction) {
        if (!authorization.approves(action))
            throw ToolProblem("permission", "当前管理主体没有 ${action.wire} 授权")
    }
}

/**
 * Adapts the core [TaskManager] to the JSON seam used by Chief tools and host entry points.
 * The host reference returned by task_list/task_read is the frozen target identity; a model
 * cannot invent a target that the manager will not revalidate against the owner stores.
 */
class TaskManagerHostAdapter(private val manager: TaskManager) : TaskManagementHost {
    override fun list(authorization: ManagementAuthorization, request: JSONObject): JSONObject {
        val view = request.optString("view", "all")
        val kinds = when (val kind = request.optString("kind", "all")) {
            "", "all" -> ManagementTargetKind.entries.toSet()
            else -> setOf(ManagementTargetKind.parse(kind))
        }
        val project = request.optString("project").takeIf(String::isNotBlank)
        val limit = request.optInt("limit", 50).coerceIn(1, 200)
        val cursor = request.optString("cursor").takeIf(String::isNotBlank)
        return manager.list(authorization, TaskListRequest(view, kinds, project, limit, cursor)).toJson()
    }

    override fun read(authorization: ManagementAuthorization, ref: String): JSONObject =
        manager.read(authorization, target(ref))

    override fun prepare(authorization: ManagementAuthorization, request: JSONObject): JSONObject {
        val action = ManagementAction.parse(request.getString("action"))
        val targets = toTargets(request.optJSONArray("targets") ?: JSONArray())
        val keep = toTargets(request.optJSONArray("keep") ?: JSONArray())
        val parameters = parameters(request.optJSONObject("parameters"))
        val operationId = request.optString("operationId").trim()
            .ifBlank { operationId(action, targets, keep, parameters, authorization) }
        return manager.prepare(authorization, ManageCommand(operationId, action, targets, keep, parameters)).toJson()
    }

    override fun apply(authorization: ManagementAuthorization, operationId: String, request: JSONObject): JSONObject =
        manager.apply(authorization, operationId).toJson()

    override fun resume(authorization: ManagementAuthorization, operationId: String, request: JSONObject): JSONObject =
        manager.resume(authorization, operationId).toJson()

    override fun operation(authorization: ManagementAuthorization, operationId: String): JSONObject =
        manager.operation(authorization, operationId).toJson()

    private fun target(raw: String): ManagementTarget {
        val value = runCatching { JSONObject(raw.trim()) }.getOrElse {
            throw IllegalArgumentException("请使用 task_list/task_read 返回的宿主引用，不能使用标题或自行编号")
        }
        val reference = value.optJSONObject("reference") ?: value
        return runCatching { ManagementTarget.fromJson(reference) }.getOrElse {
            throw IllegalArgumentException("宿主引用缺少对象类型、身份或版本")
        }
    }

    private fun toTargets(array: JSONArray): List<ManagementTarget> = (0 until array.length()).map { index ->
        val element = array.optJSONObject(index)
        if (element == null) {
            target(array.getString(index))
        } else {
            element.optString("ref").takeIf(String::isNotBlank)?.let { target(it) }
                ?: element.optJSONObject("reference")?.let { ManagementTarget.fromJson(it) }
                ?: ManagementTarget.fromJson(element)
        }
    }

    private fun parameters(value: JSONObject?): Map<String, String> {
        if (value == null) return emptyMap()
        return value.keySet().associateWith { key -> value.opt(key)?.toString().orEmpty() }
    }

    private fun operationId(action: ManagementAction, targets: List<ManagementTarget>,
                            keep: List<ManagementTarget>, parameters: Map<String, String>,
                            authorization: ManagementAuthorization): String {
        val material = JSONObject().put("action", action.wire)
            .put("targets", JSONArray(targets.map { it.identityJson() }))
            .put("keep", JSONArray(keep.map { it.identityJson() }))
            .put("parameters", JSONObject().apply { parameters.forEach { (key, value) -> put(key, value) } })
            .put("epoch", authorization.epoch)
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(material.toString().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "mg-$digest"
    }
}

/**
 * Chief-only tool declarations. They are never registered in the Staff/shared catalogue:
 * ChiefOffice builds a registry from [tools] only for planning, supervision and reporting.
 */
class TaskManagementTools(
    private val host: () -> TaskManagementHost?,
    private val authorization: () -> ManagementAuthorization?,
    private val checkAccess: () -> Unit = {}
) {
    fun tools(): List<ChatTool> = listOf(
        tool(taskListSpec, ManagementCapability.LIST) { service, granted, args ->
            TaskManagementRequests.list(service, granted, args)
        },
        tool(taskReadSpec, ManagementCapability.READ) { service, granted, args ->
            TaskManagementRequests.read(service, granted, args.optString("ref").trim())
        },
        tool(taskManageSpec, ManagementCapability.MANAGE) { service, granted, args ->
            TaskManagementRequests.dispatch(service, granted, "task_manage", args)
        },
        tool(taskOperationSpec, ManagementCapability.OPERATION) { service, granted, args ->
            TaskManagementRequests.operation(service, granted, args.optString("operationId").trim())
        }
    )

    /** The Chief-only registry. It is never merged into the Staff/shared WorkspaceTools catalogue. */
    fun register(): ToolRegistry = ToolRegistry(tools())

    private fun tool(
        spec: ToolSpec,
        capability: ManagementCapability,
        call: (TaskManagementHost, ManagementAuthorization, JSONObject) -> JSONObject
    ): ChatTool = object : ChatTool {
        override val spec: ToolSpec = spec

        override fun execute(argumentsJson: String): String = executeWithOutcome(argumentsJson).text

        override fun executeWithOutcome(argumentsJson: String): ToolExecution {
            checkAccess()
            val arguments = TaskManagementRequests.sanitize(JSONObject(argumentsJson))
            val service = host() ?: return missingCapability()
            val granted = authorization() ?: return missingCapability()
            if (!granted.permits(capability))
                throw ToolProblem("permission", "当前管理主体没有 ${capability.name.lowercase()} 授权")
            val receipt = try {
                call(service, granted, arguments)
            } catch (_: UnsupportedOperationException) {
                return missingCapability()
            } catch (_: NotImplementedError) {
                return missingCapability()
            }
            return receiptExecution(receipt)
        }

        override fun pictures(): List<ChatImage> = emptyList()
    }

    private fun receiptExecution(receipt: JSONObject): ToolExecution {
        val status = receipt.optString("status")
        val failed = status in setOf("failed", "denied", "missing_capability", "unsupported") ||
            receipt.optString("capability") == "missing"
        val receipts = (receipt.optJSONArray("receipts") ?: JSONArray()).objects().mapNotNull { row ->
            val kind = row.optString("kind")
            val ref = row.optString("ref").ifBlank { row.optString("target") }
            if (kind.isBlank() || ref.isBlank()) null else ToolReceipt(
                kind = kind,
                ref = ref,
                revision = row.optString("revision").ifBlank { row.optString("inputRevision") }
            )
        }
        return ToolExecution(
            text = receipt.toString(),
            status = if (failed) ToolExecution.Status.FAILED else ToolExecution.Status.SUCCEEDED,
            receipts = receipts,
            errorCode = if (failed) status.ifBlank { "management_failed" } else null
        )
    }

    private fun missingCapability(): ToolExecution = ToolExecution(
        text = JSONObject().put("status", "failed").put("missingCapability", "task_management")
            .put("message", "当前宿主没有提供任务管理服务，无法读取或管理任务与待答；不会改用 Staff 任务或 Shell 猜测。")
            .toString(),
        status = ToolExecution.Status.FAILED,
        errorCode = "missing_capability"
    )

    internal companion object {
        internal val taskListSpec = ToolSpec(
            "task_list",
            "读取宿主签发范围内的任务、工单、执行记录、待答与验收视图。分页时传入上次返回的游标。",
            listOf(
                ToolParam("view", "要读取的视图。all 为当前授权范围内的全部视图。", false,
                    choices = listOf("all", "pending", "archived")),
                ToolParam("kind", "对象类型；all 返回当前授权内的全部类型。", false,
                    choices = listOf("all") + ManagementTargetKind.entries.map { it.wire }),
                ToolParam("project", "可选的宿主目标项目过滤；不能扩大本次授权绑定。空为全部授权范围。", false),
                ToolParam("cursor", "上次 task_list 返回的不透明分页游标。", false),
                ToolParam("limit", "本页最多返回的对象数，默认 50。", false, jsonType = JsonType.Integer)
            )
        )

        internal val taskReadSpec = ToolSpec(
            "task_read",
            "读取一个宿主签发的对象引用，返回当前版本、关联任务、问题、执行与回执。读取不改动业务数据。",
            listOf(ToolParam("ref", "task_list 或 task_manage 返回的宿主引用，不能使用标题代替。"))
        )

        internal val taskManageSpec = ToolSpec(
            "task_manage",
            "管理任务与待答。prepare 冻结目标、保留项和动作并返回操作标识；apply 使用固定清单执行；resume 按原操作继续并重新核验当前授权。",
            listOf(
                ToolParam("mode", "prepare 固定清单；apply 执行已固定清单；resume 继续原操作。",
                    choices = listOf("prepare", "apply", "resume")),
                ToolParam("operationId", "apply 或 resume 使用的操作标识；prepare 省略时由宿主签发。", false),
                ToolParam("action", "prepare 时整批目标的单一动作；apply/resume 以原清单为准。", false,
                    choices = ManagementAction.entries.map { it.wire }),
                ToolParam("targets", "prepare 时要操作的目标；每项只带宿主引用。", false,
                    jsonType = JsonType.Array, items = JsonType.Object, fields = listOf(
                        ToolParam("ref", "task_list/task_read 返回的宿主引用")
                    )),
                ToolParam("keep", "明确保留、不得进入本批次的宿主引用。", false,
                    jsonType = JsonType.Array, items = JsonType.Text),
                ToolParam("parameters", "动作参数；不含角色、范围或授权字段。", false, jsonType = JsonType.Object),
                ToolParam("cursor", "prepare 所在列表页的不透明游标，用于复核选择。", false)
            )
        )

        internal val taskOperationSpec = ToolSpec(
            "task_operation",
            "按操作标识读取逐项结果、存档引用、真实计数及仍待观察的停止情况。旧的逐项回执仍受当前读取权限约束。",
            listOf(ToolParam("operationId", "prepare 返回或宿主签发的操作标识。"))
        )
    }
}
