package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardLibrary
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.workflow.workspaceNameProblem
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.lifecycle.loop.ToolPresentation
import org.json.JSONArray
import org.json.JSONObject

/**
 * Adds the host-owned accept fields to the master's dispatch tools. The engine schema is
 * frozen, so the shelf declares the fields, takes them off the call before the engine sees it,
 * and stores accepted values in host sidecars. A bad value refuses that one decision before
 * any ticket exists. The executor is one of them: named only when the person said who should do
 * the work, and fixed with the ticket when it is created.
 */
internal class TicketDispatchShelf(
    private val wrapped: HarnessTools,
    private val cardLibrary: WorkspaceCardLibrary,
    /** The person's workspace names and writable flags, read fresh on every call. */
    private val authorized: () -> List<Pair<String, Boolean>>,
    /** The executors a ticket can be given, by id, read fresh on every call. */
    private val executors: () -> List<String>,
    private val stored: (String, String) -> List<String>?,
    private val save: (String, String, List<String>) -> Unit,
    /** Records an accept's lists by trigger before the engine creates and starts the ticket. */
    private val stage: (String, String, List<String>) -> Unit = { _, _, _ -> },
    private val change: (String, String, Any) -> Unit = { _, _, _ -> },
) : HarnessTools by wrapped {
    override fun declarations(): List<ToolSpec> = wrapped.declarations().map { spec ->
        when (spec.name) {
            ROUTE -> addField(spec, decisions = true)
            NOTE -> addField(spec, decisions = false)
            else -> spec
        }
    }

    override fun prepare(calls: List<ToolCall>) = wrapped.prepare(calls.map(::strip))

    override fun presentation(call: ToolCall): ToolPresentation = wrapped.presentation(strip(call))

    override fun execute(call: ToolCall, executionId: String, requestId: String): HarnessToolResult =
        when (call.name) {
            ROUTE -> route(call, executionId, requestId)
            NOTE -> note(call, executionId, requestId)
            else -> wrapped.execute(call, executionId, requestId)
        }

    private fun route(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        val arguments = runCatching { JSONObject(call.arguments) }.getOrNull()
            ?: return wrapped.execute(call, executionId, requestId)
        val original = arguments.optJSONArray("decisions")
            ?: return wrapped.execute(call, executionId, requestId)
        val delegated = JSONArray()
        val requested = linkedMapOf<String, List<String>>()
        val requestedDeliverables = linkedMapOf<String, List<String>>()
        val refused = linkedMapOf<String, JSONObject>()
        for (index in 0 until original.length()) {
            val decision = JSONObject(original.getJSONObject(index).toString())
            val trigger = decision.optString("trigger_id")
            val accept = decision.optString("kind") == "accept"
            if (accept) {
                val workspaces = runCatching { names(decision.opt("workspaces"), "workspaces") }
                val deliverables = runCatching { names(decision.opt("deliverables"), "deliverables") }
                val executor = (decision.opt("executor") as? String)?.takeIf(String::isNotBlank)
                val problem = workspaces.exceptionOrNull()?.let { it.message ?: "工作区列表无效" }
                    ?: deliverables.exceptionOrNull()?.let { it.message ?: "成品种类列表无效" }
                    ?: validate(workspaces.getOrDefault(emptyList()))
                    ?: deliverableProblem(deliverables.getOrDefault(emptyList()))
                    ?: executor?.takeIf { it !in executors() }?.let { "没有这个执行者：$it" }
                if (problem != null) {
                    refused[trigger] = refusal(trigger, problem)
                    continue
                }
                requested[trigger] = workspaces.getOrDefault(emptyList())
                requestedDeliverables[trigger] = deliverables.getOrDefault(emptyList())
                stage(trigger, "workspaces", requested.getValue(trigger))
                stage(trigger, "deliverables", requestedDeliverables.getValue(trigger))
                if (executor != null) stage(trigger, "executor", listOf(executor))
            }
            delegated.put(engineDecision(decision))
        }
        val raw = if (delegated.length() == 0) null
            else wrapped.execute(call.copy(arguments = arguments.put("decisions", delegated).toString()),
                executionId, requestId)
        val output = raw?.let { runCatching { JSONObject(it.text) }.getOrNull() }
        if (raw != null && output == null) return raw
        val results = output?.optJSONArray("results") ?: JSONArray()
        val byTrigger = linkedMapOf<String, JSONObject>()
        for (index in 0 until results.length()) {
            val result = results.getJSONObject(index)
            byTrigger[result.optString("trigger_id")] = result
        }
        val merged = JSONArray()
        for (index in 0 until original.length()) {
            val trigger = original.getJSONObject(index).optString("trigger_id")
            val refusal = refused[trigger]
            if (refusal != null) {
                merged.put(refusal)
                continue
            }
            val result = byTrigger.remove(trigger)
            if (result == null) continue
            if (result.optString("kind") == "accept") {
                result.optJSONObject("ticket")?.optString("ticket_id")?.takeIf(String::isNotEmpty)?.let { ticketId ->
                    save(ticketId, "workspaces", requested[trigger] ?: emptyList())
                    save(ticketId, "deliverables", requestedDeliverables[trigger] ?: emptyList())
                }
            }
            merged.put(result)
        }
        for (result in byTrigger.values) merged.put(result)
        val body = (output ?: JSONObject()).put("results", merged)
        if (merged.length() > 0 && (0 until merged.length()).all { merged.getJSONObject(it).has("refused") })
            return HarnessToolResult(body.toString(), false, "route_refused")
        return raw?.copy(text = body.toString()) ?: HarnessToolResult(body.toString(), true)
    }

    private fun note(call: ToolCall, executionId: String, requestId: String): HarnessToolResult {
        val arguments = runCatching { JSONObject(call.arguments) }.getOrNull()
            ?: return wrapped.execute(call, executionId, requestId)
        val hasWorkspaces = arguments.has("add_workspaces") && !arguments.isNull("add_workspaces")
        val hasDeliverables = arguments.has("deliverables") && !arguments.isNull("deliverables")
        if (!hasWorkspaces && !hasDeliverables)
            return wrapped.execute(call, executionId, requestId)
        val names = if (hasWorkspaces) runCatching { names(arguments.opt("add_workspaces"), "add_workspaces") }.getOrElse { error ->
            return failed(error.message ?: "工作区列表无效")
        } else emptyList()
        val deliverables = if (hasDeliverables) runCatching { names(arguments.opt("deliverables"), "deliverables") }.getOrElse { error ->
            return failed(error.message ?: "成品种类列表无效")
        } else emptyList()
        validate(names)?.let { return failed(it) }
        deliverableProblem(deliverables)?.let { return failed(it) }
        val ticketId = arguments.optString("ticket_id")
        if (ticketId.isBlank()) return failed("缺少任务编号")
        val before = stored(ticketId, "workspaces") ?: emptyList()
        val duplicate = names.firstOrNull { name -> before.any { it.equals(name, ignoreCase = true) } }
        if (duplicate != null) return failed("任务已经有工作区：$duplicate")
        val result = wrapped.execute(call.copy(arguments = arguments.also {
            it.remove("add_workspaces"); it.remove("deliverables")
        }.toString()), executionId, requestId)
        if (result.succeeded) {
            if (hasWorkspaces) {
                val next = before + names
                save(ticketId, "workspaces", next)
                change(ticketId, "workspaces", JSONArray(next))
            }
            if (hasDeliverables) {
                save(ticketId, "deliverables", deliverables)
                change(ticketId, "deliverables", JSONArray(deliverables))
            }
        }
        return result
    }

    private fun failed(reason: String) =
        HarnessToolResult(JSONObject().put("error", reason).toString(), false, "invalid_arguments")

    private fun refusal(trigger: String, reason: String) =
        JSONObject().put("trigger_id", trigger).put("kind", "accept").put("refused", reason)

    /** The engine appends the stable ticket id. */
    private fun engineDecision(item: JSONObject): JSONObject {
        item.remove("workspaces")
        item.remove("deliverables")
        item.remove("executor")
        if (item.optString("kind") == "accept") item.put("worktree_name", "ticket")
        return item
    }

    private fun strip(call: ToolCall): ToolCall {
        if (call.name != ROUTE && call.name != NOTE) return call
        val arguments = runCatching { JSONObject(call.arguments) }.getOrNull() ?: return call
        val decisions = arguments.optJSONArray("decisions")
        if (decisions != null) for (index in 0 until decisions.length())
            engineDecision(decisions.getJSONObject(index))
        arguments.remove("add_workspaces")
        arguments.remove("deliverables")
        return call.copy(arguments = arguments.toString())
    }

    private fun addField(spec: ToolSpec, decisions: Boolean): ToolSpec {
        val declaration = spec.toJson()
        val function = declaration.getJSONObject("function")
        val parameters = function.getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        if (decisions) {
            val item = properties.getJSONObject("decisions").getJSONObject("items")
            item.getJSONObject("properties").remove("worktree_name")
            item.getJSONObject("properties").put("workspaces", JSONObject().put("type", "array")
                .put("description", "accept：这个任务涉及的工作区名，从本轮列出的工作区里选，第一个是主工作区；省略或空数组表示与文件夹无关。")
                .put("items", JSONObject().put("type", "string")))
            item.getJSONObject("properties").put("deliverables", JSONObject().put("type", "array")
                .put("description", "accept：可选，声明这次要交的成品种类：paper 是中英逐页对照卡，slides 是卡内可播放编辑的演示。省略时不额外要求格式。")
                .put("items", JSONObject().put("type", "string").put("enum", JSONArray(cardLibrary.deliverableKinds))))
            val choices = executors()
            if (choices.isNotEmpty()) item.getJSONObject("properties").put("executor", JSONObject().put("type", "string")
                .put("description", "accept：用户点名谁来做时填 executor，否则不填。")
                .put("enum", JSONArray(choices)))
        } else {
            properties.put("add_workspaces", JSONObject().put("type", "array")
                .put("description", "给这个进行中的任务补上的工作区名，下一条命令生效。")
                .put("items", JSONObject().put("type", "string")))
            properties.put("deliverables", JSONObject().put("type", "array")
                .put("description", "给这个进行中的任务改交付要求：可选成品种类 paper 或 slides；空数组表示不再要求特殊格式。")
                .put("items", JSONObject().put("type", "string").put("enum", JSONArray(cardLibrary.deliverableKinds))))
        }
        return ToolSpec.fromDeclaration(declaration)
    }

    private fun names(value: Any?, field: String): List<String> {
        if (value == null || value === JSONObject.NULL) return emptyList()
        val array = value as? JSONArray ?: throw IllegalArgumentException("$field 必须是字符串数组")
        return (0 until array.length()).map { index ->
            array.opt(index) as? String ?: throw IllegalArgumentException("$field 必须是字符串数组")
        }
    }

    private fun deliverableProblem(kinds: List<String>): String? = cardLibrary.deliverableProblem(kinds)

    /** null when the names may be used, otherwise the reason the dispatch is refused. */
    private fun validate(names: List<String>): String? {
        val folded = mutableSetOf<String>()
        for (name in names) {
            workspaceNameProblem(name)?.let { return it }
            if (!folded.add(name.lowercase())) return "工作区重名：$name"
        }
        val auth = authorized()
        for (name in names) {
            val matches = auth.filter { it.first.equals(name, ignoreCase = true) }
            if (matches.isEmpty()) return "工作区不存在或未授权：$name"
            if (matches.size > 1) return "工作区重名：" + matches.joinToString("、") { it.first }
            if (auth.none { it.first == name }) return "工作区不存在或未授权：$name"
        }
        return null
    }

    private companion object {
        const val ROUTE = "orchestrator_route"
        const val NOTE = "orchestrator_ticket_note"
    }
}
