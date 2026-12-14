package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.platform.desktopcommon.cards.DesktopCardPageSlicer
import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.WorkspaceSandboxFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import java.io.File

/** Local platform operations for one explicitly composed desktop host. */
open class DesktopCompanyPlatform(
    protected val desktop: DesktopPlatform,
    protected val sandboxes: WorkspaceSandboxFactory,
) : CompanyPlatform {
    override val windows get() = desktop.execution.nativeWorkspacePaths
    override val configDir get() = desktop.paths.configDir
    override val cardProgramDirectory get() = desktop.paths.cardProgramDirectory
    override val cardPageSlicer: CardPageSlicer = DesktopCardPageSlicer()
    override fun localPath(path: String) = desktop.paths.localPath(path)
    override fun python(script: String, useConfiguredReader: Boolean) = desktop.execution.python(script, useConfiguredReader)
    override fun openFolder(folder: File) = desktop.files.openFolder(folder)
    override fun copyCardExport(file: File, usePublishedFile: Boolean) = desktop.files.copyCardExport(file, usePublishedFile)
    // One sandbox per launched platform: reconcile's write-check result lives in it, and every
    // command must see the same instance so that result is the single copy of the fact.
    private val workspaceSandbox by lazy {
        sandboxes.create({ error("This platform does not provide a Linux workspace scope") }, configDir)
    }
    override fun workspaceSandbox(): WorkspaceSandbox = workspaceSandbox
}
