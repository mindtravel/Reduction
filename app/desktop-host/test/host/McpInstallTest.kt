package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.plugin.standard.settings.LibrarySettings
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class McpInstallTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun createPlugins(mode: () -> String, nodePresent: Boolean = true): Pair<ToolPlugins, MutableList<String>> {
        val root = temporary.newFolder()
        val home = File(root, "install").apply { mkdirs() }
        val accounts = File(root, "accounts").apply { mkdirs() }
        val node = File(root, "node/node.exe").apply { parentFile.mkdirs(); writeText("fixture") }
        if (nodePresent) {
            File(root, "node/npm.cmd").writeText("fixture")
            File(home, "node_modules/@modelcontextprotocol/sdk").mkdirs()
        }
        val trace = mutableListOf<String>()
        val desktop = DesktopMcp(
            home = home, accountRoot = accounts, node = if (nodePresent) node else null,
            env = mapOf("PATH" to "")
        ) { command, _, _ ->
            val manifest = File(command[command.indexOf("-ManifestPath") + 1])
            val selection = mode()
            if (selection == "failed") {
                1 to """{"ok":false,"code":"download_failed"}"""
            } else {
                val assets = JSONObject(manifest.readText()).optJSONArray("assets")
                if (assets != null) for (i in 0 until assets.length()) {
                    val path = File(assets.getJSONObject(i).getString("path"))
                    path.parentFile.mkdirs()
                    path.writeText("fixture")
                }
                File(home, "node_modules/@modelcontextprotocol/sdk/package.json").apply {
                    parentFile.mkdirs(); writeText("{}")
                }
                for (module in listOf("@modelcontextprotocol/server-everything", "@softeria/ms-365-mcp-server")) {
                    File(home, "node_modules/$module/package.json").apply { parentFile.mkdirs(); writeText("{}") }
                }
                0 to """{"ok":true,"state":"installed"}"""
            }
        }
        return ToolPlugins(root, desktop) to trace
    }

    @Test fun installationStatesComeFromHostReceiptsAndStorage() {
        var mode = "failed"
        val (plugins, trace) = createPlugins({ mode })
        val before = plugins.settings(JSONObject()).getJSONArray("plugins").let { rows ->
            (0 until rows.length()).map(rows::getJSONObject)
        }
        val row = before.single { it.getString("id") == "mcp-xhs" }
        assertFalse(row.getBoolean("installed"))
        assertFalse(row.getBoolean("enabled"))

        trace += "I01=Installing"
        val failure = runCatching { plugins.settings(JSONObject().put("action", "install-mcp").put("id", "mcp-xhs")) }
        assertTrue(failure.isFailure)
        trace += "I04=Failed"
        val afterFailure = plugins.settings(JSONObject()).getJSONArray("plugins").let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == "mcp-xhs" }
        }
        assertFalse(afterFailure.getBoolean("installed"))

        mode = "ok"
        trace += "I05=Installing"
        val installed = plugins.settings(JSONObject().put("action", "install-mcp").put("id", "mcp-xhs"))
        val xhs = installed.getJSONArray("plugins").let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == "mcp-xhs" }
        }
        assertTrue(xhs.getBoolean("installed"))
        assertTrue(xhs.getBoolean("enabled"))
        trace += "I02=Installed"
        println("INSTALL_TRACE " + trace.joinToString(" "))
    }

    @Test fun installedComputerUseIsNotSelectedUntilTheUserClicksIt() {
        val root = temporary.newFolder()
        val home = File(root, "install").apply { mkdirs() }
        val accounts = File(root, "accounts").apply { mkdirs() }
        val draft = File(root, "draft").apply { mkdirs() }
        val node = File(root, "node/node.exe").apply { parentFile.mkdirs(); writeText("fixture") }
        File(home, "mcp.mjs").writeText("fixture")
        File(home, "node_modules/@modelcontextprotocol/sdk/package.json").apply { parentFile.mkdirs(); writeText("{}") }
        File(root, "Reduction-tools/cua-driver/bin/cua-driver.exe").apply {
            parentFile.mkdirs(); writeText("fixture"); setExecutable(true)
        }
        val desktop = DesktopMcp(home = home, accountRoot = accounts, node = node, draft = draft)
        fun row(plugins: ToolPlugins) = plugins.settings(JSONObject()).getJSONArray("plugins").let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == "mcp-cua" }
        }
        val plugins = ToolPlugins(root, desktop)
        val data = File(root, "data").apply { mkdirs() }
        plugins.bindLibrary(LibrarySettings(PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))))
        val before = row(plugins)
        assertTrue(before.getBoolean("installed"))
        assertFalse("installed computer use waits for the user to select it", before.getBoolean("enabled"))
        assertFalse(plugins.permits("list_windows"))
        assertTrue("unselected computer use exposes no tool group", plugins.toolGroupsIn("computer-use").isEmpty())
        plugins.settings(JSONObject().put("id", "mcp-cua").put("enabled", true))
        assertTrue(row(plugins).getBoolean("enabled"))
        assertTrue(plugins.permits("list_windows"))
        assertEquals(setOf("mcp.cua.read", "mcp.cua.mutate"), plugins.toolGroupsIn("computer-use"))
        assertEquals("computer-use", plugins.settings(JSONObject()).getJSONArray("plugins").let { rows ->
            (0 until rows.length()).map(rows::getJSONObject).single { it.getString("id") == "mcp-cua" }.getString("exclusiveGroup")
        })
        val reopened = ToolPlugins(root, DesktopMcp(home = home, accountRoot = accounts, node = node, draft = draft))
        reopened.bindLibrary(LibrarySettings(PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))))
        assertTrue("the user's selection survives reopening", row(reopened).getBoolean("enabled"))
        assertTrue(reopened.permits("set_window_frame"))
        val local = reopened.assistantTools(
            com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure.LOCAL
        )
        val names = local.registry.specs().map { it.name }.toSet()
        assertTrue("main-side local tool binding gets the selected MCP tool: $names",
            names.containsAll(setOf("list_windows", "get_window_state", "set_window_frame")))
    }

    @Test fun missingNodeNamesTheOfficialDownloadWithoutTryingWsl() {
        val (plugins, trace) = createPlugins({ "ok" }, nodePresent = false)
        trace += "I01=Installing"
        val failure = runCatching { plugins.settings(JSONObject().put("action", "install-mcp").put("id", "mcp-demo")) }
        val error = failure.exceptionOrNull() as McpInstallFailure
        assertEquals("需要安装 Node.js", error.message)
        assertEquals("https://nodejs.org/en/download", error.url)
        trace += "I03=Failed"
        println("INSTALL_TRACE " + trace.joinToString(" "))
    }
}
