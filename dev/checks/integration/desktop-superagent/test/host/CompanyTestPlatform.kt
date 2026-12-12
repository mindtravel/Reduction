package com.mindtravel.reduction.checks.desktopsuperagent.host

import com.mindtravel.reduction.runtime.api.cards.CardPageSlicer
import com.mindtravel.reduction.runtime.platform.CompanyPlatform



import java.io.File
import java.nio.file.Files

/** Local process services for plugin contracts, with a separate settings directory for each test JVM. */
class CompanyTestPlatform(real: CompanyPlatform) : CompanyPlatform by real {
    override val windows = File.separatorChar == 92.toChar()
    override val configDir: File by lazy { Files.createTempDirectory("company-test-config").toFile().apply { deleteOnExit() } }
    override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean): List<String> {
        if (!windows) return arguments
        val launcher = File(System.getenv("SystemRoot"), "System32/wsl.exe")
        val directory = if (rootDirectory) listOf("--cd", "/") else emptyList()
        return listOf(launcher.path) + directory + "--exec" + arguments
    }
    override fun localPath(path: String): File = File(path)
    override val cardProgramDirectory: File get() = error("Card rendering requires its integration fixture")
    override val cardPageSlicer: CardPageSlicer = SinglePageSlicer
    override fun python(script: String, useConfiguredReader: Boolean): Process = error("Python requires its integration fixture")
    override fun openFolder(folder: File): Unit = error("Opening a desktop window is outside the plugin fixture")
    override fun copyCardExport(file: File, usePublishedFile: Boolean): Boolean = error("Clipboard requires its integration fixture")
}

/** Test platforms pass the rendered file through unchanged when they do not exercise page slicing. */
internal object SinglePageSlicer : CardPageSlicer {
    override fun pageCount(file: File): Int = 1
    override fun slice(file: File, page: Int, heightPx: Int): ByteArray? = if (page == 1) file.readBytes() else null
}
