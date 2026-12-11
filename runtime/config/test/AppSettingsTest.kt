package com.mindtravel.reduction.runtime.config

import com.mindtravel.reduction.runtime.api.prompt.PromptLibrary
import com.mindtravel.reduction.runtime.api.prompt.PromptVersion

import com.mindtravel.reduction.runtime.api.settings.ModelApi
import com.mindtravel.reduction.runtime.api.settings.RoleModelProfile
import com.mindtravel.reduction.runtime.api.settings.RoleModels
import com.mindtravel.reduction.runtime.permissions.AgentDirectory

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AppSettingsTest {
    @Test fun defaultConstructorsDecodeTheShippedReleaseTemplate() {
        val raw=requireNotNull(javaClass.getResourceAsStream("/release/settings.json")).bufferedReader().use { it.readText() }
        val expected=AppSettings.fromJson(raw)
        assertEquals(expected,AppSettings())
        assertEquals(expected.roleModels, AppSettings().roleModels)
        assertEquals(listOf("deepseek", "deepseek", "deepseek"),
            listOf(expected.assistantProfile, expected.orchestratorProfile, expected.workerProfile))
        assertTrue(expected.apiKey.isEmpty() && expected.agentDirectories.isEmpty())
        assertTrue(listOf("opencodeSessionId", "opencodeEnabled", "opencodeWriteEnabled").none(expected.toJson()::has))
    }

    @Test fun rolesResolveIndependentEndpointsModelsAndCredentials() {
        val assistant = ModelApi("https://shared.example/v1", "assistant-model", "assistant-fixture")
        val orchestrator = ModelApi("https://shared.example/v1", "orchestrator-model", "orchestrator-fixture")
        val worker = ModelApi("https://worker.example/v1", "worker-model", "worker-fixture")
        val original = AppSettings().roleModels.assistant
        val selected = AppSettings(apiKey = "voice-fixture", roleModels = RoleModels(
            original.copy(plugin = "deepseek", apis = original.apis + ("deepseek" to assistant)), original.copy(plugin = "deepseek", apis = original.apis + ("deepseek" to orchestrator)),
            original.copy(plugin = "deepseek", apis = original.apis + ("deepseek" to worker))))
        val restored = AppSettings.fromJson(selected.toJson().toString())
        assertEquals(assistant, restored.assistantApi)
        assertEquals(orchestrator, restored.orchestratorApi)
        assertEquals(worker, restored.workerApi)
        assertEquals("voice-fixture", restored.apiKey)
    }

    @Test fun eachRoleCanChooseItsRouteWithoutLosingDirectSettings() {
        val roles = AppSettings().roleModels
        val direct = ModelApi("https://api.deepseek.com/v1", "role-model", "fixture-key")
        val selected = AppSettings(roleModels = RoleModels(
            roles.assistant.copy(plugin = "deepseek", apis = roles.assistant.apis + ("deepseek" to direct)),
            roles.orchestrator.copy(plugin = "deepseek", apis = roles.orchestrator.apis + ("deepseek" to direct)),
            roles.worker.copy(plugin = "deepseek", apis = roles.worker.apis + ("deepseek" to direct))))
        val restored = AppSettings.fromJson(selected.toJson().toString())

        assertEquals(selected.roleModels, restored.roleModels)
        assertEquals("role-model", restored.assistantModel)
        assertEquals(direct, restored.assistantApi)
        assertEquals(direct, restored.orchestratorApi)
        assertEquals("role-model", restored.workerModel)
        assertEquals(direct, restored.workerApi)
        assertEquals(direct, restored.roleModels.assistant.copy(plugin = "deepseek").api())
    }

    @Test fun canonicalSettingsRoundTripWithoutRewritingProjectPaths() {
        for (path in listOf("C:/projects/sample", "~/projects/sample", "/home/someone/project")) {
            val settings = AppSettings(agentDirectories = listOf(AgentDirectory(path, false)))
            assertEquals(settings, AppSettings.fromJson(settings.toJson().toString()))
        }
    }

    @Test fun workspaceCardFoldersSurviveASettingsRoundTrip() {
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory("/home/someone/reduction", true, projectId = "reduction",
                cardFolders = listOf("Reduction", "资料/记忆")),
            AgentDirectory("/home/someone/study", false, projectId = "study")))
        val restored = AppSettings.fromJson(settings.toJson().toString())
        assertEquals(settings, restored)
        assertEquals(listOf("Reduction", "资料/记忆"), restored.agentDirectories.first().cardFolders)
        assertFalse("a workspace without memory cards keeps the field out of the file",
            restored.toJson().getJSONArray("agentDirectories").getJSONObject(1).has("cardFolders"))
    }

    @Test fun retiredDefaultProjectIsIgnoredAndNeverSavedAgain() {
        val expected = AppSettings(agentDirectories = listOf(AgentDirectory("/authorized", false)))
        assertTrue(!expected.toJson().has("pcProject"))
        for (path in listOf("", "D:/retired-project", "~/retired-project")) {
            val saved = expected.toJson().put("pcProject", path)
            val raw = saved.toString()
            val restored = AppSettings.fromJson(raw)
            assertEquals(expected, restored)
            assertTrue(!restored.toJson().has("pcProject"))
            assertEquals(raw, saved.toString())
            assertEquals(restored, AppSettings.fromJson(restored.toJson().toString()))
        }
        val invalid = expected.toJson().put("pcProject", "/retired").put("unrecognizedProject", "/other")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { AppSettings.fromJson(invalid.toString()) }
        invalid.remove("unrecognizedProject")
        invalid.remove("agentDirectories")
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { AppSettings.fromJson(invalid.toString()) }
    }

    @Test fun oldRoleAndPromptSelectionAreRejectedWithoutChangingTheInput() {
        val config = AppSettings(promptLibrary = PromptLibrary(listOf(PromptVersion("v1", "model", "我的提示词")), "v1"))
        val original = config.toJson().toString()
        for (change in listOf<(org.json.JSONObject) -> Unit>(
            { it.getJSONObject("roleModels").apply { put("secretary", remove("assistant")); put("subAgent", remove("worker")) } },
            { it.getJSONObject("promptLibrary").apply { put("secretaryId", remove("assistantId")) } }
        )) {
            val old = config.toJson().also(change)
            val snapshot = old.toString()
            org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { AppSettings.fromJson(snapshot) }
            assertEquals(snapshot,old.toString())
            assertEquals(original,config.toJson().toString())
        }
        val oldSelection = config.promptLibrary.toJson().apply { put("secretaryId", remove("assistantId")) }
        val snapshot = oldSelection.toString()
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) { PromptLibrary.fromJson(oldSelection) }
        assertEquals(snapshot,oldSelection.toString())
        assertEquals(config,AppSettings.fromJson(original))
    }
    @Test fun missingUnknownAndCoercedSettingsAreRejected() {
        for (change in listOf<(org.json.JSONObject) -> Unit>(
            { it.remove("promptLibrary") }, { it.remove("roleModels") }, { it.put("extra", false) },
            { it.put("wakeWordEnabled", "true") }, { it.put("pcPort", "22") },
            { it.getJSONObject("roleModels").getJSONObject("orchestrator").put("plugin", "../invalid") },
            { it.getJSONObject("roleModels").getJSONObject("worker").put("constructor", org.json.JSONObject()) },
            { it.put("agentDirectories", org.json.JSONArray("""[{"path":"/work"}]""")) }
        )) {
            val snapshot = AppSettings().toJson().also(change)
            assertTrue(runCatching { AppSettings.fromJson(snapshot.toString()) }.isFailure)
        }
    }

    @Test fun aRemovedInstalledProviderKeepsWorkingAsACustomEndpoint() {
        val saved = ModelApi("https://legacy.example.invalid/v1", "saved-model", "fixture-key")
        val legacy = AppSettings().toJson()
        val role = legacy.getJSONObject("roleModels").getJSONObject("assistant")
        role.remove("deepseek")
        role.put("ext-legacy", saved.toJson()).put("plugin", "ext-legacy")
        val read = AppSettings.fromJson(legacy.toString())
        assertEquals("ext-legacy", read.assistantProfile)
        assertEquals("saved-model", read.assistantModel)
        assertEquals(saved, read.assistantApi)
        assertFalse(read.missingAssistantApi)
        assertEquals(null, com.mindtravel.reduction.runtime.api.settings.ModelPlugins.profile("ext-legacy"))
        assertEquals(ModelApi(), read.roleModels.assistant.apis["deepseek"])
        assertEquals(saved, RoleModelProfile.read(read.roleModels.assistant.toJson()).apis["ext-legacy"])
    }

    @Test fun retiredOpenCodeFieldsAreDroppedOnRead() {
        val legacy = AppSettings().toJson()
            .put("opencodeSessionId", "ses_legacy")
            .put("opencodeEnabled", true)
            .put("opencodeWriteEnabled", true)
        val read = AppSettings.fromJson(legacy.toString())
        assertEquals(AppSettings(), read)
        assertTrue(listOf("opencodeSessionId", "opencodeEnabled", "opencodeWriteEnabled").none(read.toJson()::has))
    }
}
