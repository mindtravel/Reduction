package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.tool.ToolProblem
import java.io.File

/** This adapter can be loaded without Company classes on the classpath. */
class DesktopOpenCodePlatform : OpenCodePlatform {
    override fun localPath(path: String) = DesktopRuntime.localPath(path)
    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) =
        openCodeLinuxCommand(arguments, rootDirectory)
}

private fun openCodeLinuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> = when {
    DesktopRuntime.windows -> listOf(File(System.getenv("SystemRoot"), "System32/wsl.exe").path) +
        (if (rootDirectory) listOf("--cd", "/") else emptyList()) + "--exec" + arguments
    File("/proc/self").isDirectory -> arguments
    else -> throw ToolProblem("executor_unavailable", "OpenCode Harness 需要本机 Linux 或 WSL 执行端")
}
