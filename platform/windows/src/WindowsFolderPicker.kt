package com.mindtravel.reduction.platform.windows

import java.io.File
import java.util.Base64

/** Shows the Windows folder dialog; null when the user cancels. */
internal fun chooseWindowsFolder(start: File?, ownerWindow: Long?, powershell: File): File? {
    // The shipped script starts with a UTF-8 BOM so Windows PowerShell reads its Chinese
    // title correctly; the encoded command does not need the marker in front of the text.
    val script = checkNotNull(WindowsDesktopPlatform::class.java.getResourceAsStream("/choose-workspace-folder.ps1")).bufferedReader()
        .use { it.readText() }.removePrefix("\uFEFF")
    val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
    val process = ProcessBuilder(powershell.path, "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-STA", "-EncodedCommand", encoded)
        .apply {
            environment()["REDUCTION_PICKER_START"] = start?.canonicalPath.orEmpty()
            environment()["REDUCTION_PICKER_OWNER"] = ownerWindow?.toString().orEmpty()
        }
        .redirectError(ProcessBuilder.Redirect.DISCARD).start()
    val result = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trimEnd('\r', '\n') }
    check(process.waitFor() == 0) { "无法打开系统文件夹选择器" }
    return result.takeIf(String::isNotEmpty)?.let(::File)
}
