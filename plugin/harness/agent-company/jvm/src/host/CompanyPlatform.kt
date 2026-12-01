package com.mindtravel.reduction.desktop

import java.io.File
import java.util.ServiceLoader

/** Operating-system services supplied by the desktop host that loads Company. */
interface CompanyPlatform : ToolProcessPlatform {
    val configDir: File
    val cardProgramDirectory: File
    val powershell: File
    fun python(script: String, useConfiguredReader: Boolean = false): Process
    fun openFolder(folder: File)
    fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean
}

internal object CompanyHost {
    val platform: CompanyPlatform by lazy {
        ServiceLoader.load(CompanyPlatform::class.java).singleOrNull()
            ?: error("The desktop host must provide one Company platform adapter")
    }
}
