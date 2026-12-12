package com.mindtravel.reduction.data.storage.sqlite

import com.mindtravel.reduction.runtime.api.storage.SqliteDriver

import com.mindtravel.reduction.runtime.api.storage.SqlValue

import com.mindtravel.reduction.runtime.api.storage.SqlRow

import java.io.File
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.Types

/** JDBC binding for the shared SQLite contract; journal-mode changes are explicit. */
class JdbcSqliteDatabase(
    private val file: File, private val busyTimeoutMs: Int = 5_000, report: (Throwable) -> Unit = {}
) : ManagedSqliteDatabase(report) {
    init { require(busyTimeoutMs >= 0) }
    override fun openDriver(): SqliteDriver {
        file.absoluteFile.parentFile.mkdirs()
        val connection = DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath)
        try {
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout=$busyTimeoutMs")
                statement.execute("PRAGMA foreign_keys=ON")
                statement.execute("PRAGMA synchronous=FULL")
            }
        } catch (failure: Throwable) { connection.close(); throw failure }
        fun bind(statement: PreparedStatement, parameters: List<SqlValue>) {
            parameters.forEachIndexed { index, value -> when (value) {
                SqlValue.Null -> statement.setNull(index + 1, Types.NULL)
                is SqlValue.Text -> statement.setString(index + 1, value.value)
                is SqlValue.Integer -> statement.setLong(index + 1, value.value)
                is SqlValue.Real -> statement.setDouble(index + 1, value.value)
                is SqlValue.Blob -> statement.setBytes(index + 1, value.bytes())
            } }
        }
        return object : SqliteDriver {
            override fun execute(sql: String, parameters: List<SqlValue>) {
                connection.prepareStatement(sql).use { statement ->
                    bind(statement, parameters)
                    check(!statement.execute()) { "SQL returns rows; use query or scan" }
                }
            }
            override fun scan(sql: String, parameters: List<SqlValue>, visit: (SqlRow) -> Unit) {
                connection.prepareStatement(sql).use { statement ->
                    bind(statement, parameters)
                    statement.executeQuery().use { result ->
                        val count = result.metaData.columnCount
                        val names = (1..count).map(result.metaData::getColumnLabel)
                        while (result.next()) visit(SqlRow(names, (1..count).map { SqlValue.of(result.getObject(it)) }))
                    }
                }
            }
            override fun close() { connection.close() }
        }
    }
}
