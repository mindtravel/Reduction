package com.mindtravel.reduction.runtime.platform

import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File

/**
 * The one company-platform double: local paths map to the same file, cards are one page, and both
 * the shell supervisor and python fail unless the test supplies them.
 */
open class TestCompanyPlatform(
    protected val root: File,
    override val windows: Boolean = false,
    private val supervisor: () -> WorkspaceCommandSupervisor =
        { WorkspaceCommandSupervisor { error("no shell in this test") } },
    private val pythonProcess: (String, Boolean) -> Process =
        { _, _ -> error("no python in this test") },
) : CompanyPlatform {
    override val configDir: File = File(root, "config").apply { mkdirs() }
    override fun localPath(path: String) = File(path)
    override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
    override val cardProgramDirectory: File get() = File(root, "program")
    override val cardPageSlicer: CardPageSlicer = object : CardPageSlicer {
        override fun pageCount(file: File) = 1
        override fun slice(file: File, page: Int, heightPx: Int): ByteArray? =
            if (page == 1) file.readBytes() else null
    }
    override fun python(script: String, useConfiguredReader: Boolean): Process =
        pythonProcess(script, useConfiguredReader)
    override fun copyCardExport(file: File, usePublishedFile: Boolean) = false
    override fun openFolder(folder: File) = Unit
    override fun workspaceSupervisor(): WorkspaceCommandSupervisor = supervisor()
}
