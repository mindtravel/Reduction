package com.mindtravel.reduction.runtime.permissions.workflow

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrantSource
import com.mindtravel.reduction.runtime.api.io.UserFileUnreadable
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

    @Test fun anOldToolsFileIsIgnoredWithOneLogLineAndDoesNotStopStartup() {
        val config = config()
        File(workflow(config), "tools.json").writeText("""{"worker":["shell"],"orchestrator":[]}""")
        val before = Logs.since(0).second

        WorkflowPolicy.useConfig(config)

        val added = Logs.since(before).first
        assertTrue(added.toString(), added.any { it.contains("tools.json 已不再使用") })
        // Workspaces still load; the retired tool list has no effect at all.
        assertFalse(File(config, "workflow/workspaces.json").exists())
    }

    @Test fun anInvalidToolsFileNoLongerRefusesTheWholeConfig() {
        val config = config()
        File(workflow(config), "tools.json").writeText("{ not json")

        WorkflowPolicy.useConfig(config)

        assertTrue(WorkflowPolicy.workspace("任意").permitsTool("read"))
    }

    @Test fun useConfigLeavesTheUsersFilesByteForByte() {
        val config = config()
        val tools = File(workflow(config), "tools.json").apply { writeText("""{"worker":["shell"]}""") }
        val workspaces = File(workflow(config), "workspaces.json").apply {
            writeText("""{"personal":{"profile":"personal","card":["read","deliver","edit"],"usePersonalCards":true}}""")
        }
        val beforeTools = tools.readBytes()
        val beforeWorkspaces = workspaces.readBytes()

        WorkflowPolicy.useConfig(config)

        assertArrayEquals(beforeTools, tools.readBytes())
        assertArrayEquals(beforeWorkspaces, workspaces.readBytes())
    }

    @Test fun anInvalidWorkspaceRowRefusesTheWholeFile() {
        val config = config()
        File(workflow(config), "workspaces.json").writeText("""
            {
              "实验室": {"card": ["read", "deliver"]},
              "broken": {"denyTools": ["read_workspace"]}
            }
        """.trimIndent())

        WorkflowPolicy.useConfig(config)

        val valid = runCatching { WorkflowPolicy.workspace("实验室") }
        val invalid = runCatching { WorkflowPolicy.workspace("broken") }
        assertTrue(valid.exceptionOrNull() is IllegalArgumentException)
        assertTrue(invalid.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun anInvalidPersonalRowRefusesTheWholeFile() {
        val assignments = temporary.newFile("workspaces.json").apply {
            writeText("""{"实验室":{"card":["read"]},"personal":{"profile":"personal","card":["read_workspace"]}}""")
        }
        val bundledPersonal = WorkspaceGrant(personal = true,
            card = setOf("read", "edit", "deliver"))
        val source = WorkspaceGrantSource(assignments, mapOf("personal" to bundledPersonal))

        val personal = runCatching { source.forProject("personal") }
        val other = runCatching { source.forProject("实验室") }
        assertTrue(personal.exceptionOrNull() is IllegalArgumentException)
        assertTrue(other.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun aBadWorkspaceFileIsRefusedInsteadOfFallingBackToBundledGrants() {
        val assignments = temporary.newFile("workspaces.json").apply { writeText("not json") }
        val bundled = mapOf("personal" to WorkspaceGrant(personal = true))
        val source = WorkspaceGrantSource(assignments, bundled)

        val failure = runCatching { source.forProject("personal") }
        assertTrue(failure.exceptionOrNull() is UserFileUnreadable)
    }

    @Test fun cardGrantKeepsDeclaredEditForAnyWorkspace() {
        val config = config()
        File(workflow(config), "workspaces.json").writeText("""
            {
              "personal": {"profile": "personal", "card": ["read", "edit", "deliver"]},
              "research": {"card": ["read", "edit", "deliver"], "cardNames": ["研究/结果"]}
            }
        """.trimIndent())

        WorkflowPolicy.useConfig(config)

        assertTrue("edit" in WorkflowPolicy.cardGrant("personal").card)
        val research = WorkflowPolicy.cardGrant("research")
        assertTrue("edit" in research.card)
        assertEquals(setOf("研究/结果"), research.cardNames)
    }

    @Test fun parseSkipsInvalidRowsInsteadOfAbortingTheFile() {
        val parsed = WorkspaceGrant.parse(JSONObject()
            .put("valid", JSONObject().put("card", org.json.JSONArray(listOf("read"))))
            .put("invalid", JSONObject().put("denyTools", org.json.JSONArray(listOf("read_workspace")))))

        assertTrue(parsed.getValue("valid").permits("read", "任意卡"))
        assertFalse(parsed.containsKey("invalid"))
    }

    private fun repositoryRoot(): File =
        generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle.kts").isFile }

    private fun previousReleaseConfig(): File =
        File(repositoryRoot(), "dev/checks/integration/desktop-wsl/test/resources/previous-release-config/1.0.159")

    @Test fun thePreviousReleaseWorkspacesSampleKeepsItsGrants() {
        WorkflowPolicy.useConfig(previousReleaseConfig())

        val personal = WorkflowPolicy.workspace("personal")
        assertEquals(WorkspaceGrant(personal = true, card = setOf("read", "deliver", "export", "edit")), personal)

        val lab = WorkflowPolicy.workspace("实验室")
        assertEquals(WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"),
            cardNames = setOf("实验室/报销/硬盘报销核对")), lab)
    }

    @Test fun theRetiredUsePersonalCardsKeyStillParsesToTheSameGrants() {
        val file = File(previousReleaseConfig(), "workflow/workspaces.json")
        val document = requireNotNull(WorkspaceGrant.declaration.readDocument(file))
        val parsed = WorkspaceGrant.declaration.parseEntries(document)

        assertEquals(WorkspaceGrant(personal = true, card = setOf("read", "deliver", "export", "edit")),
            parsed.getValue("personal"))
        assertEquals(WorkspaceGrant(personal = true, card = setOf("read", "edit", "deliver"),
            cardNames = setOf("实验室/报销/硬盘报销核对")), parsed.getValue("实验室"))
    }
}
