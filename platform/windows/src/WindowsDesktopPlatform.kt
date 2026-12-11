package com.mindtravel.reduction.platform.windows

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
import com.mindtravel.reduction.platform.desktopcommon.DesktopCompanyPlatform
import com.mindtravel.reduction.platform.desktopcommon.PYTHON_EXECUTABLE_VARIABLE

import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults



import com.mindtravel.reduction.platform.desktopcommon.StandardDesktopPaths

import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutor
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

class WindowsDesktopPlatform : StandardDesktopPaths(), DesktopPlatform, DesktopFiles, DesktopAudio, DesktopExecution, AccountRuntime, BrowserRuntime, GitRuntime, DesktopPresentation {
    override val paths: DesktopPaths get() = this
    override val files: DesktopFiles get() = this
    override val audio: DesktopAudio get() = this
    override val execution: DesktopExecution get() = this
    override val account: AccountRuntime get() = this
    override val accountSupported = true
    override val browser: BrowserRuntime get() = this
    override val git: GitRuntime get() = this
    override fun company(supervisors: WorkspaceSupervisorFactory): CompanyPlatform = DesktopCompanyPlatform(this, supervisors)
    override fun gitVerification(root: String, writable: Boolean, config: List<String>) =
        listOf("reduction-verify-git", root, if (writable) "write" else "read")
    override val gitAvailable: Boolean by lazy { gitRuntime() != null }
    private fun gitRuntime(): File? {
        fun layout(executable: File): File? {
            val parent = executable.parentFile ?: return null
            val root = parent.parentFile ?: return null
            for (folder in listOf(File(root, "mingw64/bin"), File(root, "ucrt64/bin"), parent)) {
                val binary = File(folder, executable.name)
                if (binary.isFile && folder.listFiles()?.any { it.name.endsWith(".dll", ignoreCase = true) } == true) return binary
            }
            return null
        }
        val configured = System.getenv("REDUCTION_GIT")?.takeIf(String::isNotBlank)
        if (configured != null) return File(configured).takeIf(File::isAbsolute)?.let(::layout)
        return System.getenv("PATH").orEmpty().split(File.pathSeparator).firstNotNullOfOrNull { entry ->
            val folder = runCatching { File(entry.trim('"')) }.getOrNull()
            if (folder == null || !folder.isAbsolute) null else layout(File(folder, "git.exe"))
        }
    }
    override val ui: DesktopPresentation get() = this

    override val nativeWorkspacePaths = true
    private val windowsDir by lazy {
        File(checkNotNull(System.getenv("SystemRoot")) { "Windows applications require a Windows host" })
    }
    internal val powershell get() = File(windowsDir, "System32/WindowsPowerShell/v1.0/powershell.exe")
    internal val explorer get() = File(windowsDir, "explorer.exe")

    private val packagedCards: File? by lazy {
        val jar = File(WindowsDesktopPlatform::class.java.protectionDomain.codeSource.location.toURI())
        val cardRuntime = File(jar.parentFile.parentFile, "card-runtime")
        if (WindowsPackage.identity != null) check(cardRuntime.isDirectory) { "The installed package is missing card-runtime" }
        cardRuntime.takeIf { jar.isFile && it.isDirectory }
    }
    override val cardProgramDirectory: File
        get() = packagedCards?.resolve("desktop/card")
            ?: root.resolve("app/desktop-host/card").takeIf { it.isDirectory }
            ?: error("CARD worker is missing from app/desktop-host/card")

    override fun python(script: String, useConfiguredReader: Boolean): Process {
        val isCard = script.startsWith("desktop/card/")
        val bundle = packagedCards.takeIf { isCard }
        val program = bundle ?: root
        val configured = System.getenv(PYTHON_EXECUTABLE_VARIABLE)?.takeIf(String::isNotBlank)
        val executable = if (bundle != null && !(useConfiguredReader && configured != null)) {
            File(bundle, "python/python.exe").path
        } else configured ?: "python.exe"
        val scriptFile = if (isCard) cardProgramDirectory.resolve(script.removePrefix("desktop/card/")) else root.resolve(script)
        return ProcessBuilder(executable, "-B", "-X", "utf8", scriptFile.path)
            .directory(program).redirectErrorStream(true)
            .apply {
                if (bundle != null) {
                    environment()["REDUCTION_NODE"] = File(bundle, "node/node.exe").path
                    environment()["REDUCTION_CARD_PANDOC"] = File(bundle, "pandoc/pandoc.exe").path
                }
                environment()["PYTHONUTF8"] = "1"
                environment()["REDUCTION_DATA_DIR"] = dataDir.path
                environment()["REDUCTION_CONFIG_DIR"] = configDir.path
                if (script == "desktop/card/files.py") environment()["REDUCTION_CARD_READERS_DIR"] =
                    toolDirectory("REDUCTION_CARD_READERS_DIR", "card-readers").path
            }.start()
    }

    override fun localPath(path: String): File {
        if (Regex("""/mnt/[A-Za-z](/.*)?""").matches(path)) return File(path[5] + ":/" + path.drop(7))
        return File(path)
    }

    override fun openFolder(folder: File) {
        val directory = folder.canonicalFile
        require(directory.isDirectory) { "所选文件夹不可用" }
        ProcessBuilder(explorer.path, directory.path)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    }

    override fun prepareSockets() {
        if (System.getProperty("jdk.net.unixdomain.tmpdir") == null) {
            val profile = System.getenv("USERPROFILE") ?: System.getProperty("user.home")
            val socketDir = java.nio.file.Files.createDirectories(File(profile, ".rd-sock").toPath())
            System.setProperty("jdk.net.unixdomain.tmpdir", socketDir.toString())
        }
    }

    override fun checkStartup() = WindowsPackage.checkStartup()

    override fun browserCandidates(): List<String> {
        val programFiles = System.getenv("ProgramW6432") ?: System.getenv("ProgramFiles")
        val programFiles32 = System.getenv("ProgramFiles(x86)")
        return DesktopDefaults.windowsBrowserPaths(programFiles, programFiles32)
    }

    override fun isHostBrowser(file: File): Boolean = file.isFile && file.canExecute()

    override fun openBrowser(uri: URI) {
        ProcessBuilder(explorer.path, uri.toASCIIString()).start()
    }

    override fun systemAudio(): PcmAudioProcesses = PcmAudioProcesses(
        playback = { startPcm("play") },
        recording = { input -> startPcm("record", input) }
    )

    private fun startPcm(mode: String, input: String? = null): Process =
        ProcessBuilder(listOf(File(System.getProperty("java.home"), "bin/java.exe").path, "-cp",
            System.getProperty("java.class.path"), WindowsPcm::class.java.name, mode) + listOfNotNull(input))
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    override fun microphones(directory: File): MicrophoneInput = WindowsMicrophones(directory)
    override val supportsRealtimeVoice = true

    override fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean = copyWindowsExport(file, usePublishedFile, powershell)
    override fun chooseFolder(initial: String, ownerWindow: Long?): String? = WindowsFolderPicker.choose(initial, ownerWindow, ::localPath, powershell)

    override val settingsKeyPrefix = "dpapi:"
    override fun protectSettings(value: String, decrypt: Boolean): String {
        val operation = if (decrypt) "Unprotect" else "Protect"
        val script = "Add-Type -AssemblyName System.Security; " +
            "[Convert]::ToBase64String([Security.Cryptography.ProtectedData]::$operation(" +
            "[Convert]::FromBase64String([Console]::In.ReadToEnd().Trim())," +
            "[Text.Encoding]::UTF8.GetBytes('Reduction settings v1'),[Security.Cryptography.DataProtectionScope]::CurrentUser))"
        val process = ProcessBuilder(powershell.path, "-NoProfile", "-NonInteractive", "-Command", script).start()
        try {
            process.outputStream.bufferedWriter().use { it.write(value) }
            check(process.waitFor(15, TimeUnit.SECONDS) && process.exitValue() == 0) { "系统密钥保护不可用" }
            return process.inputStream.bufferedReader().use { it.readText().trim() }.also { require(it.isNotEmpty()) }
        } finally { if (process.isAlive) process.destroyForcibly() }
    }

    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> =
        listOf(File(windowsDir, "System32/wsl.exe").path) +
            (if (rootDirectory) listOf("--cd", "/") else emptyList()) + "--exec" + arguments

    override fun nativeWorkerExecutor(data: File): WorkerExecutor =
        WindowsAgentLauncher(File(data, "native-agent-runs"), this)

    override fun packageIdentity(): JSONObject? = WindowsPackage.identity

    override fun reveal(file: File) {
        val target = file.canonicalFile
        ProcessBuilder(explorer.path, "/select,", target.path).start()
    }

    override fun inspectPanel(resourceText: (String) -> String): JSONObject {
        val script = resourceText("inspect-panel.ps1")
        val command = Base64.getEncoder().encodeToString(script.toByteArray(StandardCharsets.UTF_16LE))
        val process = ProcessBuilder(powershell.path, "-NoProfile", "-NonInteractive", "-EncodedCommand", command)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        if (!process.waitFor(10, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            error("窗口检查超时")
        }
        val output = process.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        return if (process.exitValue() == 0) JSONObject(output.trim()) else JSONObject().put("error", "窗口不可读取")
    }

}

