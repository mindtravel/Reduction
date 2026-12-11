package com.mindtravel.reduction.runtime.loading.tool

import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

/** The one workspace-catalogue double: no tools, no authorization, and registration is ignored. */
open class TestWorkspaceToolCatalog : WorkspaceToolCatalog {
    override val tools: List<ChatTool> = emptyList()

    override fun register(
        tool: ChatTool,
        origin: String,
        effect: (JSONObject) -> WorkspaceToolEffect,
        enabled: () -> Boolean,
    ) = Unit

    override fun register(
        spec: ToolSpec,
        origin: String,
        enabled: () -> Boolean,
        effect: (JSONObject) -> WorkspaceToolEffect,
        metadata: CapabilityMetadata,
        call: (JSONObject) -> String,
    ) = Unit

    override fun registerCard(
        tool: ChatTool,
        policy: WorkspaceCardAccess,
        describe: (JSONObject) -> WorkspaceToolEffect,
        authorizeCard: (JSONObject) -> Unit,
    ) = Unit

    override fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean) = Unit
    override fun registerGroup(group: ToolGroup) = Unit
    override fun requireEnabled(name: String) = Unit
    override fun authorize(name: String, arguments: JSONObject) = Unit
    override fun effect(name: String, arguments: JSONObject) = WorkspaceToolEffect.UNKNOWN
    override fun origins() = JSONObject()
    override fun invokeWithOutcome(name: String, arguments: JSONObject) = ToolExecution("")
}
