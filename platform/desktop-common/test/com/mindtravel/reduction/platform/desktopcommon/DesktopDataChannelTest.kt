package com.mindtravel.reduction.platform.desktopcommon

import com.mindtravel.reduction.runtime.platform.DesktopPaths
import java.io.File
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopDataChannelTest {
    @get:Rule
    val temporary = TemporaryFolder()

    @Test
    fun previewRefusesAPlatformThatCannotReportItsDefaults() {
        val paths = FakePaths(
            dataDir = temporary.newFolder("data"),
            configDir = temporary.newFolder("config"),
        )
        val error = assertThrows(IllegalStateException::class.java) {
            verifyDesktopDataChannel(paths, "preview")
        }
        assertTrue(error.message!!.contains("cannot confirm"))
        assertTrue(error.message!!.contains(paths.dataDir.absolutePath))
    }

    @Test
    fun personalAllowsAPlatformThatCannotReportItsDefaults() {
        val paths = FakePaths(
            dataDir = temporary.newFolder("data"),
            configDir = temporary.newFolder("config"),
        )
        assertTrue(verifyDesktopDataChannel(paths, "personal"))
        assertTrue(verifyDesktopDataChannel(paths, null))
    }

    @Test
    fun anUnknownChannelIsRejected() {
        val paths = FakePaths(
            dataDir = temporary.newFolder("data"),
            configDir = temporary.newFolder("config"),
        )
        val error = assertThrows(IllegalArgumentException::class.java) {
            verifyDesktopDataChannel(paths, "preveiw")
        }
        assertTrue(error.message!!.contains("preveiw"))
    }

    private class FakePaths(
        override val dataDir: File,
        override val configDir: File,
    ) : DesktopPaths {
        override val root: File = dataDir
        override val toolsDir: File = dataDir
        override val cardProgramDirectory: File = File(dataDir, "cards")

        override fun toolDirectory(variable: String, name: String): File = File(toolsDir, name)

        override fun localPath(path: String): File = File(path)
    }
}
