package com.mindtravel.reduction.platform.android.app

import android.database.sqlite.SQLiteDatabase
import android.os.Build
import androidx.annotation.RequiresApi
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import java.io.File

/**
 * Phone SQLite store. Mirrors the desktop rules: a read-only snapshot for reading, the first write
 * promotes the body to a normal write transaction. Android's public SQLiteDatabase can only begin a
 * read-only DEFERRED transaction through [SQLiteDatabase.beginTransactionReadOnly] (API 35), so the
 * read attempt stops before the first write; the body then runs once in IMMEDIATE mode. Bodies that
 * must not run twice call [writeTransaction], which skips the read attempt.
 */
internal class AndroidLedger(private val file: File) : LedgerConnection {
    override fun <T> transaction(work: (LedgerSql) -> T): T {
        requireNotNull(file.absoluteFile.parentFile).mkdirs()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            try {
                return readAttempt(work)
            } catch (_: NeedsWrite) {
                // The first write rolls back the read snapshot before running the body again.
            }
        }
        return attempt(work, readOnly = false)
    }

    override fun <T> writeTransaction(work: (LedgerSql) -> T): T = attempt(work, readOnly = false)

    @RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    private fun <T> readAttempt(work: (LedgerSql) -> T): T = attempt(work, readOnly = true) { it.beginTransactionReadOnly() }

    private fun <T> attempt(
        work: (LedgerSql) -> T, readOnly: Boolean,
        begin: (SQLiteDatabase) -> Unit = { it.beginTransactionNonExclusive() }
    ): T {
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            begin(db)
            var aborted = false
            try {
                val result = work(object : LedgerSql {
                    override fun execute(sql: String, vararg values: String) {
                        if (aborted) throw NeedsWrite()
                        if (readOnly) {
                            aborted = true
                            throw NeedsWrite()
                        }
                        if (values.isEmpty()) db.execSQL(sql) else db.execSQL(sql, values)
                    }

                    override fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit) {
                        if (aborted) throw NeedsWrite()
                        db.rawQuery(sql, values).use { cursor ->
                            while (cursor.moveToNext()) visit((0 until cursor.columnCount).map(cursor::getString))
                        }
                    }
                })
                if (aborted) throw NeedsWrite()
                db.setTransactionSuccessful()
                return result
            } catch (needsWrite: NeedsWrite) {
                throw needsWrite
            } catch (error: Throwable) {
                if (aborted) throw NeedsWrite()
                throw error
            } finally {
                db.endTransaction()
            }
        }
    }

    /** Our own control flow: a body that reached a write must restart as a write transaction. */
    private class NeedsWrite : RuntimeException()
}
