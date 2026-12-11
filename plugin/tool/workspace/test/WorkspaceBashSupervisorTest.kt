package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.platform.LinuxCompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WorkspaceBashSupervisorTest {
    private class LinuxEntryCalled(message: String) : AssertionError(message)

    @Test fun theShellUsesThePlatformWorkspaceSupervisorAndNeverLinuxEntryPoints() {
        var supervisorRequests = 0
        var nativeStarts = 0
        val native = WorkspaceCommandSupervisor {
            nativeStarts += 1
            throw LinuxEntryCalled("native supervisor started")
        }
        val platform = object : LinuxCompanyPlatform {
            override val windows = true
            override val configDir = File("unused-config")
            override val cardProgramDirectory = File("unused-cards")
            override val cardPageSlicer: CardPageSlicer = object : CardPageSlicer {
                override fun pageCount(file: File): Int = 1
                override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = null
            }
            override fun localPath(path: String) = File(path)
            override fun python(script: String, useConfiguredReader: Boolean): Process =
                throw LinuxEntryCalled("python must not run for this test")
            override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
            override fun openFolder(folder: File) = Unit
            override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
            override fun workspaceSupervisor(): WorkspaceCommandSupervisor {
                supervisorRequests += 1
                return native
            }
            override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> =
                throw LinuxEntryCalled("linuxCommand must not be reached")
            override fun startLinuxWorkspaceScope(bootstrap: String): Process =
                throw LinuxEntryCalled("startLinuxWorkspaceScope must not be reached")
        }

        val failure = assertThrows(LinuxEntryCalled::class.java) { WorkspaceBash.supervisor(platform).start() }

        assertEquals("native supervisor started", failure.message)
        assertEquals(1, supervisorRequests)
        assertEquals(1, nativeStarts)
    }
}
