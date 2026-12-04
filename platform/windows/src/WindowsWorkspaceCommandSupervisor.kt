package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File

internal object WindowsWorkspaceCommandSupervisor : WorkspaceCommandSupervisor {
    override fun start(): Process {
        fun installed(name: String): String {
            val file = System.getenv(name)?.let(::File)
            require(file != null && file.isAbsolute && file.isFile) { "Missing native Windows workspace component: $name" }
            return file.canonicalPath
        }
        return ProcessBuilder(installed("REDUCTION_WORKSPACE_PYTHON"), "-I", "-B",
            installed("REDUCTION_WORKSPACE_SUPERVISOR")).start()
    }
}

public class WindowsWorkspaceCommandSupervisorFactory : WorkspaceSupervisorFactory {
    override fun create(startLinuxScope: (String) -> Process): WorkspaceCommandSupervisor = WindowsWorkspaceCommandSupervisor
}
