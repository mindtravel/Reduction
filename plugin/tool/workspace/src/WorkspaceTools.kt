package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAccess
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog

import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

/** Each ticket owns one catalogue. All ways of executing a listed tool retain the live grant check. */
class WorkspaceTools(
    private val grants: () -> WorkspaceGrant,
    private val checkActive: () -> Unit,
    /** The ticket's capability allow-list; the two-argument constructors keep the legacy gate. */
    private val permitsCapability: (String) -> Boolean
) : WorkspaceToolCatalog {
    constructor(grants: () -> WorkspaceGrant, checkActive: () -> Unit) : this(grants, checkActive, { true })
    constructor(project: String, checkActive: () -> Unit) : this({ WorkflowPolicy.workspace(project) }, checkActive, { true })
    override fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean) {
        val effect = if (repeatable) WorkspaceToolEffect.REPEATABLE else WorkspaceToolEffect.UNKNOWN
        register(tool, origin, effect = { effect }, enabled = enabled)
    }
    private val atStart = grants()

    private data class Entry(
        val tool: ChatTool, val origin: String, val enabled: () -> Boolean,
        val effect: (JSONObject) -> WorkspaceToolEffect, val checkArguments: (JSONObject) -> Unit
    )
    private val entries = linkedMapOf<String, Entry>()

    override fun register(tool: ChatTool, origin: String,
                 effect: (JSONObject) -> WorkspaceToolEffect, enabled: () -> Boolean) {
        require(tool.spec.name != "card") { "卡片工具必须绑定工作区资源授权" }
        bind(tool, origin, enabled, effect)
    }

    override fun registerCard(tool: ChatTool, policy: WorkspaceCardAccess,
                     describe: (JSONObject) -> WorkspaceToolEffect, authorizeCard: (JSONObject) -> Unit) {
        require(tool.spec.name == "card")
        // What the model is shown follows the live grant: a read-only workspace sees no write operations or private fields.
        bind(object : ChatTool by tool {
            override val spec: ToolSpec get() = policy.declaration(tool.spec)
        }, "builtin", policy::enabled, describe, authorizeCard)
    }

    private fun bind(tool: ChatTool, origin: String, enabled: () -> Boolean, effect: (JSONObject) -> WorkspaceToolEffect,
                     checkArguments: (JSONObject) -> Unit = {}) {
        val name = tool.spec.name
        require(name !in entries) { "重复的工具名：$name" }
        val guarded = object : ChatTool by tool {
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                authorize(name, JSONObject(argumentsJson))
                return tool.executeWithOutcome(argumentsJson)
            }
        }
        entries[name] = Entry(guarded, origin, enabled, effect, checkArguments)
    }

    override fun enabled(names: Collection<String>): Set<String> {
        checkActive()
        val current = grants()
        return names.filterTo(linkedSetOf()) { name ->
            val entry = entries[name]
            entry != null && permitsCapability(name) && atStart.permitsTool(name) && current.permitsTool(name) && entry.enabled()
        }
    }

    override fun requireEnabled(name: String) {
        checkActive()
        val entry = entries[name] ?: throw ToolProblem("permission", "工作区未安装工具 $name")
        if (!permitsCapability(name)) throw ToolProblem("permission", "工单未授权能力 $name")
        if (!atStart.permitsTool(name) || !grants().permitsTool(name))
            throw ToolProblem("permission", "工作区未授权调用 $name")
        if (!entry.enabled()) throw ToolProblem("permission", "当前配置未启用 $name")
    }

    override fun authorize(name: String, arguments: JSONObject) {
        requireEnabled(name)
        val entry = entries.getValue(name)
        val business = if (arguments.has("deliverable")) JSONObject(arguments.toString()).apply { remove("deliverable") } else arguments
        entry.checkArguments(business)
    }

    override fun effect(name: String, arguments: JSONObject): WorkspaceToolEffect =
        entries[name]?.effect?.invoke(arguments) ?: WorkspaceToolEffect.UNKNOWN

    override fun register(spec: ToolSpec, origin: String, enabled: () -> Boolean,
                 effect: (JSONObject) -> WorkspaceToolEffect, metadata: CapabilityMetadata, call: (JSONObject) -> String) =
        register(object : ChatTool {
            override val metadata = metadata
            override val spec = spec
            override fun execute(argumentsJson: String) = call(JSONObject(argumentsJson))
        }, origin, effect, enabled)

    override val tools: List<ChatTool> get() {
        checkActive()
        return entries.values.map { it.tool }
    }

    override fun origins(): JSONObject {
        checkActive()
        return JSONObject(entries.mapValues { it.value.origin })
    }

    fun invoke(name: String, arguments: JSONObject): String = invokeWithOutcome(name, arguments).text

    override fun invokeWithOutcome(name: String, arguments: JSONObject): com.mindtravel.reduction.runtime.loading.tool.ToolExecution =
        (entries[name] ?: throw ToolProblem("permission", "当前工作区未启用 $name")).tool.executeWithOutcome(arguments.toString())
}
