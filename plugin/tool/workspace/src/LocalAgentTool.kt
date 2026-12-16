package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.api.prompt.ModelText
import com.mindtravel.reduction.runtime.loading.plugin.PluginHost
import com.mindtravel.reduction.runtime.loading.tool.*
import com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin
import com.mindtravel.reduction.runtime.permissions.TicketGrant
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONObject
import java.io.File

private class SubscriptionAgent(private val plugin: SubscriptionModelPlugin) : LocalAgentProgram {
    override val id get() = requireNotNull(plugin.agent)
    override val label get() = plugin.agentLabel
    override fun arguments(task: String) = plugin.localAgentArguments(task)
    override fun check(executable: File): LocalAgentCheck = LocalAgentCheck.Direct { plugin.localAgentReady(it) }
}

/** Only the host chooses installations. This tool has no path, shell, environment or permission arguments. */
internal class LocalAgentTool private constructor(
    private val runners: Map<String, LocalAgentRunner>,
    private val signal: CancelSignal,
    private val started: (() -> Unit)?,
    val available: () -> Boolean
) : ChatTool {
    override val metadata = CapabilityMetadata(provider = CapabilityProvider.WORKSPACE,
        resources = setOf(CapabilityResource.PROCESS, CapabilityResource.PATHS))
    override val spec = ToolSpec("local_agent", ModelText.text("tool/local_agent/description"), listOf(
        ToolParam("agent", ModelText.text("tool/local_agent/param/agent"), choices = runners.keys.toList()),
        ToolParam("task", ModelText.text("tool/local_agent/param/task"))
    ))

    override fun execute(argumentsJson: String) = executeWithOutcome(argumentsJson).text

    override fun executeWithOutcome(argumentsJson: String): ToolExecution {
        val args = JSONObject(argumentsJson)
        val name = args.opt("agent") as? String
        val task = args.opt("task") as? String
        val runner = runners[name]
        if (runner == null || task == null)
            throw ToolProblem("invalid_arguments", "请指定本机助手和任务")
        val receipt = runner.run(task, signal, null, checkInstallation = true) { started?.invoke() }
        signal.ensureActive()
        val result = JSONObject().put("agent",name).put("state",receipt.state.name).put("exitCode",receipt.exitCode)
        if (receipt.state == LocalAgentState.REVIEW)
            return ToolExecution(result.put("output",receipt.output).toString())
        return ToolExecution(result.toString(), status = ToolExecution.Status.FAILED,
            errorCode = "local_agent_" + receipt.state.name.lowercase())
    }

    companion object {
        fun forTicket(project: String, draft: File, sandbox: WorkspaceSandbox, access: WorkspaceCommandAccess,
                      signal: CancelSignal, assigned: () -> Boolean, grant: () -> TicketGrant,
                      started: (() -> Unit)? = null, env: Map<String,String> = System.getenv(),
                      subscriptionPlugins: List<SubscriptionModelPlugin> =
                          PluginHost.shared().all(SubscriptionModelPlugin::class.java)): LocalAgentTool? {
            if (!LocalAgent.enabled(project,env) || !assigned()) return null
            val original = grant()
            if (!original.permitsGroup("workspace.mutate") || !original.workspace.permitsTool("shell") ||
                !original.workspace.permitsTool("local_agent")) return null
            val current = { assigned() && grant() == original && !signal.isCancelled }
            val builtIn = LocalAgent.entries.mapNotNull { agent ->
                val file = agent.executable(env) ?: return@mapNotNull null
                val name = agent.id.lowercase()
                if (file.toPath().startsWith(draft.toPath())) return@mapNotNull null
                name to LocalAgentRunner(sandbox,draft,access,agent,file,current)
            }
            val subscriptions = subscriptionPlugins.mapNotNull { plugin ->
                val bound = plugin.bind(project, env)
                val id = bound.agent ?: return@mapNotNull null
                val file = bound.executable ?: return@mapNotNull null
                if (file.toPath().startsWith(draft.toPath())) return@mapNotNull null
                id.lowercase() to LocalAgentRunner(sandbox,draft,access,SubscriptionAgent(bound),file,current)
            }
            val runners = (builtIn + subscriptions).toMap()
            if (runners.isEmpty()) return null
            return LocalAgentTool(runners, signal, started, current)
        }
    }
}
