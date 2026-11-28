package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import com.mindtravel.reduction.model.chat.*
import com.mindtravel.reduction.harness.loop.ModelResponseCollector
import org.json.JSONArray
import org.json.JSONObject

/** One structured reply to the current stage. Only the host schedules work or reads a resource. */
internal open class ChiefSubmissionException(message: String, cause: Throwable? = null) : IllegalArgumentException(message, cause)
private class MissingChiefSubmission : ChiefSubmissionException("主管回复中缺少本阶段的提交")

internal object ChiefResponseTools {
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
    private val read = ToolSpec("read_material", "读取本次提供的资料，续读使用 nextOffset", listOf(
        ToolParam("ref", "当前资料引用"),
        ToolParam("offset", "字符起点，默认从头读取", required = false, jsonType = JsonType.Integer),
        ToolParam("notes", "后续仍需使用的证据或页码", required = false)
    ))

    fun withCorrection(page: JSONObject, output: ToolSpec, canRead: Boolean, claimCorrection: () -> Boolean = { true },
                       submit: (JSONObject, Boolean) -> String): String {
        try {
            return submit(page, canRead)
        } catch (e: ChiefSubmissionException) {
            if (!claimCorrection()) throw e
            val allowRead = canRead && e !is MissingChiefSubmission
            val instruction = if (allowRead) "确需补充资料时可先调用 read_material。" else "使用当前提供的资料。"
            val correction = JSONObject(page.toString()).put("submissionError", e.message).put("requestedCorrection",
                "${instruction}请调用 ${output.name} 填写主管本阶段的表单，并保留用户对工作节点的工具限制。证据不足之处应在表单中说明。")
            if (!allowRead) correction.put("remainingReads", 0)
            return submit(correction, allowRead)
        }
    }

    class CardReads(val registry: ToolRegistry, val budget: ToolRoundBudget = ToolRoundBudget(), val checkAccess: () -> Unit = {}) : AutoCloseable {
        val messages = mutableListOf<ChatMessage>()
        val diagnosticSources = JSONArray()
        val lifetime = ToolLifetime.Run()
        override fun close() = lifetime.close()
    }

    fun request(gateway: ChatGateway, base: ChatRequest, output: ToolSpec, canRead: Boolean,
                cardReads: CardReads? = null, validateSubmission: (JSONObject) -> Unit = {}): String {
        val borrowed = cardReads?.lifetime ?: base.toolLifetime as? ToolLifetime.Run
        if (borrowed != null) return requestBound(gateway, base.copy(toolLifetime = borrowed), output, canRead, cardReads, validateSubmission)
        return ToolLifetime.Run().use { run -> requestBound(gateway, base.copy(toolLifetime = run), output, canRead, cardReads, validateSubmission) }
    }

    private fun requestBound(gateway: ChatGateway, base: ChatRequest, output: ToolSpec, canRead: Boolean,
                cardReads: CardReads?, validateSubmission: (JSONObject) -> Unit): String {
        while (true) {
            base.cancellation.ensureActive()
            cardReads?.checkAccess?.invoke()
            val queries = if (cardReads != null && cardReads.budget.remaining > 0) cardReads.registry.specs() else emptyList()
            val tools = (if (canRead) listOf(output, read) else listOf(output)) + queries
            val requestId = java.util.UUID.randomUUID().toString()
            val sources = JSONArray(base.diagnosticSources.toString())
            cardReads?.let { reads ->
                for (i in 0 until reads.diagnosticSources.length()) {
                    val source = JSONObject(reads.diagnosticSources.getJSONObject(i).toString())
                    sources.put(source.put("messageIndex", base.messages.size + source.getInt("messageIndex")))
                }
            }
            val batch = collect(gateway, base.copy(messages = base.messages + cardReads?.messages.orEmpty(),
                diagnosticRequestId = requestId, diagnosticSources = sources), tools)
            if (cardReads != null && batch.any { it.name in cardReads.registry }) {
                if (cardReads.budget.remaining == 0) throw ChiefSubmissionException("本阶段卡片查询次数已用完，请根据已取得的结果提交")
                if (!batch.all { call -> tools.any { it.name == call.name } }) throw ChiefSubmissionException("主管调用了当前阶段未开放的工具")
                if (!cardReads.budget.trySpendRound()) throw ChiefSubmissionException("本阶段卡片查询次数已用完，请根据已取得的结果提交")
                val replySources = mutableListOf<Pair<String, String>>()
                val replies = batch.map { call ->
                    val executionId = java.util.UUID.randomUUID().toString()
                    val executed = call.name in cardReads.registry
                    val result = if (executed) cardReads.registry.executeWithOutcome(call.name, call.arguments, call.id, executionId,
                        parentDiagnostic = base.diagnostic, modelRequestId = requestId).text
                        else "查询结果已返回，请根据这些结果重新提交本阶段表单或材料读取请求。"
                    replySources += if (executed) "tool_result" to executionId else "chief_query_redirect" to (requestId + "/" + call.id)
                    ChatMessage(Role.TOOL, result, toolCallId = call.id)
                }
                cardReads.messages += ChatMessage(Role.ASSISTANT, toolCalls = batch)
                cardReads.diagnosticSources.put(DiagnosticMaterials.source(cardReads.messages.lastIndex, cardReads.messages.last(),
                    "model_response", requestId))
                replies.forEachIndexed { index, reply ->
                    cardReads.messages += reply
                    val (kind, id) = replySources[index]
                    cardReads.diagnosticSources.put(DiagnosticMaterials.source(cardReads.messages.lastIndex, reply, kind, id))
                }
                continue
            }
            return submission(batch, tools, output, validateSubmission)
        }
    }

    private fun collect(gateway: ChatGateway, base: ChatRequest, tools: List<ToolSpec>): List<ToolCall> {
        val bound = base.copy(tools = tools, requireTool = true)
        val lifetime = checkNotNull(bound.toolLifetime as? ToolLifetime.Run)
        val input = ModelInput(bound.messages, tools, bound.temperature, ToolRequirement.REQUIRED,
            bound.cancellation, bound.diagnostic, bound.diagnosticSources, bound.diagnosticRequestId)
        val batch = try { ModelResponseCollector.collect(lifetime.session(gateway, bound), input).calls } catch(e: ModelFailure) {
            if (e.kind == ModelFailureKind.MISSING_REQUIRED_TOOL) throw MissingChiefSubmission()
            if (e.kind != ModelFailureKind.INVALID_OUTPUT) throw e
            throw ChiefSubmissionException(e.message ?: "主管提交的工具调用不完整")
        }
        if (batch.isEmpty()) throw MissingChiefSubmission()
        return batch
    }

    private fun submission(batch: List<ToolCall>, tools: List<ToolSpec>, output: ToolSpec,
                           validateSubmission: (JSONObject) -> Unit): String {
        val decoded = batch.map { call ->
            val spec = tools.singleOrNull { it.name == call.name } ?: throw ChiefSubmissionException("主管调用了当前阶段未开放的工具")
            try { spec to decode(spec, call) }
            catch (e: Exception) { throw ChiefSubmissionException("主管的 " + spec.name + " 参数无效：" + (e.message ?: "格式错误").take(120)) }
        }
        val submissions = decoded.filter { it.first == output }.map { it.second }
        if (submissions.isNotEmpty()) {
            if (submissions.drop(1).any { !sameSubmission(output, submissions.first(), it) })
                throw ChiefSubmissionException("主管在同一轮提交了多份不同的结果，需要合并为一份")
            val submission = submissions.first()
            try { validateSubmission(submission) }
            catch (e: com.mindtravel.reduction.core.tool.ToolProblem) {
                if (e.code != "permission") throw e
                throw ChiefSubmissionException(e.message ?: "计划中的交付动作超出工作区权限", e)
            }
            catch (e: IllegalArgumentException) { throw ChiefSubmissionException(e.message ?: "交付计划未覆盖原工单要求") }
            return submission.toString()
        }
        val reads = decoded.map { it.second }.distinctBy { it.toString() }
        return if (reads.size == 1) reads.single().toString() else JSONObject().put("_reads",org.json.JSONArray(reads)).toString()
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
            report -> {
                require(args.keySet().all { if (it == "omissions") args.opt(it) is org.json.JSONArray else args.opt(it) is String } && args.getString("report").isNotBlank())
                require(args.optString("question").isBlank() || args.optString("reviewSubject").isBlank())
            }
        }
        return args
    }
}
