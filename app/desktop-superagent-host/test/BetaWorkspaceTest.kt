package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopBuiltinWorkspace
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPeerAuthority
import com.mindtravel.reduction.app.desktopcommon.host.DesktopPersonalWorkspace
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
import com.mindtravel.reduction.runtime.workspace.WorkspaceAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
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

    @Test fun betaWorkspaceIsHiddenInjectedAndProtectsEverythingButItsOwnRoot() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val user = folder.newFolder("user")
        File(data, "sensitive.txt").writeText("private")
        File(data, "native-runtime/superagent-beta/runtime.sqlite").apply { parentFile.mkdirs(); writeText("state") }
        val beta = DesktopBetaWorkspace(data)
        beta.prepare("beta", AppSettings())
        assertTrue(beta.root.isDirectory)
        assertEquals(File(data, "native-runtime/superagent-beta/workspace").canonicalFile, beta.root.canonicalFile)
        assertFalse(beta.listed)
        val settings = AppSettings(agentDirectories = listOf(AgentDirectory(user.path, true, projectId = "demo")))
        val effective = beta.effectiveSettings(settings)
        assertEquals(listOf("beta", "demo"), effective.agentDirectories.map { it.projectId })
        assertEquals(listOf("beta"), beta.managedProjects(settings))
        assertEquals(listOf("demo"), beta.listedProjects(settings))
        assertEquals(setOf("read", "deliver", "edit"), beta.defaultGrant("beta", settings).card)
        assertFalse(beta.defaultGrant("beta", settings).personal)
        assertTrue(beta.defaultGrant("demo", settings).card.isEmpty())
        val protected = beta.protectedRoots(data, config).map { it.canonicalFile }
        assertTrue("the internal workspace is not protected", protected.none { beta.root.toPath().startsWith(it.toPath()) })
        assertTrue("its sibling application data stays protected", protected.contains(File(data, "sensitive.txt").canonicalFile))
        assertTrue("its sibling runtime state stays protected",
            protected.contains(File(data, "native-runtime/superagent-beta/runtime.sqlite").canonicalFile))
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
                      store: PersonalStore, builtin: DesktopBuiltinWorkspace? = null,
                      state: (String) -> File = { identity ->
                          File(File(data, "native-runtime/superagent-workspaces"), identity)
                      }): DesktopSuperAgent = DesktopSuperAgent(
        data, config, { settings }, Any(), store, CardRepository(store, File(data, "card-cache")),
        desktopPublicPrivacy(),
        object : ChatGateway { override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("no model in this test") },
        CardSources(File(config, "mounts.json")),
        DiagnosticLog(File(data, "diagnostics"), "beta-workspace", freeSpace = { Long.MAX_VALUE }),
        { error("no conversation in this test") }, { error("no history in this test") },
        object : DesktopPeerAuthority {
            override fun current(): String? = null
            override fun <T> withCurrent(action: (String?) -> T): T = action(null)
        }, {}, platform(platformRoot),
        builtinWorkspace = builtin ?: DesktopPersonalWorkspace(data),
        stateDirectories = state,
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
            AgentDirectory(writable.path, true, projectId = "reduction"),
            AgentDirectory(readOnly.path, false, projectId = "study"),
        ))
        val beta = DesktopBetaWorkspace(data)
        ticketDatabase(File(beta.stateDirectory, "orchestrator.sqlite"), listOf(
            """{"ended":{"outcome":"completed"}}""",
            """{"assignments":[{"state":"running"}]}""",
            """{"attention":{"question":"Which file?"},"assignments":[{"state":"pending"}]}""",
            """{"assignments":[{"report":{"state":"failed"}}]}""",
        ))
        val owner = owner(data, config, config, settings, store, beta) { beta.stateDirectory }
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
     * The person wants the executor to read the whole workspace. That means every authorized
     * folder is mounted, each with its own writable flag, and the card grant is not narrowed to
     * one workspace's cards. This pins today's beta behaviour so a later change cannot tighten it.
     */
    @Test fun betaExecutorMountsEveryAuthorizedFolderAndReadsEveryCard() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val writable = folder.newFolder("reduction")
        val readOnly = folder.newFolder("study")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory(writable.path, true, projectId = "reduction"),
            AgentDirectory(readOnly.path, false, projectId = "study"),
        ))
        val beta = DesktopBetaWorkspace(data)
        val owner = owner(data, config, config, settings, store, beta) { beta.stateDirectory }
        try {
            val grant = owner.cardGrant(DesktopBetaWorkspace.ID)
            assertNull("the executor reads every card, not only one workspace's cards", grant.cardNames)
            assertTrue(grant.card.containsAll(setOf("read", "deliver", "edit")))

            val authorized = WorkspaceAccess.readAll(beta.effectiveSettings(settings), { File(it) })
            val mounts = workspaceCommandMounts(beta.multiRoot, authorized, beta.root, true)
            val byPath = mounts.associate { it.directory.canonicalFile to it.writable }
            assertEquals("every authorized folder is mounted",
                setOf(writable.canonicalFile, readOnly.canonicalFile, beta.root.canonicalFile), byPath.keys)
            assertTrue("a writable folder stays writable for the executor", byPath.getValue(writable.canonicalFile))
            assertFalse("a read-only folder stays read-only for the executor", byPath.getValue(readOnly.canonicalFile))
            assertTrue("the hidden workspace root stays writable", byPath.getValue(beta.root.canonicalFile))
        } finally { owner.close() }
    }

    @Test fun theOldHarnessKeepsOneRowPerFolderWithItsOwnCounts() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val reduction = folder.newFolder("reduction")
        val study = folder.newFolder("study")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val settings = AppSettings(agentDirectories = listOf(
            AgentDirectory(reduction.path, true, projectId = "reduction"),
            AgentDirectory(study.path, false, projectId = "study"),
        ))
        val owner = owner(data, config, config, settings, store)
        try {
            val rows = owner.workspaces().rows()
            val projects = rows.map { it.getString("project") }
            assertTrue(projects.containsAll(listOf("personal", "reduction", "study")))
            assertTrue(rows.none { it.optBoolean("allTasks") })
            assertTrue(rows.none { it.optBoolean("folderOnly") })
            for (row in rows) {
                assertFalse("the old harness keeps counts on each folder row", row.isNull("taskCounts"))
                assertEquals(owner.taskCounts(row.getString("project")).toString(),
                    row.getJSONObject("taskCounts").toString())
            }
        } finally { owner.close() }
    }
}
