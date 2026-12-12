package com.mindtravel.reduction.platform.wsl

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
import com.mindtravel.reduction.platform.desktopcommon.PosixGitRuntime
import com.mindtravel.reduction.platform.desktopcommon.PYTHON_EXECUTABLE_VARIABLE


import com.mindtravel.reduction.platform.desktopcommon.StandardDesktopPaths

import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutor
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import java.io.File
import java.net.URI

class WslDesktopPlatform : StandardDesktopPaths(), DesktopPlatform, DesktopFiles, DesktopAudio, DesktopExecution, AccountRuntime, BrowserRuntime, DesktopPresentation {
    override val paths: DesktopPaths get() = this
    override val files: DesktopFiles get() = this
    override val audio: DesktopAudio get() = this
    override val execution: DesktopExecution get() = this
    override val account: AccountRuntime get() = this
    override val accountSupported = false
    override val browser: BrowserRuntime get() = this
    override val git: GitRuntime get() = PosixGitRuntime
    override fun company(supervisors: WorkspaceSupervisorFactory): CompanyPlatform = DesktopCompanyPlatform(this, supervisors)
    override val ui: DesktopPresentation get() = this

    override val nativeWorkspacePaths = false
    override val cardProgramDirectory: File
        get() = root.resolve("app/desktop-host/card").takeIf { it.isDirectory }
            ?: error("CARD worker is missing from app/desktop-host/card")

    override fun python(script: String, useConfiguredReader: Boolean): Process {
        val isCard = script.startsWith("desktop/card/")
        val configured = System.getenv(PYTHON_EXECUTABLE_VARIABLE)?.takeIf(String::isNotBlank)
        val executable = configured ?: "python3"
        val scriptFile = if (isCard) cardProgramDirectory.resolve(script.removePrefix("desktop/card/")) else root.resolve(script)
        return ProcessBuilder(executable, "-B", "-X", "utf8", scriptFile.path)
            .directory(root).redirectErrorStream(true)
            .apply {
                environment()["PYTHONUTF8"] = "1"
                environment()["REDUCTION_DATA_DIR"] = dataDir.path
                environment()["REDUCTION_CONFIG_DIR"] = configDir.path
                if (script == "desktop/card/files.py") environment()["REDUCTION_CARD_READERS_DIR"] =
                    toolDirectory("REDUCTION_CARD_READERS_DIR", "card-readers").path
            }.start()
    }

    override fun localPath(path: String): File {
        if (Regex("""^[A-Za-z]:[\\/].*""").matches(path))
            return File("/mnt/" + path[0].lowercaseChar() + "/" + path.substring(3).replace('\\', '/'))
        return File(path)
    }

    override fun openFolder(folder: File) {
        val directory = folder.canonicalFile
        require(directory.isDirectory) { "所选文件夹不可用" }
        ProcessBuilder("xdg-open", directory.path)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    }

    override fun prepareSockets() = Unit
    override fun checkStartup() = Unit

    override fun browserCandidates(): List<String> {
        val searchPath = System.getenv("PATH").orEmpty().split(File.pathSeparator)
            .filter(String::isNotBlank).map(::File).filter(File::isAbsolute)
        return listOf("google-chrome", "google-chrome-stable", "chromium", "chromium-browser")
            .flatMap { name -> searchPath.map { directory -> File(directory, name).path } }
            .distinct()
    }

    override fun isHostBrowser(file: File): Boolean {
        if (!file.isFile || !file.canExecute()) return false
        return runCatching {
            file.inputStream().use {
                val header = it.readNBytes(4)
                header.contentEquals(byteArrayOf(0x7f, 69, 76, 70)) ||
                    (header.size >= 2 && header[0] == '#'.code.toByte() && header[1] == '!'.code.toByte())
            }
        }.getOrDefault(false)
    }

    override fun openBrowser(uri: URI) {
        ProcessBuilder("xdg-open", uri.toASCIIString()).start()
    }

    override fun systemAudio(): PcmAudioProcesses? {
        val own = toolDirectory("REDUCTION_AUDIO_DIR", "audio")
        val libraries = File(own, "usr/lib/x86_64-linux-gnu").path
        val candidates = listOf(File(own, "usr/bin/pacat") to "$libraries:$libraries/pulseaudio") +
            System.getenv("PATH").orEmpty().split(':').map { File(it, "pacat") to "" }
        for ((tool, libraryPath) in candidates) {
            if (!tool.canExecute()) continue
            fun start(vararg args: String): Process =
                ProcessBuilder(listOf(tool.path) + args +
                    listOf("--raw", "--format=s16le", "--channels=1", "--client-name=Reduction"))
                    .redirectError(ProcessBuilder.Redirect.DISCARD).apply {
                        if (libraryPath.isNotEmpty()) environment()["LD_LIBRARY_PATH"] = libraryPath
                    }.start()
            val playRate = "--rate=" + PcmAudioProcesses.PLAY_RATE
            val probe = runCatching { start("--playback", playRate) }.getOrNull() ?: continue
            val alive = try {
                Thread.sleep(400)
                probe.isAlive
            } finally { probe.destroyForcibly() }
            if (alive) return PcmAudioProcesses(
                playback = { start("--playback", playRate, "--latency-msec=80") },
                recording = { start("--record", "--rate=" + PcmAudioProcesses.RECORD_RATE,
                    "--latency-msec=20", "--process-time-msec=10") }
            )
        }
        return null
    }
    override fun microphones(directory: File): MicrophoneInput? = null
    override val supportsRealtimeVoice = false

    override fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean = copyCardExportAwt(file)
    override fun chooseFolder(initial: String, ownerWindow: Long?): String? = WslFolderPicker.choose(initial, ::localPath)

    override val settingsKeyPrefix = "private:"
    override fun protectSettings(value: String, decrypt: Boolean): String = value

    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> {
        if (!File("/proc/self").isDirectory) throw ToolProblem("executor_unavailable", "需要 Linux 或 WSL 的 Bash 和 Bubblewrap")
        return arguments
    }

    override fun nativeWorkerExecutor(data: File): WorkerExecutor? = null

    override fun packageIdentity(): JSONObject? = null

    override fun reveal(file: File) {
        val target = file.canonicalFile
        ProcessBuilder("xdg-open", (if (target.isDirectory) target else target.parentFile).path).start()
    }

    override fun inspectPanel(resourceText: (String) -> String): JSONObject =
        JSONObject().put("error", "窗口检查仅在 Windows 桌面可用")

}
