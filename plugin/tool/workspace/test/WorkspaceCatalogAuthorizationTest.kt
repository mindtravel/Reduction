package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.loading.tool.CapabilityMetadata
import com.mindtravel.reduction.runtime.loading.tool.CapabilityProvider
import com.mindtravel.reduction.runtime.loading.tool.CapabilityRisk
import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceCatalogAuthorizationTest {
    @Test fun declarationsRemainStableWhileTheSameToolHandleChecksLiveAccess() {
        var grants = WorkspaceGrant()
        var configured = false
        var configurationReads = 0
        var effects = 0
        val catalog = WorkspaceTools({ grants }) {}
        val installed = object : ChatTool {
            override val spec = ToolSpec("lookup", "Lookup", "query", "Search query")
            override fun execute(argumentsJson: String): String = (++effects).toString()
        }
        catalog.registerHostedTool(installed, "provider", repeatable = true) {
            configurationReads++
            configured
        }
        val handle = catalog.tools.single()
        val declaration = installed.spec.toJson().toString()
        fun checkDeclaration() {
            assertEquals(declaration, catalog.tools.single().spec.toJson().toString())
            assertEquals("provider", catalog.origins().getString("lookup"))
        }
        checkDeclaration()
        assertEquals(0, configurationReads)
        assertEquals("permission", assertThrows(ToolProblem::class.java) { handle.execute("{}") }.code)
        assertEquals(0, effects)
        configured = true
        assertEquals("1", handle.execute("{}"))
        grants = grants.copy(denyTools = setOf("lookup"))
        checkDeclaration()
        assertEquals("permission", assertThrows(ToolProblem::class.java) { handle.execute("{}") }.code)
        assertEquals(1, effects)
    }

    @Test fun aGroupOutsideTheTicketGrantIsDenied() {
        val catalog = WorkspaceTools({ WorkspaceGrant() }, {}, {
            com.mindtravel.reduction.runtime.permissions.TicketGrant(groups = setOf("workspace.read"))
        })
        val read = object : ChatTool {
            override val metadata = CapabilityMetadata(risk = CapabilityRisk.READ, provider = CapabilityProvider.WORKSPACE)
            override val spec = ToolSpec("read", "read", "query", "Read a file")
            override fun execute(argumentsJson: String) = "read"
        }
        val write = object : ChatTool {
            override val metadata = CapabilityMetadata(risk = CapabilityRisk.MUTATE, provider = CapabilityProvider.WORKSPACE)
            override val spec = ToolSpec("write_file", "write", "query", "Write a file")
            override fun execute(argumentsJson: String) = "wrote"
        }
        catalog.registerHostedTool(read, "workspace", repeatable = true) { true }
        catalog.registerHostedTool(write, "workspace", repeatable = true) { true }

        assertEquals(listOf("read"), catalog.enabled(listOf("read", "write_file")).toList())
        assertEquals("permission", assertThrows(ToolProblem::class.java) { catalog.requireEnabled("write_file") }.code)
        val guarded = catalog.tools.first { it.spec.name == "write_file" }
        assertEquals("permission", assertThrows(ToolProblem::class.java) { guarded.execute("{}") }.code)
        assertEquals("read", catalog.tools.first { it.spec.name == "read" }.execute("{}"))
    }

    /**
     * Listing the usable tools reads the workspace's state once, however many tools there are.
     * Beta 1.0.163 checked each tool separately on every listing: every check reread the binding
     * and the grant, a worker's step listed the tools several times, and workers appeared stuck.
     */
    @Test fun listingTheUsableToolsReadsTheWorkspaceStateOnce() {
        var stateReads = 0
        var grantReads = 0
        var grants = WorkspaceGrant()
        val catalog = WorkspaceTools({ grantReads++; grants }) { stateReads++ }
        val names = (1..12).map { "tool$it" }
        for (name in names) catalog.registerHostedTool(object : ChatTool {
            override val spec = ToolSpec(name, name, "query", "Search query")
            override fun execute(argumentsJson: String) = name
        }, "provider", repeatable = true) { name != "tool7" }
        stateReads = 0; grantReads = 0

        val usable = catalog.enabled(names)

        assertEquals("one reading of whether the work is still current", 1, stateReads)
        assertEquals("one reading of the grant", 1, grantReads)
        assertEquals("a tool its configuration switches off is not usable", names - "tool7", usable.toList())

        grants = grants.copy(denyTools = setOf("tool3"))
        assertEquals(names - "tool7" - "tool3", catalog.enabled(names).toList())
        assertEquals("a name nobody registered is not usable", emptySet<String>(), catalog.enabled(listOf("absent")))

        // Listing and calling agree: what is listed can be called, what is not listed is refused.
        for (name in names) {
            val listed = name in catalog.enabled(names)
            val callable = runCatching { catalog.requireEnabled(name) }.isSuccess
            assertEquals(name, listed, callable)
        }
    }
}
