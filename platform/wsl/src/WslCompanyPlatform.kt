package com.mindtravel.reduction.platform.wsl

import com.mindtravel.reduction.platform.desktopcommon.DesktopCompanyPlatform
import com.mindtravel.reduction.runtime.platform.LinuxCompanyPlatform
import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor

/** The WSL launcher's company entry points, including the Linux-only execution contract. */
class WslCompanyPlatform(
    private val wsl: WslDesktopPlatform,
    supervisors: WorkspaceSupervisorFactory,
) : DesktopCompanyPlatform(wsl, supervisors), LinuxCompanyPlatform {
    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> =
        wsl.execution.linuxCommand(arguments, rootDirectory)

    override fun startLinuxWorkspaceScope(bootstrap: String): Process =
        wsl.execution.launchLinuxWorkspaceScope(bootstrap)

    override fun workspaceSupervisor(): WorkspaceCommandSupervisor =
        supervisors.create(::startLinuxWorkspaceScope)

    override fun workspaceSupervisor(shellBootstrap: String): WorkspaceCommandSupervisor =
        WorkspaceCommandSupervisor { startLinuxWorkspaceScope(shellBootstrap) }
}
