package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.services.RoleModelSelector
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class WorkspaceRoleModelsTest {
    private fun profile(model: String) =
        RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", model, "fixture-key")))

    @Test
    fun mainSessionResolvesTheAssistantModelAndWorkerResolvesTheWorkerModel() {
        val assistant = profile("assistant-model")
        val orchestrator = profile("orchestrator-model")
        val worker = profile("worker-model")
        val selected = mutableListOf<RoleModelProfile>()
        val selector = object : RoleModelSelector {
            override fun catalog(roles: Map<String, RoleModelProfile>, provider: String?) = JSONObject()
            override fun select(current: RoleModelProfile, provider: String, model: String, reasoningEffort: String?): RoleModelProfile {
                selected += current
                return current
            }
        }
        val models = WorkspaceRoleModels({ RoleModels(assistant, orchestrator, worker) }, selector,
            object : ChatGateway {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("unused")
            }, { error("unused") }, { _, _, _ -> })

        models.validate(SessionRole.orchestrator, RoleModel("deepseek", "assistant-model"))
        assertEquals("assistant-model", selected.last().api()?.model)
        models.validate(SessionRole.worker, RoleModel("deepseek", "worker-model"))
        assertEquals("worker-model", selected.last().api()?.model)
    }
}
