package com.mindtravel.reduction.runtime.api.io

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.NoSuchFileException

class AtomicFilesTest {
    @get:Rule
    val directory = TemporaryFolder()

    @Test
    fun replacementInstallsTheStagedContents() {
        val destination = directory.newFile("record.json").apply { writeText("""{"saved":1}""") }
        val staged = directory.newFile("record.tmp").apply { writeText("""{"saved":2}""") }

        destination.installFrom(staged)

        assertEquals("""{"saved":2}""", destination.readText())
        assertFalse(staged.exists())
    }

    @Test
    fun failedReplacementLeavesTheLastGoodFileReadable() {
        val destination = directory.newFile("record.json").apply { writeText("""{"saved":1}""") }
        val missing = File(directory.root, "record.tmp")

        assertThrows(NoSuchFileException::class.java) { destination.installFrom(missing) }

        assertEquals("""{"saved":1}""", File(directory.root, "record.json").readText())
    }
}
