package com.mindtravel.reduction.plugin.harness.legacy.node.engine

import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ToolCall
import java.util.UUID
import org.json.JSONObject

/** A package can request only tool calls in the current node's audited registry. */
class PackagedNodeHarness(
    private val packages: CapabilityPackages,
    private val binding: CapabilityPackages.Entry,
    private val diagnostic: com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan? = null
) {
    private var previous: String? = null
    private var completed = false

    fun run(request: JSONObject, tools: HarnessTools, checkActive: () -> Unit, runModel: (JSONObject) -> StaffResult): StaffResult {
        val observed=packages.observeInvocation(binding, request.toString(), diagnostic, "harness_invocation")
        return try { execute(request,tools,checkActive,runModel).also { observed.runtimeReturned(it.text,it.stopReason.takeIf { reason -> reason in setOf("returned","failed","cancelled") } ?: "returned") } }
        catch(failure:Throwable) { observed.runtimeFailed(failure); throw failure }
    }
    private fun execute(request: JSONObject, tools: HarnessTools, checkActive: () -> Unit, runModel: (JSONObject) -> StaffResult): StaffResult {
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
                val callId = UUID.randomUUID().toString()
                val result = tools.execute(ToolCall(callId, tool, args.toString()), callId, "package-" + callId)
                verify()
                if (!result.succeeded) return StaffResult("", "failed", result.text.take(500))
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
