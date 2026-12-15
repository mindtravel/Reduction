package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.WorkspaceCardAccess
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolEffect
import com.mindtravel.reduction.runtime.loading.tool.WorkspaceToolCatalog

import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.loading.tool.ToolGroup
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.tool.registry.ToolAuthorization
import com.mindtravel.reduction.runtime.tool.registry.ToolDecision
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONObject

/** Each ticket owns one catalogue. All ways of executing a listed tool retain the live grant check. */
class WorkspaceTools(
    private val grants: () -> WorkspaceGrant,
    private val checkActive: () -> Unit,
    /** The ticket authorization a ticket carries; the two-argument constructors keep the legacy gate. */
    private val ticket: () -> TicketGrant,
    override val interactive: Boolean = false,
    /** One combined check supplying the live grant when the caller can validate both facts at once. */
    private val live: (() -> TicketGrant)? = null
) : WorkspaceToolCatalog {
    /** Keeps the legacy workspace-only gate for callers that have no ticket grant. */
    constructor(grants: () -> WorkspaceGrant, checkActive: () -> Unit) :
        this(grants, checkActive, { TicketGrant.legacy(grants()) })
    constructor(project: String, checkActive: () -> Unit) :
        this({ WorkflowPolicy.workspace(project) }, checkActive, { TicketGrant.legacy(WorkflowPolicy.workspace(project)) })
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

    /** Every group a provider registered; one id keeps one membership set. */
    private val groups = linkedMapOf<String, ToolGroup>()
    private val groupOfTool = linkedMapOf<String, String>()

    override fun registerGroup(group: ToolGroup) {
        val previous = groups[group.id]
        val merged = if (previous == null) group else ToolGroup(
            group.id, group.provider, group.risk, previous.members + group.members)
        groups[group.id] = merged
        merged.members.forEach { groupOfTool[it] = group.id }
    }

    /** The provider's tool declares its own provider and risk; harness tools name their role. */
    private fun registerDeclared(tool: ChatTool, origin: String? = null) {
        val scope = when (tool.metadata.provider) {
            CapabilityProvider.HARNESS -> "worker"
            CapabilityProvider.MCP -> requireNotNull(origin)
            // Main gets individual read plugins. Workers retain their persisted plugin.read grant.
            CapabilityProvider.PLUGIN -> origin.takeIf { interactive && tool.metadata.risk == CapabilityRisk.READ }
            else -> null
        }
        registerGroup(ToolGroup.of(tool, scope))
    }

    override fun register(tool: ChatTool, origin: String,
                 effect: (JSONObject) -> WorkspaceToolEffect, enabled: () -> Boolean) {
        require(tool.spec.name != "card") { "卡片工具必须绑定工作区资源授权" }
        bind(tool, origin, enabled, effect)
        registerDeclared(tool, origin)
    }

    override fun registerCard(tool: ChatTool, policy: WorkspaceCardAccess,
                     describe: (JSONObject) -> WorkspaceToolEffect, authorizeCard: (JSONObject) -> Unit) {
        require(tool.spec.name == "card")
        // What the model is shown follows the live grant: a read-only workspace sees no write operations or private fields.
        val declared = object : ChatTool by tool {
            override val metadata: CapabilityMetadata get() = tool.metadata
            override val spec: ToolSpec get() = policy.declaration(tool.spec)
        }
        bind(declared, "builtin", policy::enabled, describe, authorizeCard, name = "card")
        registerDeclared(declared)
    }

    private fun bind(tool: ChatTool, origin: String, enabled: () -> Boolean, effect: (JSONObject) -> WorkspaceToolEffect,
                     checkArguments: (JSONObject) -> Unit = {}, name: String = tool.spec.name) {
        require(name !in entries) { "重复的工具名：$name" }
        val guarded = object : ChatTool by tool {
            override val metadata: CapabilityMetadata get() = tool.metadata
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                val arguments = JSONObject(argumentsJson)
                requireEnabled(name)
                authorize(name, arguments)
                return tool.executeWithOutcome(argumentsJson)
            }
        }
        entries[name] = Entry(guarded, origin, enabled, effect, checkArguments)
    }

    private fun groupFor(name: String): ToolGroup? = groupOfTool[name]?.let(groups::get)

    private fun state(): TicketGrant = live?.invoke() ?: run { checkActive(); ticket() }

    private fun allowed(name: String, grant: TicketGrant): Boolean {
        val group = groupFor(name) ?: return false
        return ToolAuthorization.decide(grant, group, name, groups.keys).allowed
    }

    override fun enabled(names: Collection<String>): Set<String> {
        val grant = state()
        return names.filterTo(linkedSetOf()) { name ->
            val entry = entries[name]
            entry != null && atStart.permitsTool(name) && allowed(name, grant) && entry.enabled()
        }
    }

    override fun requireEnabled(name: String) {
        requireEnabled(name) { checkActive() }
    }

    override fun requireEnabled(name: String, checkActive: () -> Unit) {
        val grant = live?.invoke() ?: run { checkActive(); ticket() }
        val entry = entries[name] ?: throw ToolProblem("permission", "工作区未安装工具 $name")
        if (!atStart.permitsTool(name)) throw ToolProblem("permission", "工作区未授权调用 $name")
        val decision = groupFor(name)?.let { group -> ToolAuthorization.decide(grant, group, name, groups.keys) }
        if (decision !is ToolDecision.Allowed) {
            val detail = (decision as? ToolDecision.Denied)?.detail ?: "任务未授权工具组 $name"
            throw ToolProblem("permission", detail)
        }
        if (!entry.enabled()) throw ToolProblem("permission", "当前配置未启用 $name")
    }

    override fun authorize(name: String, arguments: JSONObject) {
        val entry = entries[name] ?: throw ToolProblem("permission", "工作区未安装工具 $name")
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
        state()
        return entries.values.map { it.tool }
    }

    override val toolNames: List<String> get() = entries.keys.toList()

    override fun tool(name: String): ChatTool? = entries[name]?.tool

    override fun origins(): JSONObject {
        state()
        return JSONObject(entries.mapValues { it.value.origin })
    }

    fun invoke(name: String, arguments: JSONObject): String = invokeWithOutcome(name, arguments).text

    override fun invokeWithOutcome(name: String, arguments: JSONObject): com.mindtravel.reduction.runtime.loading.tool.ToolExecution =
        (entries[name] ?: throw ToolProblem("permission", "当前工作区未启用 $name")).tool.executeWithOutcome(arguments.toString())
}
