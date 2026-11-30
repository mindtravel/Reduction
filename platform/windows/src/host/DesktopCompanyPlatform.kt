package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.tool.ToolProblem
import java.io.File

/** Routes harness operations to this installed Windows or WSL desktop. */
class DesktopCompanyPlatform : CompanyPlatform {
    override val windows get() = DesktopRuntime.windows
    override val configDir get() = DesktopRuntime.configDir
    override val cardProgramDirectory get() = DesktopRuntime.cardProgramDirectory
    override val powershell get() = DesktopRuntime.powershell
    override fun localPath(path: String) = DesktopRuntime.localPath(path)
    override fun python(script: String, useConfiguredReader: Boolean) = DesktopRuntime.python(script, useConfiguredReader)

    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) =
        companyLinuxCommand(arguments, rootDirectory)

    override fun openFolder(folder: File) {
        if (windows || DesktopRuntime.explorer.isFile) {
            ProcessBuilder(DesktopRuntime.explorer.path, DesktopRuntime.windowsPath(folder)).start()
        } else java.awt.Desktop.getDesktop().open(folder)
    }

    override fun copyCardExport(file: File, usePublishedFile: Boolean) =
        com.mindtravel.reduction.desktop.copyCardExport(file, usePublishedFile)
}

private fun companyLinuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> = when {
    DesktopRuntime.windows -> listOf(File(System.getenv("SystemRoot"), "System32/wsl.exe").path) +
        (if (rootDirectory) listOf("--cd", "/") else emptyList()) + "--exec" + arguments
    File("/proc/self").exists() -> arguments
    else -> throw ToolProblem("executor_unavailable", "需要 Linux 或 WSL 的 Bash 和 Bubblewrap")
}
