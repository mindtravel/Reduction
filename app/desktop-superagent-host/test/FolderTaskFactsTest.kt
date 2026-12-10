package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.ChatGateway
import com.mindtravel.reduction.runtime.model.ChatRequest
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.DriverManager

/**
 * docs/plugin/standard/tasks.md, "文件夹任务事实": the harness-neutral interface returns exactly
 * the `taskCounts` object each `workspaces()` row carries, before and after any engine starts.
 */
class FolderTaskFactsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun platform(root: File): CompanyPlatform = object : CompanyPlatform {
        override val windows = false
        override val configDir = File(root, "config").apply { mkdirs() }
        override fun localPath(path: String) = File(path)
        override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) = arguments
        override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
        override val cardProgramDirectory: File get() = File(root, "program")
        override val cardPageSlicer = object : CardPageSlicer {
            override fun pageCount(file: File) = 1
            override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = if (page == 1) file.readBytes() else null
        }
        override fun python(script: String, useConfiguredReader: Boolean): Process = error("no python in this test")
        override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
        override fun openFolder(folder: File) = Unit
        override fun startLinuxWorkspaceScope(bootstrap: String): Process = error("no shell in this test")
        override fun workspaceSupervisor(): WorkspaceCommandSupervisor = error("no shell in this test")
    }

    private inner class Fixture : AutoCloseable {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val workspace = folder.newFolder("workspace")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val cards = CardRepository(store, File(data, "card-cache"))
        val settings = AppSettings(agentDirectories = listOf(AgentDirectory(workspace.path, true, projectId = "personal")))
        val owner = DesktopSuperAgent(
            data, config, { settings }, Any(), store, cards, desktopPublicPrivacy(),
            object : ChatGateway {
                override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("no model in this test")
            },
            CardSources(File(config, "mounts.json")),
            DiagnosticLog(File(data, "diagnostics"), "folder-task-facts", freeSpace = { Long.MAX_VALUE }),
            { error("no conversation in this test") }, { error("no history in this test") },
            object : DesktopPeerAuthority {
                override fun current(): String? = null
                override fun <T> withCurrent(action: (String?) -> T): T = action(null)
            },
            {}, platform(workspace)
        )

        /** Register the binding the same way the directory does, then find its future task store. */
        fun ticketDatabase(): File {
            owner.workspaces()
            val registry = File(data, "native-runtime/workspace-bindings.sqlite3")
            val stateDirectory = DriverManager.getConnection("jdbc:sqlite:" + registry.absolutePath).use { connection ->
                connection.prepareStatement("SELECT state_directory FROM native_workspace_machine WHERE library=? AND project='personal'").use { select ->
                    select.setString(1, store.libraryId.value)
                    select.executeQuery().use { rows ->
                        check(rows.next()) { "The personal binding was not registered" }
                        rows.getString(1)
                    }
                }
            }
            return File(File(File(data, "native-runtime/superagent-workspaces"), stateDirectory), "orchestrator.sqlite")
        }

        override fun close() = owner.close()
    }

    private fun File.createTicketDatabase(tickets: List<String> = emptyList()): File {
        parentFile.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:" + absolutePath).use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE ticket(value TEXT NOT NULL, " +
                    "open INTEGER AS (CASE WHEN json_extract(value, '$.ended') IS NULL THEN 1 END))")
            }
            connection.prepareStatement("INSERT INTO ticket(value) VALUES(?)").use { insert ->
                for (ticket in tickets) { insert.setString(1, ticket); insert.executeUpdate() }
            }
        }
        return this
    }

    private fun allCounts(counts: JSONObject) =
        listOf("succeeded", "inProgress", "waiting", "interrupted").map(counts::getInt)

    private fun assertAgreesWithWorkspaces(owner: DesktopSuperAgent) {
        val row = owner.workspaces().getJSONArray("workspaces")
            .let { rows -> (0 until rows.length()).map { rows.getJSONObject(it) } }
            .single { it.getString("project") == "personal" }
        assertEquals("the interface must return the same counts the folder row carries",
            row.getJSONObject("taskCounts").toString(), owner.taskCounts("personal").toString())
    }

    @Test fun unopenedWorkspaceReportsZerosAndDoesNotCreateTheDatabase() {
        Fixture().use { fixture ->
            val counts = fixture.owner.taskCounts("personal")
            assertEquals(listOf(0, 0, 0, 0), allCounts(counts))
            assertEquals(setOf("succeeded", "inProgress", "waiting", "interrupted"), counts.keySet())
            assertAgreesWithWorkspaces(fixture.owner)
            assertFalse(fixture.ticketDatabase().exists())
        }
    }

    @Test fun emptyDatabaseReportsZeros() {
        Fixture().use { fixture ->
            fixture.ticketDatabase().createTicketDatabase()
            assertEquals(listOf(0, 0, 0, 0), allCounts(fixture.owner.taskCounts("personal")))
            assertAgreesWithWorkspaces(fixture.owner)
        }
    }

    @Test fun oneTicketInEachCategoryMatchesTheFolderRow() {
        Fixture().use { fixture ->
            fixture.ticketDatabase().createTicketDatabase(listOf(
                """{"ended":{"outcome":"completed"}}""",
                """{"assignments":[{"state":"running"}]}""",
                """{"attention":{"question":"Which file?"},"assignments":[{"state":"pending"}]}""",
                """{"assignments":[{"report":{"state":"failed"}}]}"""
            ))
            assertEquals(listOf(1, 1, 1, 1), allCounts(fixture.owner.taskCounts("personal")))
            assertAgreesWithWorkspaces(fixture.owner)
        }
    }
}
