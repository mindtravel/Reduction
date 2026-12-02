package com.mindtravel.reduction.platform.android.app

import android.database.sqlite.SQLiteDatabase
import com.mindtravel.reduction.runtime.api.storage.LedgerConnection
import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import java.io.File
import com.mindtravel.reduction.data.storage.RunLedgerDatabase
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns

internal fun openAndroidAgentLedger(directory: File): AgentRuns {
    val database = File(directory, "harness.sqlite3")
    check(database.isFile || !File(directory, "agent-runs.json").exists()) { "旧任务账本须先离线转换；原件未修改" }
    return AgentRuns(RunLedgerDatabase(AndroidLedger(database)), File(directory, "agent-runs.json.events"))
}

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
