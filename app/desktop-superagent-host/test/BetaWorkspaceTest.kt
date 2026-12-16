package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspacePermission

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.TestDesktopPeerAuthority
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.core.ActorRef
import com.mindtravel.reduction.plugin.harness.superagent.core.Assignment
import com.mindtravel.reduction.plugin.harness.superagent.core.Execution
import com.mindtravel.reduction.plugin.harness.superagent.core.Mandate
import com.mindtravel.reduction.plugin.harness.superagent.core.Origin
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Store
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources
import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.desktopPublicPrivacy
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.model.TestChatGateway
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.TestCompanyPlatform
import com.mindtravel.reduction.app.desktopsuperagent.superagent.desktopCommandAccess
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.sql.DriverManager

/** The beta harness adds one hidden internal workspace and keeps only its runtime open. */
class BetaWorkspaceTest {
    @get:Rule val folder = TemporaryFolder()

    private fun platform(root: File): CompanyPlatform = TestCompanyPlatform(root)

    @Test fun betaWorkspaceHidesWholeApplicationDirectoriesAndStaysInjected() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val user = folder.newFolder("user")
        File(data, "sensitive.txt").writeText("private")
        File(data, "native-runtime/superagent-beta/runtime.sqlite").apply { parentFile.mkdirs(); writeText("state") }
        val beta = DesktopBetaWorkspace(data)
        beta.prepare("beta", AppSettings())
        assertTrue(beta.root.isDirectory)
        assertEquals(File(data, "native-runtime/superagent-beta/workspace").canonicalFile, beta.root.canonicalFile)
        val settings = AppSettings(agentDirectories = listOf(AgentDirectory(user.path, WorkspacePermission.WRITE, projectId = "demo")))
        val effective = beta.effectiveSettings(settings)
        assertEquals(listOf("beta", "demo"), effective.agentDirectories.map { it.projectId })
        assertEquals(listOf("beta"), beta.managedProjects(settings))
        assertEquals(listOf("demo"), beta.listedProjects(settings))
        assertEquals(setOf("read", "deliver", "edit"), beta.defaultGrant("beta", settings).card)
        assertFalse(beta.defaultGrant("beta", settings).personal)
        assertTrue(beta.defaultGrant("demo", settings).card.isEmpty())
        val protected = beta.protectedRoots(data, config, user)
        assertEquals(listOf(data.canonicalFile, config.canonicalFile,
            File(user, ".reduction-mcp-accounts").canonicalFile), protected)
        assertTrue("the whole data directory, including its internal workspace, is protected",
            protected.contains(data.canonicalFile))
        val sibling = folder.newFolder("work-sibling")
        val work = DesktopBetaWorkspace(sibling).workRoot
        assertEquals(sibling.parentFile.canonicalFile, work.parentFile.canonicalFile)
        assertEquals(sibling.name + "-work", work.name)
        assertFalse("task work root is outside the hidden data directory",
            work.toPath().startsWith(sibling.canonicalFile.toPath()))
        assertTrue("none of the task work root parents is a protected application directory",
            generateSequence(work.parentFile) { it.parentFile }.none { it.canonicalFile in protected })
    }

    @Test fun aDataDirectoryWithoutAParentStillGetsADeterministicWorkRoot() {
        val root = File(System.getProperty("user.home"), ".local/share/reduction-work").canonicalFile
        val beta = DesktopBetaWorkspace(File(File.separator))
        assertEquals(root, beta.workRoot)
        assertFalse(beta.workRoot.toPath().startsWith(beta.stateDirectory.toPath()))
    }

    @Test fun migrationFailureStaysReadableInTheTaskDetail() {
        val data = folder.newFolder("migration-data")
        val config = folder.newFolder("migration-config")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val beta = DesktopBetaWorkspace(data)
        val id = "a".repeat(32)
        val name = "sample-${id.take(12)}"
        val oldWork = File(beta.stateDirectory, "work").apply { mkdirs() }
        val oldTask = File(oldWork, name).apply { mkdirs() }
        File(oldTask, "keep.txt").writeText("old bytes")
        val conflicting = File(beta.workRoot, "work/$name").apply { mkdirs() }
        File(conflicting, "new.txt").writeText("new bytes")
        Store(JdbcSqliteDatabase(File(beta.stateDirectory, "orchestrator.sqlite"))).use { engine ->
            engine.tickets.save(Ticket(id, "Sample", "decision",
                Mandate("explicit", "version", emptyMap(), ActorRef("assistant", "person"), "scope"),
                mutableListOf(), mutableListOf(Assignment("assignment", "running", "2026-12-01T00:00:00.000Z")),
                mutableListOf(), mutableListOf(), "2026-12-01T00:00:00.000Z", "2026-12-01T00:00:00.000Z",
                Origin("source", listOf("source")), execution = Execution(name, oldTask.path, "")))
        }
        val owner = owner(data, config, config, AppSettings(), store)
        try {
            val row = owner.read(DesktopBetaWorkspace.ID, null, 0).getJSONArray("tickets").getJSONObject(0)
            assertTrue(row.getJSONObject("migrationFailure").getString("message").isNotEmpty())
            val detail = owner.read(DesktopBetaWorkspace.ID, "ticket/$id/migration-detail", 0).getString("text")
            assertTrue(detail, detail.contains("different"))
            assertEquals("old bytes", File(oldTask, "keep.txt").readText())
            assertEquals("new bytes", File(conflicting, "new.txt").readText())
        } finally { owner.close() }
    }

    private fun ticketDatabase(file: File, values: List<String>): File {
        file.parentFile.mkdirs()
        DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
            connection.createStatement().use {
                it.execute("CREATE TABLE ticket(value TEXT NOT NULL, " +
                    "open INTEGER AS (CASE WHEN json_extract(value, '$.ended') IS NULL THEN 1 END))")
            }
            connection.prepareStatement("INSERT INTO ticket(value) VALUES(?)").use { insert ->
                for (value in values) { insert.setString(1, value); insert.executeUpdate() }
            }
        }
        return file
    }

    private fun owner(data: File, config: File, platformRoot: File, settings: AppSettings,
                      store: PersonalStore): DesktopSuperAgent = DesktopSuperAgent(
        authority = DesktopHostAuthority({ settings }, Any(), TestDesktopPeerAuthority()),
        conversations = DesktopHostConversations(
            TestChatGateway { _, _ -> error("no model in this test") },
            BetaConversationRelay(conversation = { error("no conversation in this test") }),
        ),
        storage = DesktopHostStorage(data, config, store, CardRepository(store, File(data, "card-cache")),
            desktopPublicPrivacy(), CardSources(File(config, "mounts.json"))),
        diagnostics = DesktopHostDiagnostics(
            DiagnosticLog(File(data, "diagnostics"), "beta-workspace", freeSpace = { Long.MAX_VALUE }), {}),
        execution = DesktopHostExecution(platform(platformRoot)),
    )

    private fun JSONObject.rows(): List<JSONObject> {
        val rows = getJSONArray("workspaces")
        return (0 until rows.length()).map { rows.getJSONObject(it) }
    }

    @Test fun theBetaFolderListShowsThePersonsFoldersOnceAndCountsTheOneBetaStore() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val writable = folder.newFolder("reduction")
        val readOnly = folder.newFolder("study")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory(writable.path, WorkspacePermission.WRITE, projectId = "reduction"),
            AgentDirectory(readOnly.path, WorkspacePermission.READ, projectId = "study"),
        ))
        val beta = DesktopBetaWorkspace(data)
        ticketDatabase(File(beta.stateDirectory, "orchestrator.sqlite"), listOf(
            """{"ended":{"outcome":"completed"}}""",
            """{"assignments":[{"state":"running"}]}""",
            """{"attention":{"question":"Which file?"},"assignments":[{"state":"pending"}]}""",
            """{"assignments":[{"report":{"state":"failed"}}]}""",
        ))
        val owner = owner(data, config, config, settings, store)
        try {
            val rows = owner.workspaces().rows()
            val folders = rows.filter { !it.optBoolean("allTasks") }
            assertEquals(listOf("reduction", "study"), folders.map { it.getString("project") })
            assertTrue("the hidden internal workspace is never a folder row",
                folders.none { it.getString("project") == DesktopBetaWorkspace.ID })
            assertTrue(folders.all { it.optBoolean("folderOnly") })
            assertTrue("folder rows carry no counts", folders.all { it.isNull("taskCounts") })
            assertTrue("folder rows have no per-folder runtime scope", folders.all { it.getString("scope").isEmpty() })
            assertEquals(true, folders[0].getBoolean("writable"))
            assertEquals(false, folders[1].getBoolean("writable"))
            assertTrue(folders.all { it.getBoolean("available") })

            val all = rows.single { it.optBoolean("allTasks") }
            assertEquals(DesktopBetaWorkspace.ID, all.getString("project"))
            assertEquals("全部任务", all.getString("name"))
            assertTrue(all.getString("scope").isNotEmpty())
            val counts = all.getJSONObject("taskCounts")
            assertEquals(listOf(1, 1, 1, 1),
                listOf("succeeded", "inProgress", "waiting", "interrupted").map(counts::getInt))

            assertEquals("", owner.scope("reduction"))
            assertEquals("", owner.scope("study"))
            assertTrue(owner.scope(DesktopBetaWorkspace.ID).isNotEmpty())
            assertEquals(0, owner.read("reduction", null, 0).getJSONArray("tickets").length())
            assertEquals(beta.root.canonicalFile, owner.bindingFor(DesktopBetaWorkspace.ID).root.canonicalFile)
            assertTrue(owner.openWorkspaceIds().isEmpty())
        } finally { owner.close() }
    }

    /**
     * The executor reads every card. The command that prepares and checks a ticket's own directory
     * receives that work root and no authorized folder: on Windows each mount is copied, and a
     * person who authorized a drive root would otherwise never get a ticket started.
     */
    @Test fun betaExecutorReadsEveryCardAndDirectoryCommandsMountOnlyTheWorkRoot() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val writable = folder.newFolder("reduction")
        val readOnly = folder.newFolder("study")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory(writable.path, WorkspacePermission.WRITE, projectId = "reduction"),
            AgentDirectory(readOnly.path, WorkspacePermission.READ, projectId = "study"),
        ))
        val beta = DesktopBetaWorkspace(data)
        val owner = owner(data, config, config, settings, store)
        try {
            val grant = owner.cardGrant(DesktopBetaWorkspace.ID)
            assertNull("the executor reads every card, not only one workspace's cards", grant.cardNames)
            assertTrue(grant.card.containsAll(setOf("read", "deliver", "edit")))

            val work = File(beta.workRoot, "work").apply { mkdirs() }
            val access = desktopCommandAccess(emptyList(), work, beta.protectedRoots(data, config)) {}
            assertEquals("only the ticket work root is mounted, writable",
                listOf(work.canonicalFile to true), access.mounts.map { it.directory.canonicalFile to it.writable })
            assertTrue("nothing protected lies inside the work root", access.excluded.isEmpty())
        } finally { owner.close() }
    }

}
