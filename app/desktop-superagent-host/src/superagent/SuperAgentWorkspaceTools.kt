package com.mindtravel.reduction.plugin.harness.superagent.desktop

import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessTools
import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.tool.ToolCatalog
import com.mindtravel.reduction.runtime.tool.asHarnessTools
import org.json.JSONObject

/** The session checks its catalog before launching a managed background process. */
class SuperAgentWorkspaceTools(private val catalog: ToolCatalog) : HarnessTools by catalog.asHarnessTools() {
    fun authorize(call: ToolCall) = catalog.authorize(call.name, JSONObject(call.arguments))
}
