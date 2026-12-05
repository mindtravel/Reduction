package com.mindtravel.reduction.plugin.standard.cards.tools.workspace

import com.mindtravel.reduction.plugin.standard.cards.tools.CardTool
import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog
import com.mindtravel.reduction.runtime.api.prompt.PromptCatalog
import com.mindtravel.reduction.runtime.tool.ToolContext
import com.mindtravel.reduction.runtime.tool.ToolProvider
import org.json.JSONObject

class ManagedCardToolProvider(
    private val catalog: WorkspaceToolCatalog,
    tool: () -> CardTool,
    policy: WorkspaceCardPolicy,
    private val operationId: (JSONObject) -> String,
    private val delivery: (String, CardSnapshot?) -> Unit,
    private val reconcile: (String, String?) -> Unit,
    private val requireAttempt: () -> Unit,
    prompts: PromptCatalog,
    handover: ((String, String) -> JSONObject)? = null
) : ToolProvider {
    private val edit by lazy(tool)
    val plan = ManagedCardOperations({ edit.cards }, policy, prompts, handover)
    override fun tools(context: ToolContext): List<ChatTool> {
        plan.register(catalog, { edit }, operationId, delivery, reconcile, requireAttempt)
        return listOf(catalog.tools.single { it.spec.name == "card" })
    }
}
