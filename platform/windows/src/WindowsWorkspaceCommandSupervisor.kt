package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File

internal object WindowsWorkspaceCommandSupervisor : WorkspaceCommandSupervisor {
    override fun start(): Process = start(System.getenv())

    /** Split out so the missing-component contract can be checked without a Windows host. */
    internal fun start(environment: Map<String, String>): Process {
        fun installed(name: String): File {
            val file = environment[name]?.takeIf(String::isNotBlank)?.let(::File)
            require(file != null && file.isAbsolute && file.isFile) {
                "Missing native Windows workspace component: $name"
            }
            return file.canonicalFile
        }
        val python = installed("REDUCTION_WORKSPACE_PYTHON")
        val supervisor = installed("REDUCTION_WORKSPACE_SUPERVISOR")
        val helper = File(supervisor.parentFile, "ReductionWorkspace.exe")
        require(helper.isFile) {
            "Missing native Windows workspace component: ReductionWorkspace.exe beside $supervisor"
        }
        return ProcessBuilder(python.path, "-I", "-B", supervisor.path).start()
    }
}

public class WindowsWorkspaceCommandSupervisorFactory : WorkspaceSupervisorFactory {
    override fun create(startLinuxScope: (String) -> Process): WorkspaceCommandSupervisor = WindowsWorkspaceCommandSupervisor
}
