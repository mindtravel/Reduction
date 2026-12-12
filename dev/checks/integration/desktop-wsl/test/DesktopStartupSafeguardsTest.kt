package com.mindtravel.reduction.checks.desktopwsl

import com.mindtravel.reduction.app.desktophost.snapshotPersonalLibraryBeforeOpen
import com.mindtravel.reduction.app.desktophost.verifyDesktopChannel
import com.mindtravel.reduction.data.storage.LibrarySnapshots
import com.mindtravel.reduction.platform.desktopcommon.StandardDesktopPaths
import java.io.File
import java.sql.DriverManager
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DesktopStartupSafeguardsTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private val originalHome = System.getProperty("user.home")

    @After
    fun restoreUserHome() {
        System.setProperty("user.home", originalHome)
    }

    @Test
    fun previewRejectsTheRealDataDirectory() {
        val data = configuredDataDirectory()
        System.setProperty("user.home", data.absolutePath)
        val error = assertThrows(IllegalStateException::class.java) {
            verifyDesktopChannel(TestPaths(), "preview")
        }
        assertTrue(error.message!!.contains("REDUCTION_DATA_DIR"))
        assertTrue(error.message!!.contains(data.absolutePath))
    }

    @Test
    fun previewAllowsIsolatedDirectories() {
        configuredDataDirectory()
        System.setProperty("user.home", temporary.newFolder("isolated-home").absolutePath)
        verifyDesktopChannel(TestPaths(), "preview")
    }

    @Test
    fun personalChannelPasses() {
        verifyDesktopChannel(TestPaths(), "personal")
    }

    @Test
    fun aMissingLibraryCreatesNoSnapshot() {
        val data = temporary.newFolder("data")

        val result = snapshotPersonalLibraryBeforeOpen(data, "v1") {}

        assertNull(result)
        assertFalse(File(data, "personal-library-snapshots").exists())
    }

    @Test
    fun theFirstRunSnapshotsAnExistingLibrary() {
        val data = temporary.newFolder("data")
        createLibrary(data)
        val printed = mutableListOf<String>()

        val result = snapshotPersonalLibraryBeforeOpen(data, "v1") { printed += it }

        assertTrue(result is LibrarySnapshots.Result.Created)
        assertEquals(1, snapshots(data).size)
        assertEquals(1, printed.size)
        assertTrue(printed.single().contains("v1"))
    }

    @Test
    fun theSameVersionDoesNotSnapshotAgain() {
        val data = temporary.newFolder("data")
        createLibrary(data)
        snapshotPersonalLibraryBeforeOpen(data, "v1") {}

        val result = snapshotPersonalLibraryBeforeOpen(data, "v1") {}

        assertTrue(result is LibrarySnapshots.Result.UpToDate)
        assertEquals(1, snapshots(data).size)
    }

    @Test
    fun aVersionChangeSnapshotsAgain() {
        val data = temporary.newFolder("data")
        createLibrary(data)
        snapshotPersonalLibraryBeforeOpen(data, "v1") {}

        val result = snapshotPersonalLibraryBeforeOpen(data, "v2") { }

        assertTrue(result is LibrarySnapshots.Result.Created)
        assertEquals(2, snapshots(data).size)
        assertTrue(result is LibrarySnapshots.Result.Created && result.snapshot.version == "v1")
    }

    private fun configuredDataDirectory(): File {
        val data = System.getenv("REDUCTION_DATA_DIR")?.let(::File)
        assumeTrue("Desktop tests run with an isolated REDUCTION_DATA_DIR", data != null)
        return data!!
    }

    private fun createLibrary(data: File) {
        val database = File(data, "personal.sqlite3")
        DriverManager.getConnection("jdbc:sqlite:${database.absolutePath}").use { connection ->
            connection.createStatement().use { it.execute("CREATE TABLE sample(value TEXT)") }
        }
    }

    private fun snapshots(data: File): List<File> =
        File(data, "personal-library-snapshots").listFiles()
            ?.filter(File::isDirectory)
            .orEmpty()

    private class TestPaths : StandardDesktopPaths() {
        override val cardProgramDirectory: File get() = File(root, "cards")

        override fun localPath(path: String): File = File(path)
    }
}
