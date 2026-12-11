package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.plugin.tool.support.IntegrationConfig
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.settings.CapabilityPackages
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolCatalog
import com.mindtravel.reduction.runtime.loading.tool.CompanyToolPlugins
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

    /** The worker assembly only needs the plugin permits it asks for; native tools stay empty here. */
    private class FixtureToolPlugins(config: File) : CompanyToolPlugins {
        override val packages = CapabilityPackages(config)
        override fun permits(tool: String) = true
        override fun registerNativeTools(catalog: CompanyToolCatalog) = Unit
    }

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
        SuperAgentTools(integrations, FixtureToolPlugins(config)) { AppSettings() }
            .registerNativeTools(catalog, CancelSignal())

        assertTrue("worker catalog should expose web_search, got $names", names.contains("web_search"))
    }

    /** docs/plugin/tool/search.md SC01-SC03: which key and address a search uses. */
    @Test
    fun searchUsesTheModelKeyUnlessItsOwnIsSavedAndRefusesWithNeither() {
        val seen = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String>>()
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seen += exchange.requestURI.path to exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val body = """{"results":[{"title":"T","url":"https://example.invalid/a","summary":"S","content":"page text"}]}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong()); exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:" + server.address.port
            val config = temporary.newFolder("search-config")
            val integrations = IntegrationConfig(File(config, "integrations.json"), { it }, { it })
            fun search(settings: AppSettings): ChatTool {
                var found: ChatTool? = null
                SuperAgentTools(integrations, FixtureToolPlugins(config)) { settings }.registerNativeTools(object : CompanyToolCatalog {
                    override fun registerHostedTool(tool: ChatTool, origin: String, repeatable: Boolean, enabled: () -> Boolean) {
                        if (tool.spec.name == "web_search") found = tool
                    }
                }, CancelSignal())
                return checkNotNull(found)
            }
            fun withModelKey(key: String): AppSettings {
                val api = com.mindtravel.reduction.runtime.api.settings.ModelApi(base, "deepseek-flash", key)
                val profile = com.mindtravel.reduction.runtime.api.settings.RoleModelProfile("deepseek", mapOf("deepseek" to api))
                return AppSettings(roleModels = com.mindtravel.reduction.runtime.api.settings.RoleModels(profile, profile, profile))
            }
            // SC03: nothing configured anywhere.
            val refused = runCatching { search(withModelKey("")).execute("{\"query\":\"q\"}") }.exceptionOrNull()
            assertTrue("expected a not-configured refusal, got $refused", refused?.message.orEmpty().contains("模型密钥"))
            assertTrue(seen.isEmpty())
            // SC01: the model key and address.
            val text = search(withModelKey("model-key")).execute("{\"query\":\"q\"}")
            assertTrue(text, text.contains("正文：\npage text"))
            assertTrue(seen.toString(), seen.single() == ("/v1/tools/search" to "Bearer model-key"))
            // SC02: a search key saved on its own takes its place.
            integrations.localApiSettings(JSONObject().put("id", "search").put("action", "save").put("revision", 0)
                .put("endpoint", base).put("credentialAction", "replace").put("credential", "own-search-key"))
            search(withModelKey("model-key")).execute("{\"query\":\"q\"}")
            assertTrue(seen.toString(), seen.last() == ("/v1/tools/search" to "Bearer own-search-key"))
        } finally { server.stop(0) }
    }
}
