package com.mindtravel.reduction.data.storage

import java.io.IOException
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.attribute.BasicFileAttributes
import java.util.Base64
import java.util.UUID

/**
 * Keeps a bounded set of pre-upgrade copies of a personal SQLite library.
 *
 * The caller must call [beforeOpen] and [restore] while this process has not yet
 * opened the database. SQLite in WAL mode spreads committed data across the main
 * file and the `-wal`, `-shm` and `-journal` side files, so a snapshot copies all
 * of them together into one directory. This class opens the database only with
 * java.io/java.nio; it never uses JDBC.
 */
class LibrarySnapshots(
    database: Path,
    directory: Path,
    private val clock: () -> Long = System::currentTimeMillis,
    private val keep: Int = DEFAULT_KEEP,
) {
    private val database = database.toAbsolutePath().normalize()
    private val directory = directory.toAbsolutePath().normalize()
    private val marker = this.directory.resolve(MARKER)
    private val databaseName = this.database.fileName.toString()

    init {
        require(keep > 0) { "keep must be a positive snapshot count" }
    }

    sealed class Result {
        /** The database does not exist yet; only the version marker was written. */
        object NoDatabase : Result()

        /** The marker already records the current version; nothing changed. */
        object UpToDate : Result()

        /** The database was copied before it could be opened by this version. */
        data class Created(val snapshot: Snapshot) : Result()
    }

    data class Snapshot(
        val version: String,
        val createdAt: Long,
        val directory: Path,
        val databaseFile: Path,
    )

    /**
     * Records [currentVersion] and, when an existing database was last seen under
     * a different version, copies it into a new snapshot.
     */
    fun beforeOpen(currentVersion: String): Result {
        Files.createDirectories(directory)
        if (Files.notExists(database)) {
            writeMarker(currentVersion)
            return Result.NoDatabase
        }
        val previous = readMarker()
        if (previous == currentVersion) return Result.UpToDate
        val snapshot = createSnapshot(previous ?: currentVersion, currentVersion, rotate = true)
        return Result.Created(snapshot)
    }

    /** Existing snapshots, newest first. Foreign entries are ignored. */
    fun list(): List<Snapshot> = readSnapshots().sortedWith(newestFirst)

    /**
     * Restores [snapshot] over the database. When a database already exists it is
     * first kept as a new snapshot so that the restore itself can be undone.
     * Returns that safety snapshot, or null when there was no database to keep.
     */
    fun restore(snapshot: Snapshot, currentVersion: String): Snapshot? {
        val source = readSnapshots().firstOrNull { it.directory == snapshot.directory }
            ?: throw SnapshotException("Snapshot is not managed here: " + snapshot.directory)
        val safety = if (Files.exists(database)) {
            createSnapshot(readMarker() ?: currentVersion, currentVersion, rotate = false)
        } else {
            null
        }
        try {
            replaceDatabaseFrom(source)
        } catch (error: Throwable) {
            throw SnapshotException("Could not restore the library from " + source.directory, error)
        }
        writeMarker(source.version)
        return safety
    }

    private fun createSnapshot(labelVersion: String, markerVersion: String, rotate: Boolean): Snapshot {
        Files.createDirectories(directory)
        val createdAt = try {
            clock()
        } catch (error: Throwable) {
            throw SnapshotException("Could not read the snapshot time", error)
        }
        require(createdAt >= 0) { "Snapshot time must not be negative" }
        val target = directory.resolve(snapshotName(labelVersion, createdAt))
        val staging = Files.createTempDirectory(directory, TEMP_PREFIX)
        try {
            copyDatabaseFiles(database, staging)
            moveAtomically(staging, target)
        } catch (error: Throwable) {
            deleteQuietly(staging)
            throw SnapshotException("Could not snapshot the library before opening it: " + error.message, error)
        }
        try {
            writeMarker(markerVersion)
        } catch (error: Throwable) {
            deleteQuietly(target)
            throw SnapshotException("Could not record the library snapshot version", error)
        }
        if (rotate) {
            try {
                rotate()
            } catch (error: Throwable) {
                throw SnapshotException("Snapshot was created but older snapshots could not be removed", error)
            }
        }
        return Snapshot(labelVersion, createdAt, target, target.resolve(databaseName))
    }

    private fun copyDatabaseFiles(source: Path, target: Path) {
        if (!Files.isRegularFile(source)) {
            throw SnapshotException("Library database is not a regular file: " + source)
        }
        Files.copy(source, target.resolve(source.fileName.toString()))
        for (suffix in SIDE_SUFFIXES) {
            val side = source.resolveSibling(source.fileName.toString() + suffix)
            if (Files.notExists(side)) continue
            if (!Files.isRegularFile(side)) {
                throw SnapshotException("Library side file is not a regular file: " + side)
            }
            Files.copy(side, target.resolve(side.fileName.toString()))
        }
    }

    private fun replaceDatabaseFrom(snapshot: Snapshot) {
        val parent = database.parent
            ?: throw SnapshotException("Library database has no parent directory: " + database)
        Files.createDirectories(parent)
        val staging = Files.createTempDirectory(parent, RESTORE_PREFIX)
        try {
            val names = ArrayList<String>()
            names += databaseName
            for (suffix in SIDE_SUFFIXES) {
                if (Files.isRegularFile(snapshot.directory.resolve(databaseName + suffix))) {
                    names += databaseName + suffix
                }
            }
            for (name in names) Files.copy(snapshot.directory.resolve(name), staging.resolve(name))
            // The caller guarantees the database is closed, so no reader can observe the gap.
            Files.deleteIfExists(database)
            for (suffix in SIDE_SUFFIXES) Files.deleteIfExists(database.resolveSibling(databaseName + suffix))
            for (name in names) moveAtomically(staging.resolve(name), parent.resolve(name))
        } finally {
            deleteQuietly(staging)
        }
    }

    private fun rotate() {
        val expired = readSnapshots().sortedWith(newestFirst).drop(keep)
        for (snapshot in expired) deleteRecursively(snapshot.directory)
    }

    private fun readSnapshots(): List<Snapshot> {
        if (Files.notExists(directory)) return emptyList()
        val snapshots = ArrayList<Snapshot>()
        Files.newDirectoryStream(directory).use { entries ->
            for (path in entries) {
                if (!Files.isDirectory(path)) continue
                val name = path.fileName.toString()
                val match = SNAPSHOT_NAME.matchEntire(name) ?: continue
                val version = try {
                    decodeVersion(match.groupValues[1])
                } catch (error: IllegalArgumentException) {
                    continue
                }
                val createdAt = match.groupValues[2].toLongOrNull() ?: continue
                val file = path.resolve(databaseName)
                if (!Files.isRegularFile(file)) continue
                snapshots += Snapshot(version, createdAt, path, file)
            }
        }
        return snapshots
    }

    private fun snapshotName(version: String, createdAt: Long): String {
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(version.toByteArray(UTF_8))
        return PREFIX + "." + encoded + "." + createdAt + "." + UUID.randomUUID().toString().substring(0, 8)
    }

    private fun decodeVersion(encoded: String): String =
        String(Base64.getUrlDecoder().decode(encoded), UTF_8)

    private fun readMarker(): String? {
        if (Files.notExists(marker)) return null
        return try {
            String(Files.readAllBytes(marker), UTF_8)
        } catch (error: IOException) {
            throw SnapshotException("Could not read the library snapshot marker: " + marker, error)
        }
    }

    private fun writeMarker(version: String) {
        Files.createDirectories(directory)
        val temporary = Files.createTempFile(directory, MARKER_TEMP_PREFIX, ".tmp")
        try {
            Files.write(temporary, version.toByteArray(UTF_8))
            moveAtomically(temporary, marker)
        } catch (error: Throwable) {
            throw SnapshotException("Could not write the library snapshot marker: " + marker, error)
        } finally {
            deleteQuietly(temporary)
        }
    }

    private fun moveAtomically(source: Path, target: Path) {
        try {
            Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (error: AtomicMoveNotSupportedException) {
            Files.move(source, target, REPLACE_EXISTING)
        }
    }

    private fun deleteRecursively(path: Path) {
        if (Files.notExists(path)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attributes: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, error: IOException?): FileVisitResult {
                if (error != null) throw error
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private fun deleteQuietly(path: Path) {
        try {
            deleteRecursively(path)
        } catch (_: IOException) {
            // Cleanup must not hide the failure that is already being reported.
        }
    }

    class SnapshotException(message: String, cause: Throwable? = null) : IOException(message, cause)

    private companion object {
        const val DEFAULT_KEEP = 3
        const val PREFIX = "library-snapshot"
        const val MARKER = "last-version"
        const val TEMP_PREFIX = ".library-snapshot-tmp."
        const val MARKER_TEMP_PREFIX = ".last-version-"
        const val RESTORE_PREFIX = ".library-restore."
        val SIDE_SUFFIXES = listOf("-wal", "-shm", "-journal")
        val SNAPSHOT_NAME = Regex("""^library-snapshot\.([A-Za-z0-9_-]*)\.(\d+)\.([A-Za-z0-9-]+)$""")
        val newestFirst = compareByDescending<Snapshot> { it.createdAt }
            .thenByDescending { it.directory.fileName.toString() }
    }
}
