package com.mindtravel.reduction.checks.desktopwsl

import com.mindtravel.reduction.app.desktopsuperagent.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.testCards
import com.mindtravel.reduction.plugin.device.desktopcapture.CaptureWindowTool
import com.mindtravel.reduction.plugin.tool.github.GitHubTool
import com.mindtravel.reduction.app.desktophost.host.WorkspaceFolderPicker
import com.mindtravel.reduction.app.desktophost.host.copyCardExport

import com.sun.net.httpserver.HttpServer
import java.awt.Component
import java.awt.Container
import java.awt.Toolkit
import java.awt.Window
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import javax.swing.JFileChooser
import javax.swing.SwingUtilities
import javax.swing.Timer

/** Run with linux-desktop-ui.sh on its private X server and profile. */
object LinuxDesktopUiProbe {
    @JvmStatic fun main(args: Array<String>) {
        val display = System.getenv("REDUCTION_TEST_DISPLAY")
        check(System.getProperty("os.name") == "Linux" && !display.isNullOrBlank() && display == System.getenv("DISPLAY"))
        val dir = File(args[0]).canonicalFile
        if (args.size == 2) return readClipboard(File(dir, args[1]))

        val file = File(dir, "图 space.png")
        ImageIO.write(BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB).apply { setRGB(1, 0, 0xff0000) }, "png", file)
        for (export in listOf(file, File(dir, "文 档.md").apply { writeText("text") })) {
            check(copyCardExport(export))
            val reader = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path, "-cp",
                System.getProperty("java.class.path"), javaClass.name, dir.path, export.name).inheritIO().start()
            check(reader.waitFor(10, TimeUnit.SECONDS) && reader.exitValue() == 0)
        }
        check(!copyCardExport(File(dir, "missing")))
        println("PASS a second Linux process pasted the file list and image pixels")

        for (approve in listOf(true, false)) {
            SwingUtilities.invokeLater {
                Timer(50) { event ->
                    val chooser = Window.getWindows().filter(Window::isShowing).firstNotNullOfOrNull(::findPicker)
                    if (chooser != null) {
                        (event.source as Timer).stop()
                        check(chooser.currentDirectory.canonicalFile == dir && chooser.fileSelectionMode == JFileChooser.DIRECTORIES_ONLY)
                        if (approve) {
                            chooser.selectedFile = dir
                            chooser.approveSelection()
                        } else chooser.cancelSelection()
                    }
                }.start()
            }
            check(WorkspaceFolderPicker.choose(dir.path, 12345L) == (if (approve) dir.path else null))
        }
        println("PASS Linux picker selected and cancelled with a foreign owner handle")

        DesktopRuntime.company.openFolder(dir)
        val receipt = File(dir, "folder-opened")
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (receipt.length() == 0L && System.nanoTime() < deadline) Thread.sleep(20)
        check(receipt.readText().trimEnd() == dir.path)
        println("PASS XDG dispatched the selected folder to its registered file manager")

        val disguised = File(dir, "chrome").apply { writeBytes(byteArrayOf(77, 90, 0, 0)); setExecutable(true) }
        check(!DesktopRuntime.platform.browser.isHostBrowser(disguised))
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val html = "<html><body style='background:#00ff00'>Capture fixture</body></html>".toByteArray()
            exchange.responseHeaders.set("Content-Type", "text/html")
            exchange.sendResponseHeaders(200, html.size.toLong())
            exchange.responseBody.use { it.write(html) }
        }
        server.start()
        try {
            val capture = CaptureWindowTool({ "http://127.0.0.1:${server.address.port}" }, dir, DesktopRuntime.platform.browser)
            val result = capture.execute("""{"width":320,"height":240,"scale":1}""")
            val bytes = java.util.Base64.getDecoder().decode(capture.pictures().singleOrNull()?.base64 ?: error(result))
            val image = ImageIO.read(bytes.inputStream())
            check(image.width == 320 && image.height == 240 && image.getRGB(30, 100) and 0xffffff == 0x00ff00)
        } finally {
            server.stop(0)
        }
        println("PASS Linux Chrome rendered a local fixture and a Windows executable was rejected")

        val originalProxy = java.net.ProxySelector.getDefault()
        val closedPort = java.net.ServerSocket(0).use { it.localPort }
        try {
            java.net.ProxySelector.setDefault(java.net.ProxySelector.of(InetSocketAddress("127.0.0.1", closedPort)))
            val tool = GitHubTool(com.mindtravel.reduction.plugin.standard.cards.tools.MaintainedCardLibrary(testCards(File(dir, "test-cards"))))
            val failure = runCatching { tool.execute("""{"kind":"issues","repo":"example/repo"}""") }.exceptionOrNull()
            check(failure is java.io.IOException) { "Expected Linux HTTP error, received $failure" }
        } finally {
            java.net.ProxySelector.setDefault(originalProxy)
        }
        println("PASS GitHub metadata returned the Linux network failure when the local proxy refused the request")
    }

    private fun findPicker(component: Component): JFileChooser? = when (component) {
        is JFileChooser -> component
        is Container -> component.components.firstNotNullOfOrNull(::findPicker)
        else -> null
    }

    private fun readClipboard(file: File) {
        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
        check(clipboard.getData(DataFlavor.javaFileListFlavor) == listOf(file))
        check(clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor) == (file.extension == "png"))
        if (file.extension == "png") {
            val image = clipboard.getData(DataFlavor.imageFlavor) as java.awt.Image
            val rendered = BufferedImage(2, 1, BufferedImage.TYPE_INT_RGB)
            val graphics = rendered.createGraphics()
            try { check(graphics.drawImage(javax.swing.ImageIcon(image).image, 0, 0, null)) } finally { graphics.dispose() }
            check(rendered.getRGB(1, 0) and 0xffffff == 0xff0000)
        }
    }
}
