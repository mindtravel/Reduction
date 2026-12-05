package com.mindtravel.reduction.app.desktopsuperagent.host

import java.io.File
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkspaceCardLibrariesTest {
    @get:Rule val folder = TemporaryFolder()

    private val id = "library-id"
    private val oldBase get() = File(folder.root, "workspace-chiefs/card-libraries")
    private val currentBase get() = File(folder.root, "workspaces/card-libraries")
    private val oldLibrary get() = File(oldBase, id)
    private val currentLibrary get() = File(currentBase, id)

    private fun createLibrary(directory: File, marker: String) {
        File(directory, "cards").mkdirs()
        File(directory, "work.sqlite3").writeText("ledger-" + marker)
        File(directory, "cards/" + marker + ".md").writeText("card-" + marker)
    }

    @Test fun wl01MovesTheOnlyLibraryAndLeavesSiblingDataAlone() {
        createLibrary(oldLibrary, "legacy")
        val sibling = File(folder.root, "workspace-chiefs/tickets.sqlite3").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3, 4))
        }
        val siblingBytes = sibling.readBytes()
        val card = File(oldLibrary, "cards/legacy.md").readText()
        val reports = mutableListOf<String>()

        val opened = workspaceCardLibrary(folder.root, id, report = { reports += it })

        assertEquals(currentLibrary, opened)
        assertTrue(currentLibrary.isDirectory)
        assertFalse(oldLibrary.exists())
        assertEquals(card, File(currentLibrary, "cards/legacy.md").readText())
        assertEquals("ledger-legacy", File(currentLibrary, "work.sqlite3").readText())
        assertArrayEquals(siblingBytes, sibling.readBytes())
        assertTrue(reports.isEmpty())
    }

    @Test fun wl02UsesTheCurrentLibraryWithoutMovingAnything() {
        createLibrary(currentLibrary, "current")
        val reports = mutableListOf<String>()

        val opened = workspaceCardLibrary(folder.root, id, report = { reports += it })

        assertEquals(currentLibrary, opened)
        assertEquals("card-current", File(currentLibrary, "cards/current.md").readText())
        assertFalse(oldLibrary.exists())
        assertTrue(reports.isEmpty())
    }

    @Test fun wl03UsesTheCurrentLibraryAndReportsWhenBothExist() {
        createLibrary(oldLibrary, "legacy")
        createLibrary(currentLibrary, "current")
        val reports = mutableListOf<String>()

        val opened = workspaceCardLibrary(folder.root, id, report = { reports += it })

        assertEquals(currentLibrary, opened)
        assertEquals("card-current", File(currentLibrary, "cards/current.md").readText())
        assertEquals("card-legacy", File(oldLibrary, "cards/legacy.md").readText())
        assertEquals(1, reports.size)
    }

    @Test fun wl04CreatesTheLibraryAtTheCurrentPathWhenNeitherExists() {
        val reports = mutableListOf<String>()

        val opened = workspaceCardLibrary(folder.root, id, report = { reports += it })

        assertEquals(currentLibrary, opened)
        assertTrue(currentLibrary.isDirectory)
        assertFalse(oldBase.exists())
        assertTrue(reports.isEmpty())
    }

    @Test fun wl05FallsBackToTheOldLibraryWhenTheMoveFails() {
        createLibrary(oldLibrary, "legacy")
        val sibling = File(folder.root, "workspace-chiefs/host.lock").apply {
            parentFile.mkdirs()
            writeText("locked")
        }
        val reports = mutableListOf<String>()

        val opened = workspaceCardLibrary(folder.root, id, report = { reports += it }) { _, _ ->
            throw IOException("injected")
        }

        assertEquals(oldLibrary, opened)
        assertTrue(File(oldLibrary, "cards/legacy.md").isFile)
        assertEquals("ledger-legacy", File(oldLibrary, "work.sqlite3").readText())
        assertFalse(currentLibrary.exists())
        assertEquals("locked", sibling.readText())
        assertEquals(1, reports.size)
    }
}
