package com.mindtravel.reduction.platform.wsl

import com.mindtravel.reduction.platform.desktopcommon.DesktopCompanyPlatform
import com.mindtravel.reduction.runtime.platform.LinuxCompanyPlatform
import com.mindtravel.reduction.runtime.platform.WorkspaceSandboxFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox

/** The WSL launcher's company entry points, including the Linux-only execution contract. */
class WslCompanyPlatform(
    private val wsl: WslDesktopPlatform,
    sandboxes: WorkspaceSandboxFactory,
) : DesktopCompanyPlatform(wsl, sandboxes), LinuxCompanyPlatform {
    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> =
        wsl.execution.linuxCommand(arguments, rootDirectory)

    override fun startLinuxWorkspaceScope(bootstrap: String): Process =
        wsl.execution.launchLinuxWorkspaceScope(bootstrap)

    private val workspaceSandbox by lazy {
        sandboxes.create(::startLinuxWorkspaceScope, configDir)
    }
    override fun workspaceSandbox(): WorkspaceSandbox = workspaceSandbox
}
