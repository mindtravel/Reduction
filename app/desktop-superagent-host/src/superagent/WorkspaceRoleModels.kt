package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.services.RoleModelSelector
import com.mindtravel.reduction.runtime.api.settings.ModelProfileResolver
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.ModelInput
import com.mindtravel.reduction.runtime.api.model.ModelPluginOptions
import com.mindtravel.reduction.runtime.api.model.ModelSession
import com.mindtravel.reduction.runtime.model.ToolLifetime
import com.mindtravel.reduction.runtime.model.openModelSession
import com.mindtravel.reduction.runtime.lifecycle.model.SelectingModelSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.ticketOfSession
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import org.json.JSONArray
import org.json.JSONObject

class WorkspaceRoleModels(
    private val roles: () -> RoleModels,
    private val selector: RoleModelSelector,
    private val gateway: ChatGateway,
    private val diagnostic: (SessionInfo) -> DiagnosticSpan,
    observe: (SessionInfo?, String, JSONObject) -> Unit,
    private val failures: HostFailures = HostFailures(),
    project: String = "",
    codexExecutable: String? = System.getenv("REDUCTION_CODEX_EXE"),
    codexProject: String? = System.getenv("REDUCTION_CODEX_PROJECT"),
) {
    private val diagnostics = WorkspaceModelDiagnostics(roles, observe)
    private val codex = CodexRole(project,codexExecutable,codexProject)

    private fun configuredRole(role: SessionRole): RoleModelProfile = roles().let {
        if (role == SessionRole.orchestrator) it.assistant else it.worker
    }

    private fun selected(runtime: WorkspaceRuntime?, role: SessionRole): RoleModelProfile {
        val override = runtime?.store?.settings()?.let { if (role == SessionRole.orchestrator) it.eval.model else it.executor.model }
        if (codex.selected(override)) {
            return CodexRole.profile(override?.takeIf { it.provider==CodexRole.PROVIDER }?.model ?: "default")
        }
        val current = configuredRole(role)
        require(current.plugin != CodexRole.PROVIDER) { "Codex 订阅需要在工作区单独启用" }
        return override?.let { selector.select(current, it.provider, it.model, it.reasoningEffort) } ?: current
    }

    fun configured(runtime: WorkspaceRuntime?) = configurationProblem(runtime) == null

    fun status(runtime: WorkspaceRuntime): JSONObject {
        val roles = JSONObject()
        for ((key,role) in listOf("assistant" to SessionRole.orchestrator,"worker" to SessionRole.worker)) {
            val profile = selected(runtime,role)
            val local = profile.plugin == CodexRole.PROVIDER
            roles.put(key,JSONObject().put("provider",profile.plugin).put("model",profile.model())
                .put("configured",if (local) codex.installed else !profile.missingApi())
                .put("override",local || profile != configuredRole(role)))
        }
        return roles
    }

    /**
     * The role models a beta chat cannot start without, named for the person. The runtime stays
     * paused while either is missing, so no master session exists and a turn would otherwise
     * fail with an internal "Session not found" instead of saying what to fix.
     */
    fun configurationProblem(runtime: WorkspaceRuntime?): String? {
        val missing = listOf(
            SessionRole.orchestrator to "助手",
            SessionRole.worker to "执行者",
        ).filter { (role, _) ->
            val profile = selected(runtime, role)
            if (profile.plugin == CodexRole.PROVIDER) {
                if (!codex.installed) return CodexRole.UNAVAILABLE
                false
            } else profile.missingApi()
        }
        if (missing.isEmpty()) return null
        return "未配置${missing.joinToString("和") { it.second }}的模型，请在设置中填写后再试。"
    }

    fun validate(role: SessionRole, candidate: RoleModel) {
        if (codex.selected(candidate)) return codex.validate(candidate)
        val selected = selector.select(configuredRole(role), candidate.provider, candidate.model, candidate.reasoningEffort)
        check(!selected.missingApi()) { "Workspace model is not configured: " + ModelProfileResolver.resolve(selected).reason }
    }

    fun catalog(provider: String?): JSONObject = roles().let {
        selector.catalog(linkedMapOf("orchestrator" to it.assistant, "worker" to it.worker), provider).apply {
            if (codex.locked) {
                put("providers",JSONArray()).put("models",JSONArray()).put("unavailableConfigurations",JSONArray())
                put("available",false).put("reason",if (codex.installed) "workspace_locked" else "not_installed")
            }
            if (codex.installed && (provider == null || provider == CodexRole.PROVIDER)) {
                put("known",true).put("available",true).put("reason","")
                getJSONArray("providers").put(JSONObject().put("id",CodexRole.PROVIDER).put("adapter","stdio"))
                for (role in SessionRole.entries) getJSONArray("models").put(JSONObject()
                    .put("role",role.name).put("provider",CodexRole.PROVIDER).put("profile",CodexRole.PROVIDER)
                    .put("model","default").put("source","local_cli").put("localReady",true).put("roleDefault",codex.locked))
            }
        }
    }

    fun failureDetail(failure: Throwable) = diagnostics.failureDetail(failure)
    fun modelRequest(info: SessionInfo, input: ModelInput) = diagnostics.modelRequest(info, input)

    fun open(runtime: WorkspaceRuntime, info: SessionInfo, checkActive: () -> Unit): ModelSession =
        SelectingModelSession({ selected(runtime, info.role) }, { selected ->
            val context = diagnostic(info)
            val model = if (selected.plugin == CodexRole.PROVIDER) codex.open(selected.model()) else {
                check(!selected.missingApi()) { "Role model is not configured: " + ModelProfileResolver.resolve(selected).reason }
                val api = selected.api()
                diagnostics.register(api?.key.orEmpty(), context)
                val request = ChatRequest(api?.key.orEmpty(), selected.model(), emptyList(), emptyList(), modelPlugin = selected.plugin,
                    apiBase = api?.baseUrl.orEmpty(), toolLifetime = ToolLifetime.Run(),
                    pluginOptions = api?.pluginOptions ?: ModelPluginOptions(), diagnostic = context)
                gateway.openModelSession(request)
            }
            object : ModelSession by model {
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) {
                    try {
                        model.stream(input.copy(diagnostic = context), emit)
                    } catch (failure: Throwable) {
                        val ticketId = if (info.role == SessionRole.worker) ticketOfSession(info.id) else null
                        if (ticketId == null) throw failure
                        throw failures.model(runtime, ticketId, failure, diagnostics.failureDetail(failure))
                    }
                }
            }
        }, checkActive)
}
