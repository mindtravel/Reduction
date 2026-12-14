package com.mindtravel.reduction.platform.windows

import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicBoolean

internal object WindowsFolderPicker {
    private val showing = AtomicBoolean()

    private fun guarded(action: () -> String?): String? {
        check(showing.compareAndSet(false, true)) { "文件夹选择器已打开" }
        return try { action() } finally { showing.set(false) }
    }

    private fun checkPath(dir: File?): String? {
        if (dir == null) return null
        check(dir.isAbsolute && dir.isDirectory) { "所选文件夹不可用" }
        return dir.canonicalPath
    }

    private fun chooseWith(builder: ProcessBuilder): File? {
        val process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start()
        val result = process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trimEnd('\r','\n') }
        check(process.waitFor() == 0) { "无法打开系统文件夹选择器" }
        return result.takeIf(String::isNotEmpty)?.let(::File)
    }

    fun choose(initial: String, ownerWindow: Long?, localPath: (String) -> File, powershell: File): String? = guarded {
        val start = initial.takeIf(String::isNotBlank)?.let(localPath)?.takeIf { it.isAbsolute && it.isDirectory }
        // The shipped script starts with a UTF-8 BOM so Windows PowerShell reads its Chinese
        // title correctly; the encoded command does not need the marker in front of the text.
        val script = checkNotNull(javaClass.getResourceAsStream("/choose-workspace-folder.ps1")).bufferedReader()
            .use { it.readText() }.removePrefix("\uFEFF")
        val encoded = Base64.getEncoder().encodeToString(script.toByteArray(Charsets.UTF_16LE))
        val builder = ProcessBuilder(powershell.path, "-NoProfile", "-NonInteractive", "-WindowStyle", "Hidden", "-STA", "-EncodedCommand", encoded)
            .apply {
                environment()["REDUCTION_PICKER_START"] = start?.canonicalPath.orEmpty()
                environment()["REDUCTION_PICKER_OWNER"] = ownerWindow?.toString().orEmpty()
            }
        checkPath(chooseWith(builder))
    }

}
