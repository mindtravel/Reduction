package com.mindtravel.reduction.data.storage

import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql

import java.io.File
import java.sql.DriverManager
import java.sql.SQLException

private const val SQLITE_BUSY = 5 // primary result code shared by SQLITE_BUSY and SQLITE_BUSY_SNAPSHOT

/**
 * Desktop SQLite store.
 *
 * Reads begin a DEFERRED transaction and keep a consistent WAL snapshot without taking the single
 * write lock, so readers no longer queue behind each other. The first statement that writes upgrades
 * the transaction. When another connection committed after this snapshot was taken, SQLite refuses
 * the upgrade with SQLITE_BUSY_SNAPSHOT; before anything was written we roll back and run the whole
 * body again as a write transaction. Bodies that touch files, networks or callbacks before their
 * first write must call [writeTransaction] instead, so they are never run twice.
 *
 * A connection is opened for one transaction and closed when it returns. Keeping one connection per
 * thread would need an owner that closes it: Desktop has no close path for its PersonalStore (only
 * closeWorkspaces), DesktopSettings.openExisting, DesktopCardLibrary.openStore and
 * DesktopSettingsMigration each open the same personal.sqlite3 through separate ledgers, and tests
 * create transient ledgers without closing them. A lingering per-thread handle would stop the Windows
 * installer from backing up or replacing the file (install-package.ps1 stops the backend, then runs
 * LibraryRecovery and the settings conversion against it). Closing after each transaction keeps the
 * file replaceable; the deferred read above already removes the lock queue.
 */
class JdbcLedger(private val file: File) : LedgerConnection {
    override fun <T> transaction(work: (LedgerSql) -> T): T = run(work, immediate = false)

    override fun <T> writeTransaction(work: (LedgerSql) -> T): T = run(work, immediate = true)

    /**
     * Leaves the database as one self-contained file: the WAL is checkpointed into the main file
     * and the journal mode returns to DELETE so no -wal or -shm side file remains after close.
     */
    override fun close() {
        if (!file.isFile) return
        DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout=15000")
                runCatching { statement.execute("PRAGMA wal_checkpoint(TRUNCATE)") }
                runCatching { statement.execute("PRAGMA journal_mode=DELETE") }
            }
        }
    }

    private fun <T> run(work: (LedgerSql) -> T, immediate: Boolean): T {
        file.absoluteFile.parentFile.mkdirs()
        var writeUpFront = immediate
        while (true) {
            var retry = false
            DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
                connection.createStatement().use { tx ->
                    tx.execute("PRAGMA busy_timeout=15000")
                    tx.execute("PRAGMA journal_mode=WAL")
                    tx.execute(if (writeUpFront) "BEGIN IMMEDIATE" else "BEGIN")
                    var aborted = false
                    var wrote = false
                    val sql = object : LedgerSql {
                        override fun execute(sql: String, vararg values: String) {
                            if (aborted) throw AbortedUpgrade()
                            try {
                                connection.prepareStatement(sql).use { statement ->
                                    values.forEachIndexed { i, value -> statement.setString(i + 1, value) }
                                    statement.execute()
                                }
                            } catch (error: Throwable) {
                                if (!wrote && !writeUpFront && isUpgradeConflict(error)) {
                                    aborted = true
                                    throw AbortedUpgrade()
                                }
                                throw error
                            }
                            wrote = true
                        }

                        override fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit) {
                            if (aborted) throw AbortedUpgrade()
                            connection.prepareStatement(sql).use { statement ->
                                values.forEachIndexed { i, value -> statement.setString(i + 1, value) }
                                statement.executeQuery().use { rows ->
                                    val count = rows.metaData.columnCount
                                    while (rows.next()) visit((1..count).map { rows.getString(it) })
                                }
                            }
                        }
                    }
                    try {
                        val value = work(sql)
                        if (aborted) throw AbortedUpgrade()
                        tx.execute("COMMIT")
                        return value
                    } catch (abortedUpgrade: AbortedUpgrade) {
                        runCatching { tx.execute("ROLLBACK") }
                        retry = true
                    } catch (error: Throwable) {
                        runCatching { tx.execute("ROLLBACK") }
                        if (aborted) retry = true else throw error
                    }
                }
            }
            if (!retry) error("Unreachable SQLite transaction state")
            check(!writeUpFront) { "A write transaction reported a stale snapshot" }
            writeUpFront = true
        }
    }

    /**
     * A deferred reader that upgrades while another connection holds the write lock sees SQLITE_BUSY;
     * one whose snapshot was overtaken by a committed writer sees SQLITE_BUSY_SNAPSHOT. Neither can
     * wait in place, so both restart as BEGIN IMMEDIATE, which does honour busy_timeout.
     */
    private fun isUpgradeConflict(error: Throwable): Boolean {
        var cause: Throwable? = error
        while (cause != null) {
            if (cause is SQLException) {
                val message = cause.message.orEmpty()
                if (cause.errorCode == SQLITE_BUSY || message.contains("SQLITE_BUSY") ||
                    message.contains("SQLITE_ERROR_SNAPSHOT")) return true
            }
            cause = cause.cause
        }
        return false
    }

    private class AbortedUpgrade : RuntimeException()
}
