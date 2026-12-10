package com.mindtravel.reduction.runtime.permissions.workflow

import com.mindtravel.reduction.runtime.permissions.WorkflowPolicy
import com.mindtravel.reduction.runtime.permissions.WorkflowRole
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

    /** 1.0.159 tools.json shape: the roles are still chief and staff; the removed material entry is dropped. */
    private val previousReleaseTools = """
        {
          "assistant": ["delegate_task"],
          "chief": [],
          "staff": ["web_search", "github_repository", "calculator", "arxiv_pdf", "alphaxiv_discover"],
          "windowsApiStaff": ["powershell", "zhihu_cli"],
          "windowsCodexStaff": ["zhihu_cli"],
          "personal": ["card", "arxiv_pdf", "alphaxiv_discover", "organize_cards"]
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

    @Test fun currentWorkerKeysWinOverTheRetiredStaffKeys() {
        val config = config()
        File(workflow(config), "tools.json").writeText(
            """{"windowsApiStaff":["powershell"],"windowsApiWorker":["zhihu_cli"],""" +
                """"windowsCodexWorker":["zhihu_cli"]}""")

        WorkflowPolicy.useConfig(config)

        assertTrue(WorkflowPolicy.allows(WorkflowRole.WINDOWS_API, "zhihu_cli"))
        assertFalse(WorkflowPolicy.allows(WorkflowRole.WINDOWS_API, "powershell"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WINDOWS_CODEX, "zhihu_cli"))
    }

    @Test fun aMissingRoleUsesItsBundledListAndUnsupportedToolsAreDropped() {
        val config = config()
        File(workflow(config), "tools.json").writeText("""
            {
              "orchestrator": ["web_search", "read"],
              "assistant": []
            }
        """.trimIndent())

        WorkflowPolicy.useConfig(config)

        assertTrue(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
        assertFalse(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "read"))
        // A missing role uses the bundled list.
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WORKER, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.WINDOWS_API, "zhihu_cli"))
        assertFalse(WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task"))
    }

    // Decided 2026-12-10: no compatibility with roles this version does not know. A file that
    // names one is refused whole, like any other malformed permission file.
    @Test fun aRoleThisVersionDoesNotKnowRefusesTheWholeFile() {
        val config = config()
        File(workflow(config), "tools.json").writeText("""
            {
              "futureRole": ["anything"],
              "orchestrator": ["web_search"]
            }
        """.trimIndent())

        val failure = runCatching { WorkflowPolicy.useConfig(config) }

        assertTrue(failure.exceptionOrNull() is IllegalArgumentException)
    }

    @Test fun invalidJsonIsRefusedInsteadOfFallingBackToBundledTools() {
        val config = config()
        File(workflow(config), "tools.json").writeText("{ not json")

        val failure = runCatching { WorkflowPolicy.useConfig(config) }

        assertEquals("tools.json 无法读取，拒绝回退到内置工具", (failure.exceptionOrNull() as IllegalStateException).message)
    }

    @Test fun emptyFileIsRefusedInsteadOfFallingBackToBundledTools() {
        val config = config()
        File(workflow(config), "tools.json").writeText("")

        val failure = runCatching { WorkflowPolicy.useConfig(config) }

        assertEquals("tools.json 无法读取，拒绝回退到内置工具", (failure.exceptionOrNull() as IllegalStateException).message)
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

    @Test fun thePreviousReleaseToolsSampleKeepsItsWorkerAndOrchestratorContent() {
        WorkflowPolicy.useConfig(previousReleaseConfig())

        val expectedWorker = setOf(
            "web_search", "github_repository", "calculator", "arxiv_pdf", "alphaxiv_discover"
        )
        assertEquals(expectedWorker, WorkflowRole.WORKER.supported.filter { WorkflowPolicy.allows(WorkflowRole.WORKER, it) }.toSet())
        assertEquals(emptySet<String>(),
            WorkflowRole.ORCHESTRATOR.supported.filter { WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, it) }.toSet())
        assertFalse(WorkflowPolicy.allows(WorkflowRole.ORCHESTRATOR, "web_search"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.ASSISTANT, "delegate_task"))
        assertTrue(WorkflowPolicy.allows(WorkflowRole.PERSONAL, "card"))
    }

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
