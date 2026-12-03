package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.app.desktopsuperagent.host.SuperAgentTools

import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The benchmark and the desktop share this one worker tool assembly; web_search must be in it. */
class SuperAgentToolsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun registersTheConfiguredWebSearchToolForWorkers() {
        val config = temporary.newFolder("config")
        val integrations = IntegrationConfig(File(config, "integrations.json"), { it }, { it })
        integrations.localApiSettings(JSONObject()
            .put("id", "search")
            .put("action", "save")
            .put("revision", 0)
            .put("endpoint", "https://api.deepseek.com")
            .put("credentialAction", "replace")
            .put("credential", "fixture-search-credential"))

        val names = mutableListOf<String>()
        val catalog = object : CompanyToolCatalog {
            override fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean) {
                names += tool.spec.name
            }
        }
        SuperAgentTools(integrations, ToolPlugins(config)) { AppSettings() }
            .registerNativeTools(catalog, CancelSignal())

        assertTrue("worker catalog should expose web_search, got $names", names.contains("web_search"))
    }
}
