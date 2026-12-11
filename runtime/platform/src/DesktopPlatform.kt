package com.mindtravel.reduction.runtime.platform

import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutor
import org.json.JSONObject
import java.io.File

/** Capability entry points supplied by the selected desktop launcher. */
interface DesktopPlatform {
    val paths: DesktopPaths
    val files: DesktopFiles
    val audio: DesktopAudio
    val execution: DesktopExecution
    val account: AccountRuntime
    val browser: BrowserRuntime
    val git: GitRuntime
    fun company(supervisors: WorkspaceSupervisorFactory): CompanyPlatform
    val ui: DesktopPresentation
}

interface DesktopPaths : PlatformPaths {
    val root: File
    val configDir: File
    val dataDir: File
    val toolsDir: File
    fun toolDirectory(variable: String, name: String): File
    val cardProgramDirectory: File

    /**
     * Refuses to continue when [channel] is a preview and these directories are the user's real data.
     * [channel] is the value of REDUCTION_CHANNEL, or null when it is unset. A platform that cannot tell
     * where the real data lives must refuse every preview.
     */
    fun verifyDataChannel(channel: String?) {
        check(channel?.trim()?.lowercase() != "preview") {
            "Preview builds cannot run on a platform that cannot confirm its data directories are isolated: " + dataDir.absolutePath
        }
    }
}

interface DesktopFiles {
    fun openFolder(folder: File)
    fun reveal(file: File)
    fun chooseFolder(initial: String, ownerWindow: Long?): String?
    fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean
}

interface DesktopAudio {
    fun systemAudio(): PcmAudioProcesses?
    fun microphones(directory: File): MicrophoneInput?
    val supportsRealtimeVoice: Boolean
}

interface DesktopExecution {
    val nativeWorkspacePaths: Boolean
    fun python(script: String, useConfiguredReader: Boolean = false): Process
    fun nativeWorkerExecutor(data: File): WorkerExecutor?
}

/** Linux/WSL-only process entry points; the Windows launcher must not implement this. */
interface LinuxDesktopExecution : DesktopExecution {
    fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String>
}

interface DesktopPresentation {
    fun prepareSockets()
    fun checkStartup()
    fun packageIdentity(): JSONObject?
    fun inspectPanel(resourceText: (String) -> String): JSONObject
}

interface MicrophoneInput {
    fun captureInput(): String?
    fun settings(change: JSONObject): JSONObject
}


class PcmAudioProcesses(val playback: () -> Process, val recording: (String?) -> Process) {
    companion object {
        const val PLAY_RATE = 24_000
        const val RECORD_RATE = 16_000
    }
}
