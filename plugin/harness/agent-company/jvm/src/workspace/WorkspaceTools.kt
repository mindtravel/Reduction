package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.settings.WorkflowPolicy
import com.mindtravel.reduction.core.settings.WorkspaceGrant
import com.mindtravel.reduction.core.tool.ChatTool
import com.mindtravel.reduction.core.tool.ToolExecution
import com.mindtravel.reduction.core.tool.ToolProblem
import com.mindtravel.reduction.feature.chat.model.tools.cardOperation
import com.mindtravel.reduction.model.chat.ToolSpec
import org.json.JSONObject

internal data class WorkspaceToolEffect(
    val needsReconciliation: Boolean,
    val cardAction: CardAction? = null,
    val cardOperation: JSONObject? = null,
    val cardTarget: WorkspaceCardTarget? = null
) {
    companion object {
        val UNKNOWN = WorkspaceToolEffect(needsReconciliation = true)
        val REPEATABLE = WorkspaceToolEffect(needsReconciliation = false)

        fun card(arguments: JSONObject): WorkspaceToolEffect {
            val operation = cardOperation(arguments)
            val action = operation?.let(CardAction::decode) ?: CardAction.SOURCE
            return WorkspaceToolEffect(action.effect in setOf(CardEffect.EDIT, CardEffect.EXPORT), action, operation)
        }
    }
}

/** Each ticket owns one catalogue. All ways of executing a listed tool retain the live grant check. */
internal class WorkspaceTools(
    private val grants: () -> WorkspaceGrant,
    private val checkActive: () -> Unit
) : CompanyToolCatalog {
    constructor(project: String, checkActive: () -> Unit) : this({ WorkflowPolicy.workspace(project) }, checkActive)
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

    fun register(tool: ChatTool, origin: String = "builtin",
                 effect: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.UNKNOWN }, enabled: () -> Boolean = { true }) {
        require(tool.spec.name != "card") { "卡片工具必须绑定工作区资源授权" }
        bind(tool, origin, enabled, effect)
    }

    fun registerCard(tool: ChatTool, policy: WorkspaceCardPolicy,
                     describe: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.card(it) }, authorizeCard: (JSONObject) -> Unit = { policy.check(it) }) {
        require(tool.spec.name == "card")
        bind(object : ChatTool by tool {
            override val spec: ToolSpec get() = policy.declaration(tool.spec)
        }, "builtin", policy::enabled, describe, authorizeCard)
    }

    private fun bind(tool: ChatTool, origin: String, enabled: () -> Boolean, effect: (JSONObject) -> WorkspaceToolEffect,
                     checkArguments: (JSONObject) -> Unit = {}) {
        val name = tool.spec.name
        require(name !in entries) { "重复的工具名：$name" }
        val initiallyEnabled = atStart.permitsTool(name) && grants().permitsTool(name) && enabled()
        val permitted = { initiallyEnabled && grants().permitsTool(name) && enabled() }
        val guarded = object : ChatTool by tool {
            override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson: String): ToolExecution {
                authorize(name, JSONObject(argumentsJson))
                return tool.executeWithOutcome(argumentsJson)
            }
        }
        entries[name] = Entry(guarded, origin, permitted, effect, checkArguments)
    }

    fun requireEnabled(name: String) {
        checkActive()
        val entry = entries[name]
        if (entry == null || !entry.enabled()) throw ToolProblem("permission", "当前工作区未启用 $name")
    }

    fun authorize(name: String, arguments: JSONObject) {
        requireEnabled(name)
        val entry = entries.getValue(name)
        val business = if (arguments.has("deliverable")) JSONObject(arguments.toString()).apply { remove("deliverable") } else arguments
        entry.checkArguments(business)
    }

    fun effect(name: String, arguments: JSONObject): WorkspaceToolEffect =
        entries[name]?.effect?.invoke(arguments) ?: WorkspaceToolEffect.UNKNOWN

    fun register(spec: ToolSpec, origin: String, enabled: () -> Boolean,
                 effect: (JSONObject) -> WorkspaceToolEffect = { WorkspaceToolEffect.UNKNOWN }, call: (JSONObject) -> String) =
        register(object : ChatTool {
            override val spec = spec
            override fun execute(argumentsJson: String) = call(JSONObject(argumentsJson))
        }, origin, effect, enabled)

    val tools: List<ChatTool> get() {
        checkActive()
        return entries.values.filter { it.enabled() }.map { it.tool }
    }

    fun origins(): JSONObject {
        checkActive()
        return JSONObject(entries.filterValues { it.enabled() }.mapValues { it.value.origin })
    }

    fun invoke(name: String, arguments: JSONObject): String = invokeWithOutcome(name, arguments).text

    fun invokeWithOutcome(name: String, arguments: JSONObject): com.mindtravel.reduction.core.tool.ToolExecution =
        (entries[name] ?: throw ToolProblem("permission", "当前工作区未启用 $name")).tool.executeWithOutcome(arguments.toString())
}
