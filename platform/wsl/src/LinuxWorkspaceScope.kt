package com.mindtravel.reduction.platform.wsl

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.platform.LinuxDesktopExecution
import java.io.File

internal fun LinuxDesktopExecution.launchLinuxWorkspaceScope(bootstrap: String): Process {
    val command = linuxCommand(
        listOf(DesktopDefaults.linuxTool("systemdRun"), "--user", "--scope", "--quiet",
            "--property=TasksMax=32", "--property=MemoryMax=2G", DesktopDefaults.linuxTool("python"), "-I", "-c", bootstrap),
        rootDirectory = true,
    )
    return ProcessBuilder(command).apply { directory(File("/")) }.start()
}
