package com.mindtravel.reduction.platform.desktopcommon.cards

import com.mindtravel.reduction.platform.desktopcommon.DesktopCompanyPlatform
import com.mindtravel.reduction.runtime.api.workflow.WorkerExecutor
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
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import javax.imageio.ImageIO
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopCompanyPlatformCardPageSlicerTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test fun thePortHostsUseSlicesATallPngIntoMoreThanOnePage() {
        val file = temporary.newFile("card.png")
        file.writeBytes(png(8, 3200))
        val platform = DesktopCompanyPlatform(FakeDesktop(temporary.newFolder("desktop")), WorkspaceSupervisorFactory { error("unused") })

        assertTrue(platform.cardPageSlicer.pageCount(file) > 1)
        assertNotNull(platform.cardPageSlicer.slice(file, 1, 1600))
        assertNotNull(platform.cardPageSlicer.slice(file, 2, 1600))
    }

    private fun png(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) {
            val value = if (y < 1600) Color.RED.rgb else Color.BLUE.rgb
            for (x in 0 until width) image.setRGB(x, y, value)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "png", it) }.toByteArray()
    }

    private class FakeDesktop(root: File) : DesktopPlatform {
        override val paths: DesktopPaths = object : DesktopPaths {
            override val root = root
            override val configDir = File(root, "config")
            override val dataDir = File(root, "data")
            override val toolsDir = File(root, "tools")
            override fun toolDirectory(variable: String, name: String) = File(toolsDir, name)
            override val cardProgramDirectory = File(root, "cards")
            override fun localPath(path: String) = File(path)
        }
        override val files: DesktopFiles = object : DesktopFiles {
            override fun openFolder(folder: File) = unused()
            override fun reveal(file: File) = unused()
            override fun chooseFolder(initial: String, ownerWindow: Long?): String? = unused()
            override fun copyCardExport(file: File, usePublishedFile: Boolean) = unused()
        }
        override val audio: DesktopAudio = object : DesktopAudio {
            override fun systemAudio(): PcmAudioProcesses? = unused()
            override fun microphones(directory: File): MicrophoneInput? = unused()
            override val supportsRealtimeVoice = false
        }
        override val execution: DesktopExecution = object : DesktopExecution {
            override val nativeWorkspacePaths = false
            override fun python(script: String, useConfiguredReader: Boolean): Process = unused()
            override fun linuxCommand(arguments: List<String>, rootDirectory: Boolean) = arguments
            override fun nativeWorkerExecutor(data: File): WorkerExecutor? = unused()
        }
        override val account: AccountRuntime = object : AccountRuntime {
            override val accountSupported = false
            override val settingsKeyPrefix = ""
            override fun protectSettings(value: String, decrypt: Boolean) = value
        }
        override val browser: BrowserRuntime = object : BrowserRuntime {
            override fun browserCandidates() = emptyList<String>()
            override fun isHostBrowser(file: File) = false
            override fun openBrowser(uri: URI) = unused()
        }
        override val git: GitRuntime = object : GitRuntime {
            override fun gitVerification(root: String, writable: Boolean, config: List<String>) = emptyList<String>()
        }
        override fun company(supervisors: WorkspaceSupervisorFactory): CompanyPlatform = DesktopCompanyPlatform(this, supervisors)
        override val ui: DesktopPresentation = object : DesktopPresentation {
            override fun prepareSockets() = unused()
            override fun checkStartup() = unused()
            override fun packageIdentity(): JSONObject? = null
            override fun inspectPanel(resourceText: (String) -> String): JSONObject = unused()
        }

        private fun unused(): Nothing = error("Unused by the card page slicer port")
    }
}
