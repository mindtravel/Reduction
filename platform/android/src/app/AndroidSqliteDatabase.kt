package com.mindtravel.reduction.platform.android.app

import android.database.Cursor
import android.database.sqlite.SQLiteCursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteProgram
import com.mindtravel.reduction.data.storage.sqlite.ManagedSqliteDatabase
import com.mindtravel.reduction.runtime.api.storage.SqliteDriver
import com.mindtravel.reduction.runtime.api.storage.SqlRow
import com.mindtravel.reduction.runtime.api.storage.SqlValue
import java.io.File

/** Android uses the same typed bindings and transaction coordinator as JDBC. */
internal class AndroidSqliteDatabase(
    private val file: File, private val busyTimeoutMs: Int = 5_000, report: (Throwable) -> Unit = {}
) : ManagedSqliteDatabase(report) {
    init { require(busyTimeoutMs >= 0) }
    override fun openDriver(): SqliteDriver {
        file.absoluteFile.parentFile?.mkdirs()
        val database = SQLiteDatabase.openDatabase(file.absolutePath, null,
            SQLiteDatabase.OPEN_READWRITE or SQLiteDatabase.CREATE_IF_NECESSARY or SQLiteDatabase.NO_LOCALIZED_COLLATORS)
        try {
            database.rawQuery("PRAGMA busy_timeout=$busyTimeoutMs", emptyArray()).use { cursor ->
                check(cursor.moveToFirst() && cursor.getLong(0) == busyTimeoutMs.toLong())
            }
            database.setForeignKeyConstraintsEnabled(true)
            database.execSQL("PRAGMA synchronous=FULL")
        } catch (failure: Throwable) { database.close(); throw failure }
        fun bind(program: SQLiteProgram, parameters: List<SqlValue>) {
            parameters.forEachIndexed { index, value -> when (value) {
                SqlValue.Null -> program.bindNull(index + 1)
                is SqlValue.Text -> program.bindString(index + 1, value.value)
                is SqlValue.Integer -> program.bindLong(index + 1, value.value)
                is SqlValue.Real -> program.bindDouble(index + 1, value.value)
                is SqlValue.Blob -> program.bindBlob(index + 1, value.bytes())
            } }
        }
        return object : SqliteDriver {
            override fun execute(sql: String, parameters: List<SqlValue>) {
                database.compileStatement(sql).use { statement -> bind(statement, parameters); statement.execute() }
            }
            override fun scan(sql: String, parameters: List<SqlValue>, visit: (SqlRow) -> Unit) {
                database.rawQueryWithFactory({ _, driver, editTable, query ->
                    bind(query, parameters)
                    SQLiteCursor(driver, editTable, query)
                }, sql, emptyArray(), "").use { cursor ->
                    val names = cursor.columnNames.toList()
                    while (cursor.moveToNext()) visit(SqlRow(names, (0 until cursor.columnCount).map { index ->
                        when (cursor.getType(index)) {
                            Cursor.FIELD_TYPE_NULL -> SqlValue.Null
                            Cursor.FIELD_TYPE_INTEGER -> SqlValue.Integer(cursor.getLong(index))
                            Cursor.FIELD_TYPE_FLOAT -> SqlValue.Real(cursor.getDouble(index))
                            Cursor.FIELD_TYPE_STRING -> SqlValue.Text(cursor.getString(index))
                            Cursor.FIELD_TYPE_BLOB -> SqlValue.Blob(cursor.getBlob(index))
                            else -> error("Unknown SQLite column type")
                        }
                    }))
                }
            }
            override fun close() { database.close() }
        }
    }
}
