package com.mindtravel.reduction.desktop

import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

internal object WorkspaceFolderPicker {
    private val showing = AtomicBoolean()

    fun choose(initial: String, ownerWindow: Long?): String? {
        check(showing.compareAndSet(false,true)) { "文件夹选择器已打开" }
        try {
            val start = initial.takeIf(String::isNotBlank)?.let(DesktopRuntime::localPath)?.takeIf { it.isAbsolute && it.isDirectory }
            val windowsPanelOnWsl = !DesktopRuntime.windows && ownerWindow != null && DesktopRuntime.powershell.isFile
            val builder = if (DesktopRuntime.windows || windowsPanelOnWsl) {
                val script = checkNotNull(javaClass.getResourceAsStream("/choose-workspace-folder.ps1")).bufferedReader().use { it.readText() }
                val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
                ProcessBuilder(DesktopRuntime.powershell.path, "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-STA", "-EncodedCommand", encoded)
                    .apply {
                        environment()["REDUCTION_PICKER_START"] = start?.let(DesktopRuntime::windowsPath).orEmpty()
                        environment()["REDUCTION_PICKER_OWNER"] = ownerWindow?.toString().orEmpty()
                        if (windowsPanelOnWsl) {
                            environment()["WSLENV"] = listOfNotNull(environment()["WSLENV"]?.takeIf(String::isNotBlank),
                                "REDUCTION_PICKER_START", "REDUCTION_PICKER_OWNER").joinToString(":")
                        }
                    }
            } else if (System.getProperty("os.name").startsWith("Mac")) {
                ProcessBuilder("osascript", "-e", "try\nPOSIX path of (choose folder with prompt \"选择工作区文件夹\")\non error number -128\nreturn \"\"\nend try")
            } else {
                ProcessBuilder(buildList {
                    addAll(listOf("zenity","--file-selection","--directory","--title=选择工作区文件夹"))
                    if (start != null) add("--filename=" + start.path + File.separator)
                })
            }
            val process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
            val result = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trimEnd('\r','\n') }
            val status = process.waitFor()
            if (status == 1 && builder.command().first() == "zenity") return null
            check(status == 0) { "无法打开系统文件夹选择器" }
            if (result.isEmpty()) return null
            val dir = if (windowsPanelOnWsl) {
                val convert = ProcessBuilder("wslpath", "-u", result).start()
                val path = convert.inputStream.bufferedReader().use { it.readText().trimEnd('\r','\n') }
                check(convert.waitFor() == 0) { "所选文件夹不可用" }
                File(path)
            } else File(result)
            check(dir.isAbsolute && dir.isDirectory) { "所选文件夹不可用" }
            return dir.canonicalPath
        } finally {
            showing.set(false)
        }
    }
}
