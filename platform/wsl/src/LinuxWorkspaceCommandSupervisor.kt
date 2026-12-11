package com.mindtravel.reduction.platform.wsl

import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.util.Base64

internal class LinuxWorkspaceCommandSupervisor(private val startLinuxScope: (String) -> Process) : WorkspaceCommandSupervisor {
    override fun start(): Process = startLinuxScope(BOOTSTRAP)

    companion object {
        // One supervisor reads either a command frame (argv) or the Shell frame (command).
        private val SUPERVISOR = requireNotNull(
            LinuxWorkspaceCommandSupervisor::class.java.getResourceAsStream("/workspace-supervisor.py")
        ).bufferedReader(Charsets.UTF_8).use { it.readText() }
        // wsl.exe must not reparse quotes inside Python source.
        private val BOOTSTRAP = "import base64;exec(base64.b64decode('" +
            Base64.getEncoder().encodeToString(SUPERVISOR.toByteArray(Charsets.UTF_8)) + "'))"
    }
}

public class LinuxWorkspaceCommandSupervisorFactory : WorkspaceSupervisorFactory {
    override fun create(startLinuxScope: (String) -> Process): WorkspaceCommandSupervisor =
        LinuxWorkspaceCommandSupervisor(startLinuxScope)
}
