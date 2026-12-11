package com.mindtravel.reduction.runtime.platform

import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import java.io.File
import java.net.URI

fun interface PlatformPaths {
    fun localPath(path: String): File
}

interface PlatformProcesses : PlatformPaths {
    fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String>
}

interface GitRuntime {
    fun gitVerification(root: String, writable: Boolean, config: List<String>): List<String>
    /** False when no usable Git runtime is installed for this platform. */
    val gitAvailable: Boolean get() = true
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
    fun startLinuxWorkspaceScope(bootstrap: String): Process
    fun workspaceSupervisor(): WorkspaceCommandSupervisor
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
