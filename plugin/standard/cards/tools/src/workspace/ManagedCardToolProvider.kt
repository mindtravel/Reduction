package com.mindtravel.reduction.card.tools.workspace

import com.mindtravel.reduction.card.tools.CardTool
import com.mindtravel.reduction.core.tool.CardSnapshot
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.core.tool.WorkspaceToolCatalog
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
    private val requireAttempt: () -> Unit
) : ToolProvider {
    private val edit by lazy(tool)
    val plan = ManagedCardOperations({ edit.cards }, policy)
    override fun tools(context: ToolContext): List<ChatTool> {
        plan.register(catalog, { edit }, operationId, delivery, reconcile, requireAttempt)
        return listOf(catalog.tools.single { it.spec.name == "card" })
    }
}
