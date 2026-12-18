package com.mindtravel.reduction.platform.windows

import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.DesktopExecution
import com.mindtravel.reduction.runtime.platform.MicrophoneInput
import com.mindtravel.reduction.runtime.platform.PcmAudioProcesses
import com.mindtravel.reduction.runtime.platform.WorkspaceSandboxFactory
import com.mindtravel.reduction.platform.desktopcommon.DesktopCompanyPlatform
import com.mindtravel.reduction.platform.desktopcommon.StandardDesktopPlatform
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.nio.charset.StandardCharsets
import java.util.Base64
import java.util.concurrent.TimeUnit

class WindowsDesktopPlatform : StandardDesktopPlatform(), DesktopExecution {
    override val execution: DesktopExecution get() = this
    override val accountSupported = true
    override fun company(supervisors: WorkspaceSandboxFactory): CompanyPlatform = DesktopCompanyPlatform(this, supervisors)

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
            ?: sourceCardProgram()

    override fun python(script: String, useConfiguredReader: Boolean): Process {
        val bundle = packagedCards.takeIf { isCardScript(script) }
        val configured = configuredPython
        val executable = if (bundle != null && !(useConfiguredReader && configured != null)) {
            File(bundle, "python/python.exe").path
        } else configured ?: "python.exe"
        val tools = if (bundle == null) emptyMap() else mapOf(
            "REDUCTION_NODE" to File(bundle, "node/node.exe").path,
            "REDUCTION_CARD_PANDOC" to File(bundle, "pandoc/pandoc.exe").path)
        return startPython(executable, script, bundle ?: root, tools)
    }

    override fun localPath(path: String): File {
        if (Regex("""/mnt/[A-Za-z](/.*)?""").matches(path)) return File(path[5] + ":/" + path.drop(7))
        return File(path)
    }

    override fun openFolder(folder: File) = openFolderWith(explorer.path, folder)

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

    override fun confirmPrivateJpg(path: String) = confirmWindowsPrivateJpg(path, powershell)
    override fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean = copyWindowsExport(file, usePublishedFile, powershell)
    override fun chooseFolder(initial: String, ownerWindow: Long?): String? = chooseFolderOnce(initial) { start -> chooseWindowsFolder(start, ownerWindow, powershell) }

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

