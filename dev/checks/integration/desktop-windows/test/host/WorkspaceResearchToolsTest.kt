package com.mindtravel.reduction.checks.desktopwindows.host

import com.mindtravel.reduction.app.desktopsuperagent.host.registerWorkspaceTools
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceTools

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceResearchToolsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun workerCanReadPublicRepositoriesWithoutShellAndHonorsRevocation() {
        val plugins = ToolPlugins(temporary.newFolder("profile"))
        var settings = AppSettings(webSearchEnabled = true)
        var grant = WorkspaceGrant(denyTools = setOf("shell", "bash"))
        val tools = WorkspaceTools({ grant }) {}
        val search = com.mindtravel.reduction.plugin.tool.search.WebSearchTool { emptyList() }
        plugins.registerWorkspaceTools(tools, CancelSignal(), com.mindtravel.reduction.plugin.tool.search.BoundWorkspaceSearchTool(search, "test") { true }, { settings })
        assertTrue(tools.tools.any { it.spec.name == "web_search" })
        assertTrue(tools.tools.any { it.spec.name == "github_repository" })
        assertFalse(tools.tools.any { it.spec.name == "shell" })
        settings = settings.copy(webSearchEnabled = false)
        assertTrue(tools.tools.any { it.spec.name == "github_repository" })
        // The catalogue's own permission gate is requireEnabled; ToolRegistry.authorize calls it
        // before the argument check, so a direct authorize only validates arguments.
        assertEquals("permission", assertThrows(ToolProblem::class.java) {
            tools.requireEnabled("github_repository")
        }.code)
        assertEquals("permission", assertThrows(ToolProblem::class.java) {
            tools.invoke("github_repository", JSONObject())
        }.code)
        settings = settings.copy(webSearchEnabled = true)
        grant = grant.copy(denyTools = grant.denyTools + "github_repository")
        assertTrue(tools.tools.any { it.spec.name == "github_repository" })
        assertEquals("permission", assertThrows(ToolProblem::class.java) {
            tools.invoke("github_repository", JSONObject())
        }.code)
    }

    @Test fun installedSearchKeepsItsSchemaWhenItsCredentialIsMissing() {
        val plugins = ToolPlugins(temporary.newFolder("profile"))
        val settings = AppSettings(webSearchEnabled = true)
        val tools = WorkspaceTools({ WorkspaceGrant() }) {}
        plugins.registerWorkspaceTools(tools, CancelSignal(), null, { settings })
        assertTrue(tools.tools.any { it.spec.name == "web_search" })
        val denied = assertThrows(com.mindtravel.reduction.runtime.loading.tool.ToolProblem::class.java) {
            tools.invoke("web_search", JSONObject().put("query", "unused"))
        }
        assertEquals("not_configured", denied.code)
    }
}

