package com.mindtravel.reduction.runtime.permissions.workflow

import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrantSource
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkflowPolicyTest {
    @get:Rule val temporary = TemporaryFolder()

    @After fun restoreBundledPolicy() = WorkflowPolicy.useConfig(temporary.newFolder("bundled-policy"))

    private fun config(): File = temporary.newFolder("config")
    private fun workflow(config: File): File = File(config, "workflow").apply { mkdirs() }

    /** Verbatim tools.json from a 1.0.159 installation: the roles are still chief and staff. */
    private val previousReleaseTools = """
        {
          "assistant": ["delegate_task"],
          "chief": [],
          "staff": ["web_search", "github_repository", "calculator", "arxiv_pdf", "alphaxiv_discover"],
          "windowsApiStaff": ["powershell", "zhihu_cli"],
          "windowsCodexStaff": ["zhihu_cli"],
          "personal": ["card", "arxiv_pdf", "alphaxiv_discover", "read_selected_materials", "organize_cards"]
        }
    """.trimIndent()

    @Test fun previousReleaseToolsLoadThroughTheRetiredRoleAliases() {
        val config = config()
        File(workflow(config), "tools.json").writeText(previousReleaseTools)

        WorkflowPolicy.useConfig(config)

        // 1.0.159 seeded chief with an empty list; that is a valid override, so orchestrator keeps no tools.
        assertFalse(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "github_repository"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "calculator"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "arxiv_pdf"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "alphaxiv_discover"))
        assertFalse(WorkflowPolicy.allows(WorkflowRole.WORKER, "read"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.PERSONAL, "card"))
    }

    @Test fun aNewRoleNameWinsOverItsRetiredAlias() {
        val config = config()
        File(workflow(config), "tools.json").writeText(
            """{"chief":[],"orchestrator":["web_search"],"staff":["calculator"],"worker":["github_repository"]}""")

        WorkflowPolicy.useConfig(config)

        assertTrue(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "github_repository"))
        assertFalse(WorkflowPolicy.allows(WorkflowRole.WORKER, "calculator"))
    }

    @Test fun unknownAndMissingRolesAndUnsupportedToolsFallBackPerRole() {
        val config = config()
        File(workflow(config), "tools.json").writeText("""
            {
              "futureRole": ["anything"],
              "orchestrator": ["web_search", "read"],
              "assistant": []
            }
        """.trimIndent())

        WorkflowPolicy.useConfig(config)

        assertTrue(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
        assertFalse(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "read"))
        // A missing role uses the bundled list.
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WINDOWS_API, "powershell"))
        assertFalse(WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task"))
    }

    @Test fun invalidJsonFallsBackToBundledTools() {
        val config = config()
        File(workflow(config), "tools.json").writeText("{ not json")

        WorkflowPolicy.useConfig(config)

        assertTrue(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "web_search"))
    }

    @Test fun emptyFileFallsBackToBundledTools() {
        val config = config()
        File(workflow(config), "tools.json").writeText("")

        WorkflowPolicy.useConfig(config)

        assertTrue(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "web_search"))
    }

    @Test fun aMissingConfigCreatesNothingOnDisk() {
        val config = config()

        WorkflowPolicy.useConfig(config)

        assertFalse(File(config, "workflow").exists())
        assertTrue(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
    }

    @Test fun useConfigLeavesTheUsersFilesByteForByte() {
        val config = config()
        val tools = File(workflow(config), "tools.json").apply { writeText(previousReleaseTools) }
        val workspaces = File(workflow(config), "workspaces.json").apply {
            writeText("""{"personal":{"profile":"personal","card":["read","deliver","edit"],"usePersonalCards":true}}""")
        }
        val beforeTools = tools.readBytes()
        val beforeWorkspaces = workspaces.readBytes()

        WorkflowPolicy.useConfig(config)

        assertArrayEquals(beforeTools, tools.readBytes())
        assertArrayEquals(beforeWorkspaces, workspaces.readBytes())
    }

    @Test fun anInvalidWorkspaceRowIsSkippedAndTheRestAreKept() {
        val config = config()
        File(workflow(config), "workspaces.json").writeText("""
            {
              "实验室": {"card": ["read", "deliver"]},
              "broken": {"denyTools": ["read_workspace"]}
            }
        """.trimIndent())

        WorkflowPolicy.useConfig(config)

        val moved = WorkflowPolicy.workspace("实验室")
        assertTrue(moved.permits("read", "任意卡"))
        assertFalse(WorkflowPolicy.workspace("broken").personal)
        assertEquals(WorkspaceGrant(), WorkflowPolicy.workspace("broken"))
    }

    @Test fun anInvalidPersonalRowFallsBackToTheBundledPersonalRow() {
        val assignments = temporary.newFile("workspaces.json").apply {
            writeText("""{"实验室":{"card":["read"]},"personal":{"profile":"personal","card":["read_workspace"]}}""")
        }
        val bundledPersonal = WorkspaceGrant(personal = true, usePersonalCards = true,
            card = setOf("read", "edit", "deliver"))
        val source = WorkspaceGrantSource(assignments, mapOf("personal" to bundledPersonal))

        assertEquals(bundledPersonal, source.forProject("personal"))
        assertTrue(source.forProject("实验室").permits("read", "任意卡"))
    }

    @Test fun aBadWorkspaceFileFallsBackToBundledGrants() {
        val assignments = temporary.newFile("workspaces.json").apply { writeText("not json") }
        val bundled = mapOf("personal" to WorkspaceGrant(personal = true))
        val source = WorkspaceGrantSource(assignments, bundled)

        assertEquals(bundled.getValue("personal"), source.forProject("personal"))
    }

    @Test fun parseSkipsInvalidRowsInsteadOfAbortingTheFile() {
        val parsed = WorkspaceGrant.parse(JSONObject()
            .put("valid", JSONObject().put("card", org.json.JSONArray(listOf("read"))))
            .put("invalid", JSONObject().put("denyTools", org.json.JSONArray(listOf("read_workspace")))))

        assertTrue(parsed.getValue("valid").permits("read", "任意卡"))
        assertFalse(parsed.containsKey("invalid"))
    }
}
