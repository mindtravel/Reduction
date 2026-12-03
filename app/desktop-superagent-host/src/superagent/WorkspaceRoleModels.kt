package com.mindtravel.reduction.plugin.harness.superagent.desktop

import com.mindtravel.reduction.runtime.api.services.RoleModelSelector
import com.mindtravel.reduction.runtime.api.settings.ModelPlugins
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
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import org.json.JSONObject

class WorkspaceRoleModels(
    private val roles: () -> RoleModels,
    private val selector: RoleModelSelector,
    private val gateway: ChatGateway,
    private val diagnostic: (SessionInfo) -> DiagnosticSpan,
    observe: (SessionInfo?, String, JSONObject) -> Unit
) {
    private val diagnostics = WorkspaceModelDiagnostics(roles, observe)

    private fun configuredRole(role: SessionRole): RoleModelProfile = roles().let {
        if (role == SessionRole.orchestrator) it.orchestrator else it.worker
    }

    private fun selected(runtime: WorkspaceRuntime?, role: SessionRole): RoleModelProfile {
        val current = configuredRole(role)
        val override = runtime?.store?.settings()?.let { if (role == SessionRole.orchestrator) it.eval.model else it.executor.model }
        return override?.let { selector.select(current, it.provider, it.model, it.reasoningEffort) } ?: current
    }

    fun configured(runtime: WorkspaceRuntime?) =
        !selected(runtime, SessionRole.orchestrator).missingApi() && !selected(runtime, SessionRole.worker).missingApi()

    fun validate(role: SessionRole, candidate: RoleModel) {
        val selected = selector.select(configuredRole(role), candidate.provider, candidate.model, candidate.reasoningEffort)
        check(!selected.missingApi()) { "Workspace model is not configured: " + ModelProfileResolver.resolve(selected).reason }
        ModelPlugins.checkBinding(selected.plugin).invoke()
    }

    fun catalog(provider: String?): JSONObject = roles().let {
        selector.catalog(linkedMapOf("orchestrator" to it.orchestrator, "worker" to it.worker), provider)
    }

    fun failureDetail(failure: Throwable) = diagnostics.failureDetail(failure)
    fun modelRequest(info: SessionInfo, input: ModelInput) = diagnostics.modelRequest(info, input)

    fun open(runtime: WorkspaceRuntime, info: SessionInfo, checkActive: () -> Unit): ModelSession =
        SelectingModelSession({ selected(runtime, info.role) }, { selected ->
            check(!selected.missingApi()) { "Role model is not configured: " + ModelProfileResolver.resolve(selected).reason }
            val api = selected.api()
            val context = diagnostic(info)
            diagnostics.register(api?.key.orEmpty(), context)
            val request = ChatRequest(api?.key.orEmpty(), selected.model(), emptyList(), emptyList(), modelPlugin = selected.plugin,
                apiBase = api?.baseUrl.orEmpty(), toolLifetime = ToolLifetime.Run(),
                pluginOptions = api?.pluginOptions ?: ModelPluginOptions(), diagnostic = context)
            val model = gateway.openModelSession(request)
            object : ModelSession by model {
                override fun stream(input: ModelInput, emit: (ChatStreamEvent) -> Unit) =
                    model.stream(input.copy(diagnostic = context), emit)
            }
        }, checkActive)
}
