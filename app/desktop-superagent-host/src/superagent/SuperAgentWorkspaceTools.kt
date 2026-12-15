package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.tool.ToolCatalog
import org.json.JSONObject

/** The session checks its catalog before launching a managed background process. */
class SuperAgentWorkspaceTools(private val catalog: ToolCatalog) : HarnessTools by catalog {
    fun authorize(call: ToolCall) = catalog.authorize(call.name, JSONObject(call.arguments))
    fun effect(call: ToolCall): WorkspaceToolEffect =
        catalog.effect(call.name, runCatching { JSONObject(call.arguments) }.getOrElse { JSONObject() })
}
