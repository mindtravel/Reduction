package com.mindtravel.reduction.platform.macos

import com.mindtravel.reduction.platform.desktopcommon.DesktopCompanyPlatform
import com.mindtravel.reduction.platform.desktopcommon.PYTHON_EXECUTABLE_VARIABLE
import com.mindtravel.reduction.platform.desktopcommon.PosixGitRuntime
import com.mindtravel.reduction.platform.desktopcommon.StandardDesktopPaths
import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutor
import com.mindtravel.reduction.runtime.platform.AccountRuntime
import com.mindtravel.reduction.runtime.platform.BrowserRuntime
import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.DesktopAudio
import com.mindtravel.reduction.runtime.platform.DesktopExecution
import com.mindtravel.reduction.runtime.platform.DesktopFiles
import com.mindtravel.reduction.runtime.platform.DesktopPaths
import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.DesktopPresentation
import com.mindtravel.reduction.runtime.platform.GitRuntime
import com.mindtravel.reduction.runtime.platform.MicrophoneInput
import com.mindtravel.reduction.runtime.platform.PcmAudioProcesses
import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import org.json.JSONObject
import java.io.File
import java.net.URI

class MacDesktopPlatform : StandardDesktopPaths(), DesktopPlatform, DesktopFiles, DesktopAudio,
    DesktopExecution, AccountRuntime, BrowserRuntime, DesktopPresentation {
    override val paths: DesktopPaths get() = this
    override val files: DesktopFiles get() = this
    override val audio: DesktopAudio get() = this
    override val execution: DesktopExecution get() = this
    override val account: AccountRuntime get() = this
    override val browser: BrowserRuntime get() = this
    override val git: GitRuntime get() = PosixGitRuntime
    override val ui: DesktopPresentation get() = this
    override val accountSupported = true
    override val nativeWorkspacePaths = false
    override val supportsRealtimeVoice = true
    override val cardProgramDirectory get() = root.resolve("app/desktop-host/card")
    private val nativeExecutable: String
        get() = checkNotNull(System.getenv("REDUCTION_MAC_EXECUTABLE")) { "请通过 Reduction.app 启动桌面服务" }

    override fun company(supervisors: WorkspaceSupervisorFactory): CompanyPlatform {
        val services = DesktopCompanyPlatform(this, supervisors)
        return object : CompanyPlatform by services {
            override fun startLinuxWorkspaceScope(bootstrap: String): Process = workspaceProcess("shell")
        }
    }

    override fun python(script: String, useConfiguredReader: Boolean): Process {
        val program = if (script.startsWith("desktop/card/")) {
            cardProgramDirectory.resolve(script.removePrefix("desktop/card/"))
        } else root.resolve(script)
        check(program.isFile) { "缺少桌面组件：$script" }
        return ProcessBuilder(pythonExecutable(), "-B", "-X", "utf8", program.path)
            .directory(root).redirectErrorStream(true).apply {
                environment()["REDUCTION_DATA_DIR"] = dataDir.path
                environment()["REDUCTION_CONFIG_DIR"] = configDir.path
                environment()["REDUCTION_WEB_ASSETS"] = root.resolve("build/generated/webAssets").path
                environment()["CHROME_PATH"] = browserCandidates().firstOrNull { isHostBrowser(File(it)) }.orEmpty()
            }.start()
    }

    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> {
        require(arguments.firstOrNull() == "/usr/bin/python3" && !rootDirectory) { "此命令需要 Linux 工作区" }
        return listOf(pythonExecutable()) + arguments.drop(1)
    }

    override fun nativeWorkerExecutor(data: File): WorkerExecutor? = null
    override fun localPath(path: String) = File(path)

    private fun open(vararg args: String) {
        val command = ProcessBuilder("/usr/bin/open", *args).start()
        check(command.waitFor() == 0) { "macOS 无法打开所选内容" }
    }

    override fun openFolder(folder: File) {
        require(folder.isDirectory) { "所选文件夹不可用" }
        open(folder.canonicalPath)
    }

    override fun reveal(file: File) = open("-R", file.canonicalPath)
    override fun openBrowser(uri: URI) = open(uri.toASCIIString())
    override fun browserCandidates(): List<String> = listOfNotNull(
        System.getenv("CHROME_PATH")?.takeIf(String::isNotBlank),
        "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
        "/Applications/Chromium.app/Contents/MacOS/Chromium",
        "/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge"
    )
    override fun isHostBrowser(file: File): Boolean = file.isFile && file.canExecute()

    override fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean =
        ProcessBuilder(nativeExecutable, "--copy-export", file.canonicalPath).start().waitFor() == 0

    override fun chooseFolder(initial: String, ownerWindow: Long?): String? {
        val process = ProcessBuilder(nativeExecutable, "--choose-folder", initial).start()
        val path = process.inputStream.bufferedReader().use { it.readText() }
        check(process.waitFor() == 0) { "macOS 无法选择工作区目录" }
        return path.ifEmpty { null }
    }

    override fun systemAudio(): PcmAudioProcesses {
        fun start(mode: String) = ProcessBuilder(nativeExecutable, mode)
            .redirectError(ProcessBuilder.Redirect.INHERIT).start()
        return PcmAudioProcesses(playback = { start("--audio-play") }, recording = { start("--audio-record") })
    }
    override fun microphones(directory: File): MicrophoneInput? = null

    // 与其他 Unix 桌面一样，由 DesktopSettingsKey 限制本机加密密钥文件的访问权限。
    override val settingsKeyPrefix = "private:"
    override fun protectSettings(value: String, decrypt: Boolean) = value
    override fun prepareSockets() = Unit
    override fun checkStartup() {
        check(System.getProperty("os.name").startsWith("Mac")) { "macOS 启动器需要 Mac" }
    }
    override fun packageIdentity(): JSONObject? = null
    override fun inspectPanel(resourceText: (String) -> String): JSONObject =
        JSONObject().put("error", "窗口检查仅在 Windows 桌面可用")
}

private fun pythonExecutable() = System.getenv(PYTHON_EXECUTABLE_VARIABLE) ?: "python3"

private fun workspaceProcess(operation: String): Process {
    val root = File(System.getenv("REDUCTION_ROOT") ?: System.getProperty("user.dir"))
    val script = root.resolve("platform/macos/workspace.py")
    check(script.isFile) { "缺少 macOS 工作区执行组件" }
    return ProcessBuilder(pythonExecutable(), "-I", "-B", script.path, operation).directory(root).start()
}

class MacWorkspaceSupervisorFactory : WorkspaceSupervisorFactory {
    override fun create(startLinuxScope: (String) -> Process) = WorkspaceCommandSupervisor { workspaceProcess("command") }
}
