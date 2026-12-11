package com.mindtravel.reduction.runtime.platform

import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File
import java.net.URI

fun interface PlatformPaths {
    fun localPath(path: String): File
}

interface PlatformProcesses : PlatformPaths

interface GitRuntime {
    fun gitVerification(root: String, writable: Boolean, config: List<String>): List<String>
}

interface CardRuntime : PlatformPaths {
    val cardProgramDirectory: File
    val cardPageSlicer: CardPageSlicer
    fun python(script: String, useConfiguredReader: Boolean = false): Process
    fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean
}

interface BrowserRuntime {
    fun browserCandidates(): List<String>
    fun isHostBrowser(file: File): Boolean
    fun openBrowser(uri: URI)
}

interface AccountRuntime {
    val accountSupported: Boolean
    val settingsKeyPrefix: String
    fun protectSettings(value: String, decrypt: Boolean): String
}

fun interface WorkspaceSupervisorFactory {
    fun create(startLinuxScope: (String) -> Process): WorkspaceCommandSupervisor
}

interface CompanyPlatform : PlatformProcesses, CardRuntime, GitRuntime {
    val windows: Boolean
    val configDir: File
    fun openFolder(folder: File)
    fun workspaceSupervisor(): WorkspaceCommandSupervisor

    /**
     * The Shell owns its own supervisor bootstrap. A platform that runs the Shell through its
     * general workspace supervisor keeps the default; the Linux launcher replaces it with the
     * sandbox Shell bootstrap.
     */
    fun workspaceSupervisor(shellBootstrap: String): WorkspaceCommandSupervisor = workspaceSupervisor()
}

/**
 * The Linux/WSL execution entry points. A Windows host must never implement this interface,
 * so no Windows code path can borrow a Linux command runner or workspace scope.
 */
interface LinuxCompanyPlatform : CompanyPlatform {
    fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String>
    fun startLinuxWorkspaceScope(bootstrap: String): Process
}

/** Resolve native execution paths before a Ticket directory has been created. */
fun CompanyPlatform.shellPath(path: String): String = executionFile(path).canonicalFile.path

fun CompanyPlatform.executionFile(path: String): File {
    if (!windows) return localPath(path)
    val normalized = path.replace('\\', '/')
    val driveMount = Regex("""/mnt/([A-Za-z])(?:/(.*))?""").matchEntire(normalized)
    val native = driveMount?.let { it.groupValues[1].uppercase() + ":/" + it.groupValues[2] } ?: normalized
    require(Regex("""^[A-Za-z]:/.*""").matches(native) && native.drop(3).split('/').none { it == ".." }) {
        "Windows 工作目录需要本机绝对盘符路径"
    }
    return localPath(native)
}
