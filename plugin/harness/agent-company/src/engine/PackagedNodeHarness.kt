package com.mindtravel.reduction.harness.node

import com.mindtravel.reduction.core.settings.CapabilityPackages
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.feature.chat.model.tools.ToolRegistry
import com.mindtravel.reduction.model.chat.ToolRoundBudget
import org.json.JSONObject

/** A package can request only tool calls in the current node's audited registry. */
class PackagedNodeHarness(
    private val packages: CapabilityPackages,
    private val binding: CapabilityPackages.Entry,
    private val budget: ToolRoundBudget,
    private val diagnostic: com.mindtravel.reduction.diagnostics.DiagnosticContext? = null
) {
    private var previous: String? = null
    private var completed = false

    fun run(request: JSONObject, tools: ToolRegistry, checkActive: () -> Unit, runModel: (JSONObject) -> StaffResult): StaffResult {
        val observed=com.mindtravel.reduction.core.settings.PluginDiagnostics.runtime(
            com.mindtravel.reduction.diagnostics.DiagnosticLog.current,binding.id,binding.epoch,request.toString(),parent=diagnostic,scope="harness_invocation")
        return try { execute(request,tools,checkActive,runModel).also { observed.runtimeReturned(it.text,it.stopReason.takeIf { reason -> reason in setOf("returned","failed","cancelled") } ?: "returned") } }
        catch(failure:Throwable) { observed.runtimeFailed(failure); throw failure }
    }
    private fun execute(request: JSONObject, tools: ToolRegistry, checkActive: () -> Unit, runModel: (JSONObject) -> StaffResult): StaffResult {
        fun verify() {
            checkActive()
            check(packages.isCurrent(binding)) { "节点的 Harness 已停用或更新" }
        }
        verify()
        val provider = binding.provider
        if (!completed) {
            val steps = provider.getJSONArray("steps")
            for (i in 0 until steps.length()) {
                verify()
                val step = steps.getJSONObject(i)
                val args = JSONObject(step.getJSONObject("arguments").toString())
                for (key in args.keys().asSequence().toList()) {
                    val ref = args.optJSONObject(key) ?: continue
                    if (ref.length() == 1 && ref.has("input")) {
                        val field = ref.getString("input")
                        require(field in setOf("assignment","role","deliverables","upstream","lastTool")) { "未知节点输入" }
                        args.put(key, if (field == "lastTool") checkNotNull(previous) else request.get(field))
                    }
                }
                val tool = step.getString("tool")
                if (!budget.trySpendRound()) {
                    return StaffResult("", "round_limit", "工具调用已达上限 ${budget.limit} 轮，Harness 第 ${i + 1} 步尚未执行")
                }
                val result = tools.executeWithOutcome(tool, args.toString())
                verify()
                if (result.status != ToolExecution.Status.SUCCEEDED) return StaffResult("", "failed", result.text.take(500))
                previous = result.text.take(64000)
            }
            completed = true
        }
        val result = when (provider.getString("result")) {
            "model" -> runModel(JSONObject(request.toString()).apply { previous?.let { put("harnessToolResult",it) } })
            "assignment" -> StaffResult(request.getString("assignment").take(64000))
            else -> StaffResult(checkNotNull(previous))
        }
        verify()
        return result
    }
}
