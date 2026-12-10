package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.app.desktopcommon.host.DesktopBetaWorkspace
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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
        assertEquals(setOf("read", "deliver", "edit"), beta.defaultGrant("beta", settings).card)
        assertFalse(beta.defaultGrant("beta", settings).personal)
        assertTrue(beta.defaultGrant("demo", settings).card.isEmpty())
        val protected = beta.protectedRoots(data, config).map { it.canonicalFile }
        assertTrue("the internal workspace is not protected", protected.none { beta.root.toPath().startsWith(it.toPath()) })
        assertTrue("its sibling application data stays protected", protected.contains(File(data, "sensitive.txt").canonicalFile))
        assertTrue("its sibling runtime state stays protected",
            protected.contains(File(data, "native-runtime/superagent-beta/runtime.sqlite").canonicalFile))
    }

    @Test fun theHarnessHidesTheBetaFolderButResolvesItsBindingAndKeepsOneManagedProject() {
        val data = folder.newFolder("data")
        val config = folder.newFolder("config")
        val user = folder.newFolder("user")
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        val settings = AppSettings(agentDirectories = listOf(AgentDirectory(user.path, true, projectId = "demo")))
        val beta = DesktopBetaWorkspace(data)
        val owner = DesktopSuperAgent(
            data, config, { settings }, Any(), store, CardRepository(store, File(data, "card-cache")),
            desktopPublicPrivacy(),
            object : ChatGateway { override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("no model in this test") },
            CardSources(File(config, "mounts.json")),
            DiagnosticLog(File(data, "diagnostics"), "beta-workspace", freeSpace = { Long.MAX_VALUE }),
            { error("no conversation in this test") }, { error("no history in this test") },
            object : DesktopPeerAuthority {
                override fun current(): String? = null
                override fun <T> withCurrent(action: (String?) -> T): T = action(null)
            }, {}, platform(user), builtinWorkspace = beta,
            stateDirectories = { beta.stateDirectory },
        )
        try {
            val projects = owner.workspaces().getJSONArray("workspaces").let { rows ->
                (0 until rows.length()).map { rows.getJSONObject(it).getString("project") }
            }
            assertEquals(emptyList<String>(), projects)
            assertEquals(beta.root.canonicalFile, owner.bindingFor("beta").root.canonicalFile)
            assertTrue(owner.openWorkspaceIds().isEmpty())
        } finally { owner.close() }
    }
}
