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
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** A permission edit keeps beta's one runtime, its session and its state directory. */
class BetaRetainedBehaviorsTest {
    @get:Rule val folder = TemporaryFolder()

    private fun platform(root: File): CompanyPlatform = object : CompanyPlatform {
        override val windows = false
        override val configDir = File(root, "config").apply { mkdirs() }
        override fun localPath(path: String) = File(path)
        override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
        override val cardProgramDirectory: File get() = File(root, "program")
        override val cardPageSlicer = object : CardPageSlicer {
            override fun pageCount(file: File) = 1
            override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = if (page == 1) file.readBytes() else null
        }
        override fun python(script: String, useConfiguredReader: Boolean): Process = error("no python in this test")
        override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
        override fun openFolder(folder: File) = Unit
        override fun workspaceSupervisor(): WorkspaceCommandSupervisor = WorkspaceCommandSupervisor { error("no shell in this test") }
    }

    @Test fun aPermissionEditKeepsTheSameRuntimeSessionAndStateDirectory() {
        val root = folder.newFolder()
        val data = File(root, "data").apply { mkdirs() }
        val config = File(root, "config").apply { mkdirs() }
        val workspace = File(root, "workspace").apply { mkdirs() }
        val store = PersonalStore(JdbcLedger(File(data, "personal.sqlite3")))
        var settings = AppSettings(agentDirectories = listOf(AgentDirectory(workspace.path, writable = true, projectId = "demo")))
        val owner = DesktopSuperAgent(
            authority = DesktopHostAuthority({ settings }, Any(), object : DesktopPeerAuthority {
                override fun current(): String? = null
                override fun <T> withCurrent(action: (String?) -> T): T = action(null)
            }),
            conversations = DesktopHostConversations(
                object : ChatGateway { override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("no model in this test") },
                BetaConversationRelay(conversation = { error("no conversation in this test") }),
            ),
            storage = DesktopHostStorage(data, config, store, CardRepository(store, File(data, "card-cache")),
                desktopPublicPrivacy(), CardSources(File(config, "mounts.json"))),
            diagnostics = DesktopHostDiagnostics(
                DiagnosticLog(File(data, "diagnostics"), "beta-retained", freeSpace = { Long.MAX_VALUE }), {}),
            execution = DesktopHostExecution(platform(root)),
        )
        try {
            val runtime = owner.runtimeFor(DesktopBetaWorkspace.ID)
            val master = runtime.masterId
            val state = runtime.config.stateDirectory
            val workspacesBefore = owner.openWorkspaceIds()

            settings = settings.copy(agentDirectories = settings.agentDirectories.map { it.copy(writable = false) })
            owner.refresh()

            val reopened = owner.runtimeFor(DesktopBetaWorkspace.ID)
            assertEquals("the same master session must survive the permission edit", master, reopened.masterId)
            assertEquals("the same task store must survive the permission edit", state, reopened.config.stateDirectory)
            assertEquals(workspacesBefore, owner.openWorkspaceIds())
            assertEquals(DesktopBetaWorkspace.ID, owner.openWorkspaceIds().single())
        } finally { owner.close() }
    }
}
