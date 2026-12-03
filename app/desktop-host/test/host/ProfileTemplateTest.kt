package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopsuperagent.host.ProfileTemplate

import com.mindtravel.reduction.runtime.config.AppSettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ProfileTemplateTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun template(withCredential: String = ProfileTemplate.CREDENTIAL_PLACEHOLDER): File {
        val root = temporary.newFolder("template")
        File(root, "integrations.json").writeText(JSONObject()
            .put("local-api.v1.search", JSONObject().put("endpoint", "https://api.deepseek.com")
                .put("revision", 0).put("sealedCredential", withCredential))
            .put("REDUCTION_ALPHAXIV_API_KEY", "")
            .toString(2))
        File(root, "workflow").mkdirs()
        File(root, "workflow/tools.json").writeText("""{"assistant":["delegate_task"],"orchestrator":["web_search"],""" +
            """"worker":["web_search"],"windowsApiStaff":[],"windowsCodexStaff":[],"personal":["card"]}""")
        File(root, "workflow/workspaces.json").writeText("{}")
        val settings = AppSettings().toJson().put("apiKey", withCredential)
        val roles = settings.getJSONObject("roleModels")
        for (name in listOf("assistant", "orchestrator", "worker")) {
            roles.getJSONObject(name).getJSONObject("deepseek").put("key", withCredential)
        }
        File(root, "settings.json").writeText(settings.toString(2))
        return root
    }

    @Test fun missingTemplateNamesTheExampleToCopy() {
        val failure = runCatching { ProfileTemplate.requireDirectory(temporary.newFolder("missing")) }.exceptionOrNull()
        val message = requireNotNull(failure).message.orEmpty()
        assertTrue(message, message.contains("dev/local/profile-template.example"))
        assertTrue(message, message.contains("settings.json"))
    }

    @Test fun replacesTheCredentialPlaceholderEverywhere() {
        val root = template()
        val settings = ProfileTemplate.settings(root, "fixture-key")
        assertEquals("fixture-key", settings.apiKey)
        assertEquals("fixture-key", settings.roleModels.assistant.apis.getValue("deepseek").key)
        assertEquals("fixture-key", settings.roleModels.orchestrator.apis.getValue("deepseek").key)
        assertEquals("fixture-key", settings.roleModels.worker.apis.getValue("deepseek").key)
        assertFalse(settings.toJson().toString().contains(ProfileTemplate.CREDENTIAL_PLACEHOLDER))

        val config = temporary.newFolder("config")
        ProfileTemplate.materializeConfig(root, config, "fixture-key")
        val saved = JSONObject(File(config, "integrations.json").readText())
        assertEquals("fixture-key", saved.getJSONObject("local-api.v1.search").getString("sealedCredential"))
        assertFalse(File(config, "integrations.json").readText().contains(ProfileTemplate.CREDENTIAL_PLACEHOLDER))
    }


    @Test fun committedExampleHasTheCompleteProfileShape() {
        val root = generateSequence(File("").absoluteFile) { it.parentFile }
            .first { File(it, "settings.gradle.kts").isFile }
        val example = File(root, ProfileTemplate.EXAMPLE_DIRECTORY)
        ProfileTemplate.requireDirectory(example)
        val settings = ProfileTemplate.settings(example, "fixture-key")
        assertEquals("deepseek-flash", settings.roleModels.assistant.apis.getValue("deepseek").model)
        assertEquals("fixture-key", settings.roleModels.worker.apis.getValue("deepseek").key)
        val config = temporary.newFolder("example-config")
        ProfileTemplate.materializeConfig(example, config, "fixture-key")
        assertTrue(File(config, "integrations.json").readText().contains("fixture-key"))
        for (name in listOf("tools.json", "workspaces.json")) assertTrue(File(config, "workflow/$name").isFile)
    }

    @Test fun benchmarkAndPreviewMaterializeTheSameConfigShape() {
        val root = template()
        val benchmark = temporary.newFolder("benchmark")
        val preview = temporary.newFolder("preview")
        ProfileTemplate.materializeConfig(root, benchmark, "fixture-key")
        ProfileTemplate.materializeConfig(root, preview, "fixture-key") { value -> "sealed:$value" }

        val benchmarkIntegrations = JSONObject(File(benchmark, "integrations.json").readText())
        val previewIntegrations = JSONObject(File(preview, "integrations.json").readText())
        assertEquals(benchmarkIntegrations.keySet(), previewIntegrations.keySet())
        assertEquals(benchmarkIntegrations.getJSONObject("local-api.v1.search").keySet(),
            previewIntegrations.getJSONObject("local-api.v1.search").keySet())
        assertEquals("fixture-key", benchmarkIntegrations.getJSONObject("local-api.v1.search").getString("sealedCredential"))
        assertEquals("sealed:fixture-key", previewIntegrations.getJSONObject("local-api.v1.search").getString("sealedCredential"))
        for (name in listOf("tools.json", "workspaces.json")) {
            assertEquals(File(benchmark, "workflow/$name").readText(), File(preview, "workflow/$name").readText())
        }
        assertEquals(ProfileTemplate.settings(root, "fixture-key").toJson().keySet(),
            ProfileTemplate.settings(root, "fixture-key").toJson().keySet())
    }
}
