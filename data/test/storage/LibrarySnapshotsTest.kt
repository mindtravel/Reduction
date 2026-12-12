package com.mindtravel.reduction.data.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager

class LibrarySnapshotsTest {
    @get:Rule val temporary = TemporaryFolder()

    private fun database(name: String = "personal.sqlite3"): Path =
        temporary.root.toPath().resolve(name)

    private fun snapshotDirectory(): Path = temporary.root.toPath().resolve("snapshots")

    private fun open(file: Path): Connection =
        DriverManager.getConnection("jdbc:sqlite:" + file.toAbsolutePath())

    private fun createConnection(file: Path, wal: Boolean, rows: List<String>): Connection {
        file.parent?.let { Files.createDirectories(it) }
        val connection = open(file)
        connection.createStatement().use { statement ->
            if (wal) statement.execute("PRAGMA journal_mode=WAL")
            statement.execute("CREATE TABLE note(id INTEGER PRIMARY KEY AUTOINCREMENT, body TEXT NOT NULL)")
            for (row in rows) statement.execute("INSERT INTO note(body) VALUES('$row')")
        }
        return connection
    }

    private fun createAndClose(file: Path, vararg rows: String) {
        createConnection(file, false, rows.toList()).close()
    }

    private fun insert(file: Path, vararg rows: String) {
        open(file).use { connection ->
            connection.createStatement().use { statement ->
                for (row in rows) statement.execute("INSERT INTO note(body) VALUES('$row')")
            }
        }
    }

    private fun bodies(file: Path): List<String> = open(file).use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT body FROM note ORDER BY id").use { rows ->
                val result = ArrayList<String>()
                while (rows.next()) result += rows.getString(1)
                result
            }
        }
    }

    private fun marker(directory: Path): String? {
        if (!Files.isDirectory(directory)) return null
        var marker: Path? = null
        Files.newDirectoryStream(directory).use { entries ->
            for (entry in entries) {
                if (!Files.isRegularFile(entry)) continue
                if (marker != null) return null
                marker = entry
            }
        }
        return marker?.let { String(Files.readAllBytes(it)) }
    }

    @Test fun freshInstallWritesMarkerWithoutSnapshot() {
        val snapshots = LibrarySnapshots(database(), snapshotDirectory(), { 100L })
        assertEquals(LibrarySnapshots.Result.NoDatabase, snapshots.beforeOpen("218"))
        assertEquals("218", marker(snapshotDirectory()))
        assertEquals(emptyList<LibrarySnapshots.Snapshot>(), snapshots.list())

        assertEquals(LibrarySnapshots.Result.NoDatabase, snapshots.beforeOpen("219"))
        assertEquals("219", marker(snapshotDirectory()))
        assertEquals(0, snapshots.list().size)
    }

    @Test fun firstSightedDatabaseIsSnapshottedAndReadable() {
        createAndClose(database(), "first", "second")
        val snapshots = LibrarySnapshots(database(), snapshotDirectory(), { 1234L })
        val result = snapshots.beforeOpen("218")
        assertTrue(result is LibrarySnapshots.Result.Created)
        val created = (result as LibrarySnapshots.Result.Created).snapshot
        assertEquals("218", created.version)
        assertEquals(1234L, created.createdAt)
        assertTrue(Files.isRegularFile(created.databaseFile))
        assertEquals(listOf("first", "second"), bodies(created.databaseFile))
        assertEquals(listOf(created), snapshots.list())
        assertEquals("218", marker(snapshotDirectory()))
    }

    @Test fun sameVersionDoesNothing() {
        createAndClose(database(), "seed")
        val snapshots = LibrarySnapshots(database(), snapshotDirectory(), { 10L })
        val first = (snapshots.beforeOpen("v1") as LibrarySnapshots.Result.Created).snapshot
        assertEquals(LibrarySnapshots.Result.UpToDate, snapshots.beforeOpen("v1"))
        assertEquals(listOf(first), snapshots.list())
    }

    @Test fun versionChangeSnapshotsOldStateWithoutChangingAnExistingSnapshot() {
        createAndClose(database(), "old")
        var now = 0L
        val snapshots = LibrarySnapshots(database(), snapshotDirectory(), { now += 1000; now })
        val first = (snapshots.beforeOpen("v1") as LibrarySnapshots.Result.Created).snapshot
        insert(database(), "new")
        val second = (snapshots.beforeOpen("v2") as LibrarySnapshots.Result.Created).snapshot
        assertEquals("v1", second.version)
        assertEquals(listOf("old"), bodies(first.databaseFile))
        assertEquals(listOf("old", "new"), bodies(second.databaseFile))
        assertEquals(listOf(second, first), snapshots.list())
        assertEquals("v2", marker(snapshotDirectory()))
    }

    @Test fun walSideFilesAreCopiedAndNeeded() {
        val live = database("live.sqlite3")
        val connection = createConnection(live, true, listOf("kept in wal", "second"))
        try {
            val wal = live.resolveSibling(live.fileName.toString() + "-wal")
            assertTrue("WAL must exist for this experiment", Files.isRegularFile(wal) && Files.size(wal) > 0L)
            val crash = temporary.root.toPath().resolve("crash")
            Files.createDirectories(crash)
            Files.copy(live, crash.resolve(live.fileName.toString()))
            Files.copy(wal, crash.resolve(wal.fileName.toString()))
            val shm = live.resolveSibling(live.fileName.toString() + "-shm")
            if (Files.exists(shm)) Files.copy(shm, crash.resolve(shm.fileName.toString()))

            val snapshots = LibrarySnapshots(
                crash.resolve(live.fileName.toString()),
                temporary.root.toPath().resolve("wal-snapshots"),
                { 1L },
            )
            val created = (snapshots.beforeOpen("v") as LibrarySnapshots.Result.Created).snapshot
            assertEquals(listOf("kept in wal", "second"), bodies(created.databaseFile))

            val control = temporary.root.toPath().resolve("control")
            Files.createDirectories(control)
            Files.copy(live, control.resolve(live.fileName.toString()))
            val controlRows = try {
                bodies(control.resolve(live.fileName.toString()))
            } catch (error: Exception) {
                emptyList<String>()
            }
            assertTrue("Main file alone must not expose the WAL rows: " + controlRows, controlRows.isEmpty())
        } finally {
            connection.close()
        }
    }

    @Test fun rotationKeepsNewestAndLeavesForeignEntries() {
        createAndClose(database(), "seed")
        val directory = snapshotDirectory()
        Files.createDirectories(directory)
        val foreignFile = directory.resolve("notes.txt")
        Files.write(foreignFile, "keep".toByteArray())
        val foreignDirectory = directory.resolve("important")
        Files.createDirectories(foreignDirectory)
        Files.write(foreignDirectory.resolve("entry.txt"), "keep".toByteArray())

        var now = 0L
        val snapshots = LibrarySnapshots(database(), directory, { now += 1000; now }, keep = 3)
        for (version in listOf("v1", "v2", "v3", "v4", "v5")) {
            assertTrue(snapshots.beforeOpen(version) is LibrarySnapshots.Result.Created)
        }

        val kept = snapshots.list()
        assertEquals(3, kept.size)
        assertEquals(listOf(5000L, 4000L, 3000L), kept.map { it.createdAt })
        assertEquals(listOf("v4", "v3", "v2"), kept.map { it.version })
        assertEquals("keep", String(Files.readAllBytes(foreignFile)))
        assertTrue(Files.isDirectory(foreignDirectory))
        assertTrue(Files.isRegularFile(foreignDirectory.resolve("entry.txt")))
    }

    @Test fun failedSnapshotLeavesNoFinalDirectoryAndKeepsMarker() {
        createAndClose(database(), "seed")
        var now = 0L
        val snapshots = LibrarySnapshots(database(), snapshotDirectory(), { now += 1000; now })
        assertTrue(snapshots.beforeOpen("v1") is LibrarySnapshots.Result.Created)
        val before = snapshots.list()

        val failing = LibrarySnapshots(database(), snapshotDirectory(), { throw IllegalStateException("clock failed") })
        val error = runCatching { failing.beforeOpen("v2") }.exceptionOrNull()
        assertTrue("Expected a SnapshotException but was " + error, error is LibrarySnapshots.SnapshotException)
        assertEquals(before, failing.list())
        assertEquals("v1", marker(snapshotDirectory()))

        assertTrue(snapshots.beforeOpen("v2") is LibrarySnapshots.Result.Created)
        assertEquals(before.size + 1, snapshots.list().size)
    }

    @Test fun restoreReplacesDatabaseAndKeepsThePreRestoreState() {
        createAndClose(database(), "old")
        var now = 0L
        val snapshots = LibrarySnapshots(database(), snapshotDirectory(), { now += 1000; now })
        val original = (snapshots.beforeOpen("v1") as LibrarySnapshots.Result.Created).snapshot
        insert(database(), "middle")
        val latest = (snapshots.beforeOpen("v2") as LibrarySnapshots.Result.Created).snapshot
        insert(database(), "current")
        assertEquals(listOf("old", "middle", "current"), bodies(database()))

        val safety = snapshots.restore(original, "v2")
        assertNotNull(safety)
        assertEquals("v2", safety!!.version)
        assertEquals(listOf("old", "middle", "current"), bodies(safety.databaseFile))
        assertEquals(listOf("old"), bodies(database()))
        assertEquals("v1", marker(snapshotDirectory()))

        val listed = snapshots.list()
        assertEquals(3, listed.size)
        assertEquals(safety, listed[0])
        assertEquals(latest, listed[1])
        assertEquals(original, listed[2])
    }

    @Test fun specialCharactersInVersionAreSafeAndListable() {
        createAndClose(database(), "seed")
        val version = "1.0.159-self.1+218 手机/测试"
        val snapshots = LibrarySnapshots(database(), snapshotDirectory(), { 42L })
        val created = (snapshots.beforeOpen(version) as LibrarySnapshots.Result.Created).snapshot
        assertEquals(version, created.version)
        val name = created.directory.fileName.toString()
        assertTrue("Directory name is not filename safe: " + name, Regex("[A-Za-z0-9._-]+").matches(name))
        assertFalse(name.contains(" "))
        assertFalse(name.contains("/"))
        assertFalse(name.contains("+"))
        assertEquals(listOf(version), snapshots.list().map { it.version })
        assertEquals(version, marker(snapshotDirectory()))
    }
}
