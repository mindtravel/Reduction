package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.management.TaskManagementTools
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.chat.model.ToolLifetime
import com.mindtravel.reduction.runtime.chat.model.toModelInput

import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.JsonType
import com.mindtravel.reduction.runtime.api.model.ModelFailure
import com.mindtravel.reduction.runtime.api.model.ModelFailureKind
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessHooks
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessPolicy
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessRetryPolicy
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ModelLoop
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import org.json.JSONArray
import org.json.JSONObject

/** One structured reply to the current stage. Only the host schedules work or reads a resource. */
internal open class ChiefSubmissionException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)
private class MissingChiefSubmission : ChiefSubmissionException("主管回复中缺少本阶段的提交")

internal object ChiefResponseTools {
    // Management declarations are part of every Chief stage. ChiefOffice supplies the real
    // host-issued authorization and registry; these fields are the shared stage declarations.
    internal val task_list = TaskManagementTools.taskListSpec
    internal val task_read = TaskManagementTools.taskReadSpec
    internal val task_manage = TaskManagementTools.taskManageSpec
    internal val task_operation = TaskManagementTools.taskOperationSpec

    private val deliveryFields = listOf(
        ToolParam("kind","按用户收到的成果声明。文件用 file，压缩包用 zip，即使它放在成果卡里。纯文本报告用 text，卡片用 card，移动、删除、恢复用 card_action。",choices=listOf("text","card","card_action","pdf","preview","file","zip")),
        ToolParam("subject","card 和 card_action 的已有卡片使用 search_cards/read_card 返回的卡片 ID；新建卡片填写完整目标名称。text 填结论或报告；file、zip 填相对文件路径，不含 /work 或 /workspace 前缀。"),
        ToolParam("source","file 或 zip 的文件来源。work 为本工单 /work 目录，也是新工单默认值；workspace 为工作区目录，交付已有文件时明确选择。",false,choices=listOf("work","workspace")),
        ToolParam("requirementId","file 或 zip 如对应原工单 deliveryContract，必须引用其中的 id；subject 填确切的交付文件名或工作区相对路径。原工单的成员及内容条件自动继承。",false),
        ToolParam("action","card_action 必填；card 已有卡交付为 card.deliver，新建或改写为 card.write",false,choices=listOf("card.move","card.delete","card.restore","card.deliver","card.write")),
        ToolParam("to","card.move 必填新全名；card.restore 只在指定新路径时填写",false),
        ToolParam("trashId","指明要恢复的那一次删除时，填写原删除回执中的 trashId",false)
    )

    val plan = ToolSpec("submit_plan", "提交主管的结构化计划表单，宿主校验后调度。节点须遵守用户指定的资料与工具范围。", listOf(
        ToolParam("nodes", "1 至 6 项工作", jsonType = JsonType.Array, items = JsonType.Object, fields = listOf(
            ToolParam("title", "工作名称"),
            ToolParam("task", "Staff 要交付的结果"),
            ToolParam("actor", "执行角色。修改本工作区读写设置的节点选择 chief，后续执行节点可选择 staff。省略时单节点由 Chief 执行，多节点由 Staff 执行。", false, choices = listOf("chief","staff")),
            ToolParam("deps", "依赖哪些先前工作？填本计划中对应的序号，从 1 开始；无依赖时省略", required = false, jsonType = JsonType.Array, items = JsonType.Integer),
            ToolParam("deliverables","逐项列出用户要收到的成果和卡片变更；纯文本调查用 text",jsonType=JsonType.Array,items=JsonType.Object,fields=deliveryFields)
        ))
    ))
    val report = ToolSpec("submit_report", "提交主管的结构化汇报表单，按已有证据向 Assistant 说明结果和缺口。", listOf(
        ToolParam("report", "对照用户原始需求和宿主的交付核对结果，说明结论、依据和缺口"),
        ToolParam("omissions", "原计划漏列的用户要求；指定负责的已有节点，宿主将追加并重新验收", false,
            jsonType=JsonType.Array,items=JsonType.Object,fields=listOf(ToolParam("node","负责节点")) + deliveryFields),
        ToolParam("summary", "供通知使用的一两句摘要", required = false),
        ToolParam("question", "仅当用户的答案会改变下一步且已有资料不足时填写。点明对象和实际影响，一次问一件事。与 reviewSubject 择一", required = false),
        ToolParam("reviewSubject", "等待验收时填写已交付成果的短名称", required = false)
    ))
    val supervise = ToolSpec("supervise_node", "根据本节点的实际工具回执与交付缺口决定继续、调整、暂停或停止；次数不是停止理由。", listOf(
        ToolParam("action", "continue 继续当前方法；adjust 按 guidance 调整；pause 暂停等待；stop 停止本工单", choices = listOf("continue", "adjust", "pause", "stop")),
        ToolParam("reason", "依据实际回执说明决定"),
        ToolParam("guidance", "继续或调整时给执行节点的指导；adjust 必填，不扩大现有授权", false),
        ToolParam("question", "pause 时确需用户回答的问题", false)
    ))
    private val read = ToolSpec("read_material", "读取本次提供的资料，续读使用 nextOffset", listOf(
        ToolParam("ref", "当前资料引用"),
        ToolParam("offset", "字符起点，默认从头读取", required = false, jsonType = JsonType.Integer),
        ToolParam("notes", "后续仍需使用的证据或页码", required = false)
    ))

    class BusinessTurn(
        val catalog: HarnessTools,
        val checkAccess: () -> Unit = {},
        val observer: HarnessHooks = object : HarnessHooks {}
    ) : AutoCloseable {
        val lifetime = ToolLifetime.Run()
        override fun close() = lifetime.close()
    }

    fun request(gateway: ChatGateway, base: ChatRequest, output: ToolSpec, canRead: Boolean,
                business: BusinessTurn? = null, management: ToolRegistry? = null,
                materials: TicketContext.Reading? = null,
                correctionLimit: Int = 0, retryPolicy: HarnessRetryPolicy? = null,
                validateSubmission: (JSONObject) -> Unit = {}): String {
        val borrowed = business?.lifetime ?: base.toolLifetime as? ToolLifetime.Run
        if (borrowed != null) return requestBound(gateway, base.copy(toolLifetime = borrowed), output, canRead,
            business, management, materials, correctionLimit, retryPolicy, validateSubmission)
        return ToolLifetime.Run().use { run ->
            requestBound(gateway, base.copy(toolLifetime = run), output, canRead, business, management, materials,
                correctionLimit, retryPolicy, validateSubmission)
        }
    }

    /** Chief owns business operations; ModelLoop owns every inference, receipt and correction. */
    private fun requestBound(gateway: ChatGateway, base: ChatRequest, output: ToolSpec, canRead: Boolean,
                             business: BusinessTurn?, management: ToolRegistry?, materials: TicketContext.Reading?, correctionLimit: Int,
                             retryPolicy: HarnessRetryPolicy?, validateSubmission: (JSONObject) -> Unit): String {
        var allowReads = canRead
        val tools = business?.catalog
        val businessSpecs = tools?.declarations().orEmpty()
        val businessNames = businessSpecs.mapTo(linkedSetOf()) { it.name }
        val orchestration = listOf(output, read) + management?.specs().orEmpty()
        val names = (businessSpecs + orchestration).map { it.name }
        if (names.toSet().size != names.size) throw ModelFailure(ModelFailureKind.INVALID_INPUT, "主管编排与工具目录中存在重复的工具名")
        var batch = emptyList<ToolCall>()
        var queryBatch = false
        var readBatch = false
        var submitted: HarnessToolResult? = null
        fun receipt(status: String, message: String) = JSONObject().put("status", status).put("message", message).toString()
        val port = object : HarnessTools {
            override fun declarations() = listOf(output) +
                (if (allowReads && materials?.canRead == true) listOf(read) else emptyList()) +
                businessSpecs + management?.specs().orEmpty()
            override fun presentation(call: ToolCall) = if (tools != null && call.name in businessNames) tools.presentation(call) else ToolPresentation(call.name)
            override fun prepare(calls: List<ToolCall>) {
                tools?.prepare(calls.filter { it.name in businessNames })
                batch = calls
                queryBatch = calls.any {
                    it.name in businessNames || (management != null && it.name in management)
                }
                readBatch = calls.any { it.name == read.name }
                submitted = null
                if (!queryBatch && readBatch) materials?.beginBatch()
            }
            override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
                if (tools != null && call.name in businessNames) return tools.execute(call, executionId, requestId)
                if (management != null && call.name in management) {
                    val result = management.executeWithOutcome(call.name, call.arguments, call.id, executionId,
                        parentDiagnostic = base.diagnostic, modelRequestId = requestId)
                    return HarnessToolResult(result.text,
                        result.status == com.mindtravel.reduction.runtime.loading.tool.ToolExecution.Status.SUCCEEDED, result.errorCode)
                }
                if (queryBatch || (readBatch && call.name == output.name))
                    return HarnessToolResult(receipt("deferred",
                        "本次调用尚未执行。请先核对本批次实际返回的查询或资料结果，再重新提交所需的读取或本阶段表单。"),
                        false, "deferred")
                if (call.name == read.name) {
                    val args = JSONObject(call.arguments).apply {
                        put("_read", getString("ref"))
                        if (!has("offset")) put("offset", 0)
                    }
                    val result = checkNotNull(materials).read(args)
                    return HarnessToolResult(result.toString(), result.getString("status") == "ok",
                        result.optJSONObject("readError")?.optString("code"))
                }
                check(call.name == output.name)
                submitted?.let { return it }
                val result = try {
                    val value = submission(batch, output, validateSubmission)
                    HarnessToolResult(receipt("accepted", "本阶段表单已通过校验"), true, completion = value)
                } catch (e: ChiefSubmissionException) {
                    HarnessToolResult(receipt("error", e.message.orEmpty()), false, "submission_rejected", correction = e)
                }
                submitted = result
                return result
            }
        }
        val observer = business?.observer ?: object : HarnessHooks {}
        val hooks = object : HarnessHooks by observer {
            override fun beforeModelRequest() { business?.checkAccess?.invoke(); observer.beforeModelRequest() }
            override fun beforeToolExecution(): Boolean {
                business?.checkAccess?.invoke()
                return observer.beforeToolExecution()
            }
            override fun source(index: Int, message: ChatMessage, kind: String, id: String, callId: String?): JSONObject =
                observer.source(index, message, kind, id, callId) ?: DiagnosticMaterials.source(index, message, kind, id)
                    .apply { callId?.let { put("modelCallId", it) } }
        }
        val maxCorrections = correctionLimit
        val policy = object : HarnessPolicy {
            override val correctionLimit = maxCorrections
            override val propagateFailures = true
            override fun correction(failure: Exception): String? {
                if (failure !is ChiefSubmissionException && (failure !is ModelFailure ||
                        failure.kind !in setOf(ModelFailureKind.INVALID_OUTPUT, ModelFailureKind.MISSING_REQUIRED_TOOL))) return null
                val missing = failure is ModelFailure && failure.kind == ModelFailureKind.MISSING_REQUIRED_TOOL
                val readHint = if (allowReads && !missing && materials?.canRead == true)
                    "确需补充资料时可先调用 read_material。" else "使用当前提供的资料。"
                val instruction = if (management != null)
                    readHint + "需要查看或管理当前授权范围内的任务与待答时，先调用 task_list/task_read，再用 task_manage/task_operation 依据宿主回执继续。"
                else readHint
                return JSONObject().put("submissionError", failure.message).put("requestedCorrection",
                    instruction + "请调用 " + output.name + " 填写主管本阶段的表单，并保留用户对工作节点的工具限制。证据不足之处应在表单中说明。")
                    .toString()
            }
            override fun onCorrection(failure: Exception) {
                if (failure is ModelFailure && failure.kind == ModelFailureKind.MISSING_REQUIRED_TOOL) allowReads = false
            }
        }
        val bound = base.copy(tools = port.declarations(), requireTool = true)
        val lifetime = checkNotNull(bound.toolLifetime as? ToolLifetime.Run)
        return try {
            ModelLoop(lifetime.session(gateway, bound), port, hooks, policy = policy, retry = retryPolicy)
                .run(bound.toModelInput()) ?: throw MissingChiefSubmission()
        } catch (e: ModelFailure) {
            if (e.kind == ModelFailureKind.MISSING_REQUIRED_TOOL) throw MissingChiefSubmission()
            if (e.kind == ModelFailureKind.INVALID_OUTPUT) throw ChiefSubmissionException(e.message ?: "主管提交的工具调用不完整", e)
            throw e
        }
    }

    private fun submission(batch: List<ToolCall>, output: ToolSpec, validateSubmission: (JSONObject) -> Unit): String {
        val submissions = batch.map { call ->
            check(call.name == output.name)
            try { decode(output, call) }
            catch (e: Exception) { throw ChiefSubmissionException("主管的 " + output.name + " 参数无效：" + (e.message ?: "格式错误").take(120), e) }
        }
        if (submissions.drop(1).any { !sameSubmission(output, submissions.first(), it) })
            throw ChiefSubmissionException("主管在同一轮提交了多份不同的结果，需要合并为一份")
        val submission = submissions.first()
        try { validateSubmission(submission) }
        catch (e: com.mindtravel.reduction.runtime.loading.tool.ToolProblem) {
            if (e.code != "permission") throw e
            throw ChiefSubmissionException(e.message ?: "计划中的交付动作超出工作区权限", e)
        }
        catch (e: IllegalArgumentException) { throw ChiefSubmissionException(e.message ?: "交付计划未覆盖原工单要求", e) }
        return submission.toString()
    }
    /** A Chief report may append requirements to an existing node; preserve the accepted work and its history. */
    fun withOmissions(nodes: JSONArray, omissions: JSONArray, authorize: (JSONObject) -> Unit): JSONArray {
        val revised = JSONArray(nodes.toString())
        val owners = revised.objects().associateBy { it.getString("id") }
        for (entry in omissions.objects()) {
            require(entry.keySet().all { key -> key == "node" || deliveryFields.any { it.name == key } }) { "补充交付项含未知字段" }
            val owner = requireNotNull(owners[entry.getString("node")]) { "补充交付项的节点不存在" }
            val added = JSONObject(entry.toString()).apply { remove("node") }
            val rows = owner.getJSONArray("deliverables")
            require(rows.objects().none { old -> listOf("kind","subject","action","to","trashId").all { old.optString(it) == added.optString(it) } }) {
                "该交付项已列入计划"
            }
            authorize(added)
            rows.put(added)
            StaffDeliveries.requirements(owner)
            owner.put("status","partial").remove("fileRepairUsed")
        }
        return revised
    }

    private fun sameSubmission(spec: ToolSpec, first: JSONObject, other: JSONObject): Boolean {
        if (first.similar(other)) return true
        if (spec != report) return false
        // Reporting applies display defaults and separately schedules any omitted deliverables.
        val firstOmissions = first.optJSONArray("omissions") ?: org.json.JSONArray()
        val otherOmissions = other.optJSONArray("omissions") ?: org.json.JSONArray()
        return firstOmissions.similar(otherOmissions) &&
            ChiefDelivery.parse(first.toString()) == ChiefDelivery.parse(other.toString())
    }

    private fun decode(spec: ToolSpec, call: ToolCall): JSONObject {
        val args = JSONObject(call.arguments)
        require(args.keySet().all { key -> spec.parameters.any { it.name == key } } &&
            spec.parameters.filter { it.required }.all { args.has(it.name) }) { "主管交付字段无效" }
        when (spec) {
            plan -> {
                val nodes = args.getJSONArray("nodes").objects()
                require(nodes.size in 1..6)
                nodes.forEachIndexed { index, node ->
                    require(node.keySet().all { it in setOf("title","task","actor","deps","deliverables") })
                    require(!node.has("actor") || node.get("actor") in setOf("chief","staff")) { "执行角色必须为 chief 或 staff" }
                    val dependencies = if (node.has("deps")) node.getJSONArray("deps") else org.json.JSONArray()
                    val ids = (0 until dependencies.length()).map { position ->
                        val ordinal = dependencies.get(position)
                        require(ordinal is Int && ordinal in 1..index) { "依赖须指向计划中较早的工作" }
                        "n" + ordinal
                    }
                    require(ids.distinct().size == ids.size)
                    node.put("id","n" + (index + 1)).put("deps",org.json.JSONArray(ids))
                    for (item in node.getJSONArray("deliverables").objects())
                        require(item.keySet().all { key -> deliveryFields.any { it.name == key } } && item.has("kind") && item.has("subject"))
                    StaffDeliveries.requirements(node)
                }
            }
            read -> {
                val ref = args.getString("ref")
                val offset = args.opt("offset") ?: 0
                require(offset is Int && offset >= 0)
                return JSONObject().put("_read", ref).put("offset", offset).apply {
                    if (args.has("notes")) put("notes", args.getString("notes"))
                }
            }
            supervise -> {
                require(args.getString("action") in setOf("continue", "adjust", "pause", "stop"))
                require(args.getString("reason").isNotBlank())
                require(!args.has("guidance") || args.get("guidance") is String)
                require(!args.has("question") || args.get("question") is String)
                require(args.getString("action") == "pause" || args.optString("question").isBlank())
                require(args.getString("action") != "adjust" || args.optString("guidance").isNotBlank()) {
                    "调整执行时须给出明确指导"
                }
            }
            report -> {
                require(args.keySet().all { if (it == "omissions") args.opt(it) is org.json.JSONArray else args.opt(it) is String } && args.getString("report").isNotBlank())
                require(args.optString("question").isBlank() || args.optString("reviewSubject").isBlank())
            }
        }
        return args
    }
}
