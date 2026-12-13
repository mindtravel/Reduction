package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.TestDesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.TestCompanyPlatform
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

    private fun platform(root: File): CompanyPlatform = TestCompanyPlatform(root)

    private inner class Fixture : AutoCloseable {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val workspace = folder.newFolder("workspace")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val cards = CardRepository(store, File(data, "card-cache"))
        val settings = AppSettings()
        val owner = DesktopSuperAgent(
            authority = DesktopHostAuthority({ settings }, Any(), TestDesktopPeerAuthority()),
            conversations = DesktopHostConversations(
                TestChatGateway { _, _ -> error("no model in this test") },
                BetaConversationRelay(conversation = { error("no conversation in this test") }),
            ),
            storage = DesktopHostStorage(data, config, store, cards, desktopPublicPrivacy(),
                CardSources(File(config, "mounts.json"))),
            diagnostics = DesktopHostDiagnostics(
                DiagnosticLog(File(data, "diagnostics"), "folder-task-facts", freeSpace = { Long.MAX_VALUE }), {}),
            execution = DesktopHostExecution(platform(workspace)),
        )

        /** The one global runtime's task store. */
        fun ticketDatabase(): File {
            owner.workspaces()
            return File(File(data, "native-runtime/superagent-beta"), "orchestrator.sqlite")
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
            .single { it.getString("project") == "beta" }
        assertEquals("the interface must return the same counts the folder row carries",
            row.getJSONObject("taskCounts").toString(), owner.taskCounts("beta").toString())
    }

    @Test fun unopenedWorkspaceReportsZerosAndDoesNotCreateTheDatabase() {
        Fixture().use { fixture ->
            val counts = fixture.owner.taskCounts("beta")
            assertEquals(listOf(0, 0, 0, 0), allCounts(counts))
            assertEquals(setOf("succeeded", "inProgress", "waiting", "interrupted"), counts.keySet())
            assertAgreesWithWorkspaces(fixture.owner)
            assertFalse(fixture.ticketDatabase().exists())
        }
    }

    @Test fun emptyDatabaseReportsZeros() {
        Fixture().use { fixture ->
            fixture.ticketDatabase().createTicketDatabase()
            assertEquals(listOf(0, 0, 0, 0), allCounts(fixture.owner.taskCounts("beta")))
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
            assertEquals(listOf(1, 1, 1, 1), allCounts(fixture.owner.taskCounts("beta")))
            assertAgreesWithWorkspaces(fixture.owner)
        }
    }

    @Test fun waitingListAndCountComeFromTheSameDirectoryResponse() {
        Fixture().use { fixture ->
            fixture.ticketDatabase().createTicketDatabase(listOf(
                """{"id":"a","title":"A","attention":{"question":"QA"},"assignments":[{"state":"pending"}]}""",
                """{"id":"b","title":"B","attention":{"question":"QB"},"assignments":[{"state":"pending"}]}""",
                """{"id":"c","title":"C","attention":{"question":"ended"},"ended":{"outcome":"completed"}}"""
            ))
            val row = fixture.owner.workspaces().getJSONArray("workspaces")
                .let { rows -> (0 until rows.length()).map { rows.getJSONObject(it) } }
                .single { it.getString("project") == "beta" }
            val waiting = row.getJSONArray("waiting")
            assertEquals(row.getJSONObject("taskCounts").getInt("waiting"), waiting.length())
            assertEquals(2, waiting.length())
            assertEquals(setOf("a", "b"), (0 until waiting.length()).map { waiting.getJSONObject(it).getString("ticket_id") }.toSet())
            assertAgreesWithWorkspaces(fixture.owner)
        }
    }
}
