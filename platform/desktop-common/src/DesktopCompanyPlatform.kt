package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.platform.desktopcommon.cards.DesktopCardPageSlicer
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import java.io.File

/** Local platform operations for one explicitly composed desktop host. */
class DesktopCompanyPlatform(
    private val desktop: DesktopPlatform,
    private val supervisors: WorkspaceSupervisorFactory,
) : CompanyPlatform {
    override val windows get() = desktop.execution.nativeWorkspacePaths
    override val configDir get() = desktop.paths.configDir
    override val cardProgramDirectory get() = desktop.paths.cardProgramDirectory
    override val cardPageSlicer: CardPageSlicer = DesktopCardPageSlicer()
    override fun localPath(path: String) = desktop.paths.localPath(path)
    override fun python(script: String, useConfiguredReader: Boolean) = desktop.execution.python(script, useConfiguredReader)
    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) = desktop.execution.linuxCommand(arguments, rootDirectory)
    override fun openFolder(folder: File) = desktop.files.openFolder(folder)
    override fun copyCardExport(file: File, usePublishedFile: Boolean) = desktop.files.copyCardExport(file, usePublishedFile)
    override fun gitVerification(root: String, writable: Boolean, config: List<String>) =
        desktop.git.gitVerification(root, writable, config)
    override val gitAvailable get() = desktop.git.gitAvailable
    override fun startLinuxWorkspaceScope(bootstrap: String) = launchLinuxWorkspaceScope(bootstrap)
    override fun workspaceSupervisor() = supervisors.create(::startLinuxWorkspaceScope)
}
