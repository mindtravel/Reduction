package com.mindtravel.reduction.platform.desktop

import com.mindtravel.reduction.runtime.desktop.DesktopDefaults
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import java.io.File

internal fun CompanyPlatform.launchLinuxWorkspaceScope(bootstrap: String): Process {
    val command = linuxCommand(
        listOf(DesktopDefaults.linuxTool("systemdRun"), "--user", "--scope", "--quiet",
            "--property=TasksMax=32", "--property=MemoryMax=384M", DesktopDefaults.linuxTool("python"), "-I", "-c", bootstrap),
        rootDirectory = true,
    )
    return ProcessBuilder(command).apply { if (!windows) directory(File("/")) }.start()
}

