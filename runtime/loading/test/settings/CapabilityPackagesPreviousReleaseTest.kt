package com.mindtravel.reduction.runtime.loading.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class CapabilityPackagesPreviousReleaseTest {
    @Test
    fun handWrittenVersionOneSampleKeepsItsPackages() {
        val sample = File(requireNotNull(javaClass.getResource("/capability-packages-v1.json")).toURI())
        val directory = Files.createTempDirectory("capability-sample").toFile()
        try {
            sample.copyTo(File(directory, "capability-packages-v1.json"))
            val installed = CapabilityPackages(directory).installed()

            assertEquals(listOf("ext-sample"), installed.map { it.id })
            assertEquals("tool", installed.single().kind)
            assertEquals(1, installed.single().version)
            assertTrue(installed.single().enabled)
            assertEquals("sample-epoch", installed.single().epoch)
        } finally {
            directory.deleteRecursively()
        }
    }
}
