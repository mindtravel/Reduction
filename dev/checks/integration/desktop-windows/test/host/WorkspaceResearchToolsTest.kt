package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.app.desktop.registerWorkspaceTools
import com.mindtravel.reduction.app.desktop.ToolPlugins

import com.mindtravel.reduction.workspace.tools.*

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.runtime.permissions.grants.WorkspaceGrant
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
        val search = com.mindtravel.reduction.tool.search.WebSearchTool { emptyList() }
        plugins.registerWorkspaceTools(tools, CancelSignal(), com.mindtravel.reduction.tool.search.BoundWorkspaceSearchTool(search, "test") { true }) { settings }
        assertTrue(tools.tools.any { it.spec.name == "web_search" })
        assertTrue(tools.tools.any { it.spec.name == "github_repository" })
        assertFalse(tools.tools.any { it.spec.name == "shell" })
        settings = settings.copy(webSearchEnabled = false)
        assertTrue(tools.tools.any { it.spec.name == "github_repository" })
        assertThrows(RuntimeException::class.java) { tools.authorize("github_repository", JSONObject()) }
        settings = settings.copy(webSearchEnabled = true)
        grant = grant.copy(denyTools = grant.denyTools + "github_repository")
        assertTrue(tools.tools.any { it.spec.name == "github_repository" })
        assertThrows(RuntimeException::class.java) { tools.invoke("github_repository", JSONObject()) }
    }

    @Test fun installedSearchKeepsItsSchemaWhenItsCredentialIsMissing() {
        val plugins = ToolPlugins(temporary.newFolder("profile"))
        val settings = AppSettings(webSearchEnabled = true)
        val tools = WorkspaceTools({ WorkspaceGrant() }) {}
        plugins.registerWorkspaceTools(tools, CancelSignal(), null) { settings }
        assertTrue(tools.tools.any { it.spec.name == "web_search" })
        val denied = assertThrows(com.mindtravel.reduction.core.tool.ToolProblem::class.java) {
            tools.invoke("web_search", JSONObject().put("query", "unused"))
        }
        assertEquals("not_configured", denied.code)
    }
}

