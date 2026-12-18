package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.runtime.platform.AccountRuntime
import com.mindtravel.reduction.runtime.platform.BrowserRuntime
import com.mindtravel.reduction.runtime.platform.DesktopAudio
import com.mindtravel.reduction.runtime.platform.DesktopFiles
import com.mindtravel.reduction.runtime.platform.DesktopPaths
import com.mindtravel.reduction.runtime.platform.DesktopPlatform
import com.mindtravel.reduction.runtime.platform.DesktopPresentation
import com.mindtravel.reduction.runtime.process.ChildProcesses
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What every desktop platform shares: one object answers for all of its parts, runs Python the
 * same way and checks a chosen folder the same way. The operating system details stay in the
 * concrete platform.
 */
abstract class StandardDesktopPlatform : StandardDesktopPaths(), DesktopPlatform, DesktopFiles, DesktopAudio,
    AccountRuntime, BrowserRuntime, DesktopPresentation {
    final override val paths: DesktopPaths get() = this
    final override val files: DesktopFiles get() = this
    final override val audio: DesktopAudio get() = this
    final override val account: AccountRuntime get() = this
    final override val browser: BrowserRuntime get() = this
    final override val ui: DesktopPresentation get() = this

    /** The CARD worker in a source checkout. */
    protected fun sourceCardProgram(): File = root.resolve("app/desktop-host/card").takeIf { it.isDirectory }
        ?: error("CARD worker is missing from app/desktop-host/card")

    protected val configuredPython: String?
        get() = System.getenv(PYTHON_EXECUTABLE_VARIABLE)?.takeIf(String::isNotBlank)

    /** Starts [script] (a `desktop/card/` path or one under [root]) with the environment every platform gives it. */
    protected fun startPython(executable: String, script: String, directory: File, extra: Map<String, String> = emptyMap()): Process {
        val scriptFile = if (script.startsWith(CARD_SCRIPTS)) cardProgramDirectory.resolve(script.removePrefix(CARD_SCRIPTS))
            else root.resolve(script)
        return ChildProcesses.register(ProcessBuilder(executable, "-B", "-X", "utf8", scriptFile.path)
            .directory(directory).redirectErrorStream(true)
            .apply {
                environment().putAll(extra)
                environment()["PYTHONUTF8"] = "1"
                environment()["REDUCTION_DATA_DIR"] = dataDir.path
                environment()["REDUCTION_CONFIG_DIR"] = configDir.path
                if (script == "desktop/card/files.py") environment()["REDUCTION_CARD_READERS_DIR"] =
                    toolDirectory("REDUCTION_CARD_READERS_DIR", "card-readers").path
            }.start())
    }

    protected fun isCardScript(script: String) = script.startsWith(CARD_SCRIPTS)

    /** Opens [folder] with the system's file manager [opener]. */
    protected fun openFolderWith(opener: String, folder: File) {
        val directory = folder.canonicalFile
        require(directory.isDirectory) { "所选文件夹不可用" }
        ProcessBuilder(opener, directory.path)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
    }

    /** Shows one folder picker at a time and returns the chosen folder's canonical path, or null when cancelled. */
    protected fun chooseFolderOnce(initial: String, pick: (start: File?) -> File?): String? {
        check(choosingFolder.compareAndSet(false, true)) { "文件夹选择器已打开" }
        try {
            val start = initial.takeIf(String::isNotBlank)?.let(::localPath)?.takeIf { it.isAbsolute && it.isDirectory }
            val dir = pick(start) ?: return null
            check(dir.isAbsolute && dir.isDirectory) { "所选文件夹不可用" }
            return dir.canonicalPath
        } finally { choosingFolder.set(false) }
    }

    private companion object {
        const val CARD_SCRIPTS = "desktop/card/"
        val choosingFolder = AtomicBoolean()
    }
}
