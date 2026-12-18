package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionRole
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel
import com.mindtravel.reduction.runtime.api.services.RoleModelSelector
import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.model.TestChatGateway
import org.json.JSONObject
import com.mindtravel.reduction.plugin.model.codex.CodexRole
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
            TestChatGateway { _, _ -> error("unused") }, { error("unused") }, { _, _, _ -> },
            localModels=com.mindtravel.reduction.runtime.model.LocalModelCatalog(CodexRole("test",null,null)))

        models.validate(SessionRole.orchestrator, RoleModel("deepseek", "assistant-model"))
        assertEquals("assistant-model", selected.last().api()?.model)
        models.validate(SessionRole.worker, RoleModel("deepseek", "worker-model"))
        assertEquals("worker-model", selected.last().api()?.model)
    }

    @Test
    fun wholeTaskProgramIsOfferedToTheWorkerOnly() {
        val delegate = object : com.mindtravel.reduction.runtime.model.SubscriptionModelPlugin {
            override val provider = "delegate"
            override val name = "Delegate"
            override val defaultModel = ""
            override val installed = true
            override val locked = false
            override val unavailable = ""
            override val runsWholeTask = true
            override fun discover(signal: com.mindtravel.reduction.runtime.api.CancelSignal) =
                com.mindtravel.reduction.runtime.model.DiscoveredModels(login = "ready",
                    models = mapOf("helper" to com.mindtravel.reduction.runtime.model.ModelCapabilities.unknown), labels = mapOf("helper" to "Helper"))
            override fun validate(model: String, effort: String?) = Unit
            override fun open(model: String, capabilities: com.mindtravel.reduction.runtime.model.ModelCapabilities) = error("unused")
        }
        val catalog = com.mindtravel.reduction.runtime.model.LocalModelCatalog(delegate)
        catalog.refresh(Runnable::run, com.mindtravel.reduction.runtime.api.CancelSignal()).get()
        val choice = catalog.choices().getJSONObject(0)
        assertEquals("Helper", choice.getString("label"))
        assertEquals("[\"worker\"]", choice.getJSONArray("roles").toString())
        val profile = RoleModelProfile("deepseek", mapOf("deepseek" to ModelApi("https://fixture.invalid/v1", "m", "k")))
        val selector = object : RoleModelSelector {
            override fun catalog(roles: Map<String, RoleModelProfile>, provider: String?) =
                JSONObject().put("providers", org.json.JSONArray()).put("models", org.json.JSONArray())
            override fun select(current: RoleModelProfile, provider: String, model: String, reasoningEffort: String?) = current
        }
        val models = WorkspaceRoleModels({ RoleModels(profile, profile, profile) }, selector,
            TestChatGateway { _, _ -> error("unused") }, { error("unused") }, { _, _, _ -> },
            localModels = com.mindtravel.reduction.runtime.model.LocalModelCatalogs(listOf(catalog)))
        val offered = models.catalog(null).getJSONArray("models")
        assertEquals(listOf("worker"), (0 until offered.length()).map { offered.getJSONObject(it).getString("role") })
        models.validate(SessionRole.worker, RoleModel("delegate", "helper"))
        val refused = runCatching { models.validate(SessionRole.orchestrator, RoleModel("delegate", "helper")) }.exceptionOrNull()
        assertEquals("这个本机助手只能担任执行者", refused?.message)
    }
}
