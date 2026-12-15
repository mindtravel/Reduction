package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

/** One ticket's guarded tool handles. Lookups and retained handles share the same authorization. */
interface WorkspaceToolCatalog : CompanyToolCatalog, WorkspaceCardCatalog, WorkspaceToolAuthority, ToolGroupRegistrar {
    fun register(tool: ChatTool, origin: String = "builtin",
                 effect: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.UNKNOWN },
                 enabled: () -> Boolean = { true })
    fun register(spec: ToolSpec, origin: String, enabled: () -> Boolean,
                 effect: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.UNKNOWN },
                 metadata: CapabilityMetadata = CapabilityMetadata(),
                 call: (JSONObject) -> String)
    val tools: List<ChatTool>
    val toolNames: List<String> get() = tools.map { it.spec.name }
    fun tool(name: String): ChatTool? = tools.firstOrNull { it.spec.name == name }
    fun invokeWithOutcome(name: String, arguments: JSONObject): ToolExecution
}

interface WorkspaceToolAuthority {
    fun requireEnabled(name: String)
    /** One combined check: callers that validate host state supply it so a catalogue can reuse one grant read. */
    fun requireEnabled(name: String, checkActive: () -> Unit) {
        checkActive()
        requireEnabled(name)
    }
    /**
     * Which of [names] may be called now, decided from one reading of the workspace's state.
     * Listing the tools asks this; calling one still goes through [requireEnabled]. Asking per
     * tool reread the binding, the settings and the grant for every tool on every listing.
     */
    fun enabled(names: Collection<String>): Set<String> =
        names.filterTo(linkedSetOf()) { name -> try { requireEnabled(name); true } catch (_: ToolProblem) { false } }
    fun authorize(name: String, arguments: JSONObject)
    fun effect(name: String, arguments: JSONObject): WorkspaceToolEffect
    fun origins(): JSONObject
}
