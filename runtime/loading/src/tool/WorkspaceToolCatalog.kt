package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

/** One ticket's guarded tool handles. Lookups and retained handles share the same authorization. */
interface WorkspaceToolCatalog : CompanyToolCatalog, WorkspaceCardCatalog, WorkspaceToolAuthority {
    fun register(tool: ChatTool, origin: String = "builtin",
                 effect: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.UNKNOWN },
                 enabled: () -> Boolean = { true })
    fun register(spec: ToolSpec, origin: String, enabled: () -> Boolean,
                 effect: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.UNKNOWN },
                 call: (JSONObject) -> String)
    val tools: List<ChatTool>
    fun invokeWithOutcome(name: String, arguments: JSONObject): ToolExecution
}

interface WorkspaceToolAuthority {
    fun requireEnabled(name: String)
    fun authorize(name: String, arguments: JSONObject)
    fun effect(name: String, arguments: JSONObject): WorkspaceToolEffect
    fun origins(): JSONObject
}
