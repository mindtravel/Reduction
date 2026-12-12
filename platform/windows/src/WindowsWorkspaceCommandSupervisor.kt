package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File

/**
 * The Windows supervisor is the native helper itself. It owns the AppContainer identity, the
 * grant manifests, the private junction tree and the job object, so the host launches it directly.
 */
internal object WindowsWorkspaceCommandSupervisor : WorkspaceCommandSupervisor {
    override fun start(): Process = start(System.getenv())

    /** Split out so the missing-component contract can be checked without a Windows host. */
    internal fun start(environment: Map<String, String>): Process {
        fun configured(name: String): File? =
            environment[name]?.takeIf(String::isNotBlank)?.let(::File)?.canonicalFile
        val helper = configured("REDUCTION_WORKSPACE_HELPER")
            ?: configured("REDUCTION_WORKSPACE_SUPERVISOR")?.let { File(it.parentFile, "ReductionWorkspace.exe") }
        require(helper != null && helper.isAbsolute && helper.isFile) {
            "Missing native Windows workspace component: REDUCTION_WORKSPACE_HELPER"
        }
        require(File(helper.parentFile, "busybox.exe").isFile) {
            "Missing native Windows workspace component: busybox.exe beside $helper"
        }
        require(File(helper.parentFile, "git/manifest.json").isFile) {
            "Missing native Windows workspace component: git/manifest.json beside $helper"
        }
        return ProcessBuilder(helper.path).start()
    }
}

public class WindowsWorkspaceCommandSupervisorFactory : WorkspaceSupervisorFactory {
    override fun create(startLinuxScope: (String) -> Process): WorkspaceCommandSupervisor = WindowsWorkspaceCommandSupervisor
}
