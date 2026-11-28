package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.personal.PersonalStore
import org.json.JSONObject
import org.sqlite.SQLiteConnection
import java.io.DataOutputStream
import java.io.OutputStream
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.UUID

/** The installer snapshots the current storage format without opening application services. */
object WindowsLibraryRecovery {
    private const val APP_ID = 1347176770
    private const val RECEIPT = "personal-library.json"

    @JvmStatic fun main(args: Array<String>) {
        require(args.size == 4)
        val database = Path.of(args[1]).toAbsolutePath().normalize()
        val journal = Path.of(args[2]).toAbsolutePath().normalize()
        val session = UUID.fromString(args[3]).toString()
        require(database.fileName.toString() == "personal.sqlite3")
        val receipt = journal.resolve(RECEIPT)
        val copies = database.parent.resolve("personal-library-recovery").resolve(session)
        when (args[0]) {
            "prepare" -> prepare(database, copies, receipt)
            "restore" -> if (!Files.notExists(receipt)) restore(database, copies, receipt)
            "finish" -> if (!Files.notExists(receipt)) finish(database, copies, receipt)
            else -> error("Unknown library recovery operation")
        }
    }

    private fun open(file: Path, mode: String) =
        DriverManager.getConnection("jdbc:sqlite:" + file.toUri().toASCIIString() + "?mode=" + mode) as SQLiteConnection

    private fun scalar(db: SQLiteConnection, sql: String): String = db.createStatement().use { statement ->
        statement.executeQuery(sql).use { rows -> check(rows.next()); rows.getString(1) }
    }

    private fun version(db: SQLiteConnection) = scalar(db,"PRAGMA user_version").toInt()
    private fun libraryId(db: SQLiteConnection) = scalar(db,"SELECT id FROM personal_library WHERE singleton=1")
    private fun checkStore(db: SQLiteConnection) {
        check(scalar(db,"PRAGMA application_id").toInt() == APP_ID) { "Unexpected personal database identity" }
        check(scalar(db,"PRAGMA integrity_check") == "ok") { "The personal database failed its integrity check" }
    }

    private fun lock(db: SQLiteConnection) {
        db.createStatement().use {
            it.execute("PRAGMA busy_timeout=5000")
            check(scalar(db,"PRAGMA locking_mode=EXCLUSIVE").equals("exclusive",true))
            // In exclusive locking mode this connection retains the lock after the transaction ends.
            // The native backup/restore calls require an autocommit connection.
            it.execute("BEGIN EXCLUSIVE")
            it.execute("COMMIT")
        }
    }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun fileHash(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).use { input -> DigestOutputStream(OutputStream.nullOutputStream(),digest).use(input::transferTo) }
        return hex(digest.digest())
    }

    /** Compare logical rows, including stable record IDs, attachment mounts and every stored original part. */
    private fun contents(db: SQLiteConnection): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val tables = ArrayList<String>()
        DataOutputStream(DigestOutputStream(OutputStream.nullOutputStream(),digest)).use { out ->
            fun field(value: Any?) {
                if (value == null) { out.writeByte(0); return }
                val bytes = when (value) {
                    is ByteArray -> { out.writeByte(1); value }
                    is Number -> { out.writeByte(2); value.toString().toByteArray() }
                    else -> { out.writeByte(3); value.toString().toByteArray() }
                }
                out.writeInt(bytes.size)
                out.write(bytes)
            }
            out.writeInt(version(db))
            db.createStatement().use { statement ->
                statement.executeQuery("SELECT type,name,sql FROM sqlite_schema WHERE name NOT GLOB 'sqlite_*' ORDER BY type,name").use { rows ->
                    while (rows.next()) {
                        for (i in 1..3) field(rows.getObject(i))
                        if (rows.getString(1) == "table") tables += rows.getString(2)
                    }
                }
                fun quoted(name: String) = "\"" + name.replace("\"","\"\"") + "\""
                for (table in tables) {
                    field(table)
                    val key = sortedMapOf<Int,String>()
                    statement.executeQuery("PRAGMA table_info(" + quoted(table) + ")").use { columns ->
                        while (columns.next()) if (columns.getInt("pk") > 0) key[columns.getInt("pk")] = quoted(columns.getString("name"))
                    }
                    val order = key.values.joinToString(",").ifEmpty { "rowid" }
                    statement.executeQuery("SELECT * FROM " + quoted(table) + " ORDER BY " + order).use { rows ->
                        val count = rows.metaData.columnCount
                        out.writeInt(count)
                        while (rows.next()) {
                            out.writeBoolean(true)
                            for (i in 1..count) field(rows.getObject(i))
                        }
                        out.writeBoolean(false)
                    }
                }
            }
        }
        return hex(digest.digest())
    }

    private fun snapshot(db: SQLiteConnection, destination: Path): String {
        check(db.database.backup("main",destination.toString(),null) == 0) { "SQLite backup failed" }
        val digest = contents(db)
        open(destination,"rw").use {
            check(scalar(it,"PRAGMA journal_mode=DELETE").equals("delete",true)) { "Snapshot must be a standalone SQLite file" }
            checkStore(it)
            check(contents(it) == digest) { "The personal snapshot differs from the source records" }
        }
        FileChannel.open(destination,WRITE).use { it.force(true) }
        return digest
    }

    private fun save(path: Path, data: JSONObject) {
        val tmp = Files.createTempFile(path.parent,".receipt-",".tmp")
        try {
            Files.writeString(tmp,data.toString())
            FileChannel.open(tmp,WRITE).use { it.force(true) }
            Files.move(tmp,path,ATOMIC_MOVE,REPLACE_EXISTING)
        } finally { Files.deleteIfExists(tmp) }
    }

    private fun prepare(database: Path, copies: Path, receipt: Path) {
        if (Files.exists(receipt,NOFOLLOW_LINKS)) { verified(database,copies,receipt); return }
        if (Files.notExists(database,NOFOLLOW_LINKS)) return
        check(Files.isRegularFile(database,NOFOLLOW_LINKS)) { "Personal database path is not a regular file" }
        open(database,"ro").use {
            check(version(it) == PersonalStore.CURRENT_SCHEMA_VERSION) {
                "ConversionRequired: convert the personal library before installing this package"
            }
        }
        open(database,"rw").use { db ->
            lock(db)
            val oldVersion = version(db)
            check(oldVersion == PersonalStore.CURRENT_SCHEMA_VERSION) { "Personal database changed before activation" }
            checkStore(db)
            Files.createDirectories(copies.parent)
            check(copies.parent.toRealPath().parent == database.toRealPath().parent) { "Linked personal checkpoint directory" }
            val stage = Files.createTempDirectory(copies.parent,".prepare-")
            try {
                val before = stage.resolve("before.sqlite3")
                val rows = snapshot(db,before)
                val data = JSONObject().put("database",database.toRealPath().toString())
                    .put("copies",copies.parent.toRealPath().resolve(copies.fileName).toString())
                    .put("schema",oldVersion).put("libraryId",libraryId(db)).put("rows",rows).put("sha256",fileHash(before))
                save(stage.resolve("before.json"),data)
                check(Files.notExists(copies,NOFOLLOW_LINKS))
                Files.move(stage,copies,ATOMIC_MOVE)
                save(receipt,data)
            } finally {
                // Only the unpublished staging directory is disposable.
                if (Files.isDirectory(stage,NOFOLLOW_LINKS)) stage.toFile().deleteRecursively()
            }
        }
    }

    private fun verified(database: Path, copies: Path, receipt: Path): JSONObject {
        val data = JSONObject(Files.readString(receipt))
        check(data.getInt("schema") == PersonalStore.CURRENT_SCHEMA_VERSION) { "Unsupported personal checkpoint schema" }
        check(Files.isRegularFile(database,NOFOLLOW_LINKS) && database.toRealPath().toString() == data.getString("database") &&
            copies.toRealPath().toString() == data.getString("copies") && copies.toRealPath().parent.parent == database.toRealPath().parent) {
            "The personal checkpoint location changed"
        }
        val before = copies.resolve("before.sqlite3")
        check(Files.isRegularFile(before,NOFOLLOW_LINKS) && fileHash(before) == data.getString("sha256")) { "Original personal checkpoint is missing or changed" }
        return data
    }

    /** The converter may run only inside the verified checkpoint for this personal database. */
    internal fun settingsCheckpoint(database: Path, journal: Path): Path {
        val receipt = journal.resolve(RECEIPT)
        check(Files.isRegularFile(receipt, NOFOLLOW_LINKS)) { "Missing personal checkpoint" }
        val saved = JSONObject(Files.readString(receipt))
        val session = UUID.fromString(Path.of(saved.getString("copies")).fileName.toString()).toString()
        val copies = database.parent.resolve("personal-library-recovery").resolve(session)
        verified(database, copies, receipt)
        return copies.toRealPath()
    }

    private fun restore(database: Path, copies: Path, receipt: Path) {
        val data = verified(database,copies,receipt)
        val before = copies.resolve("before.sqlite3")
        open(database,"rw").use { db ->
            lock(db)
            checkStore(db)
            check(libraryId(db) == data.getString("libraryId")) { "The active personal library has been replaced" }
            check(version(db) == PersonalStore.CURRENT_SCHEMA_VERSION) { "Unexpected candidate database schema" }
            // A confirmed restoration is idempotent; subsequent user edits belong to the restored runtime.
            if (Files.exists(copies.resolve("restored.json"))) return
            if (contents(db) == data.getString("rows")) {
                save(copies.resolve("restored.json"), JSONObject().put("rows",data.getString("rows")))
                return
            }
            val tmp = Files.createTempFile(copies,".candidate-",".tmp")
            try {
                val candidateRows = snapshot(db,tmp)
                val hash = fileHash(tmp)
                val archive = copies.resolve("candidate-" + hash + ".sqlite3")
                if (!Files.exists(archive,NOFOLLOW_LINKS)) Files.move(tmp,archive,ATOMIC_MOVE)
                check(Files.isRegularFile(archive,NOFOLLOW_LINKS) && fileHash(archive) == hash)
                save(copies.resolve("candidate.json"),JSONObject().put("sha256",hash).put("rows",candidateRows).put("file",archive.fileName))
                com.mindtravel.reduction.feature.chat.data.CardWriteGeneration.rotate(database.parent.toFile())
                check(db.database.restore("main",before.toString(),null) == 0) { "SQLite restore failed" }
                checkStore(db)
                check(version(db) == data.getInt("schema") && libraryId(db) == data.getString("libraryId") &&
                    contents(db) == data.getString("rows")) { "Restored card IDs, attachments or other records differ from the checkpoint" }
                save(copies.resolve("restored.json"),JSONObject().put("rows",data.getString("rows")).put("candidate",hash))
                println("Restored the previous personal library. Candidate records retained at " + archive)
            } finally { Files.deleteIfExists(tmp) }
        }
    }

    private fun finish(database: Path, copies: Path, receipt: Path) {
        verified(database,copies,receipt)
        // A failed activation retains both generations, even if interruption occurred before the candidate receipt.
        if (Files.newDirectoryStream(copies,"candidate-*.sqlite3").use { it.iterator().hasNext() }) return
        Files.delete(copies.resolve("before.sqlite3"))
        Files.delete(copies.resolve("before.json"))
        Files.deleteIfExists(copies.resolve("restored.json"))
        Files.delete(copies)
    }
}
