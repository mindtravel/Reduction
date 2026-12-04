package com.mindtravel.reduction.platform.android.app

import android.database.sqlite.SQLiteDatabase
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import java.io.File

internal class AndroidLedger(private val file: File) : LedgerConnection {
    override fun <T> transaction(work: (LedgerSql) -> T): T {
        requireNotNull(file.absoluteFile.parentFile).mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.beginTransactionNonExclusive()
            try {
                val result = work(object : LedgerSql {
                    override fun execute(sql: String, vararg values: String) {
                        if (values.isEmpty()) db.execSQL(sql) else db.execSQL(sql, values)
                    }
                    override fun scan(sql: String, vararg values: String, visit: (List<String>) -> Unit) =
                        db.rawQuery(sql, values).use { cursor ->
                            while (cursor.moveToNext()) visit((0 until cursor.columnCount).map(cursor::getString))
                        }
                })
                db.setTransactionSuccessful()
                return result
            } finally {
                db.endTransaction()
            }
        }
    }
}
