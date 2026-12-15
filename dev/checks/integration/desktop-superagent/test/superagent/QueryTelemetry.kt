package com.mindtravel.reduction.checks.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.storage.SqlRow
import com.mindtravel.reduction.runtime.api.storage.SqlSession
import com.mindtravel.reduction.runtime.api.storage.SqlValue
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** Records actual SQL statements and the rows each scanned statement returned. */
internal class QueryTelemetry {
    data class Statement(val sql: String, val parameterText: String, val rows: Int)
    val statements = CopyOnWriteArrayList<Statement>()

    fun wrap(database: SqliteDatabase): SqliteDatabase = Wrapped(database, this)

    fun reset() {
        statements.clear()
    }

    fun matching(fragment: String) = statements.filter { it.sql.contains(fragment) }
    fun rowsMatching(fragment: String) = matching(fragment).filter { it.rows >= 0 }.sumOf { it.rows }

    private fun record(sql: String, parameters: List<SqlValue>, rows: Int) {
        statements.add(Statement(sql, parameters.joinToString(",") { it.toString() }, rows))
    }

    private class Session(private val session: SqlSession, private val telemetry: QueryTelemetry) : SqlSession {
        override fun execute(sql: String, parameters: List<SqlValue>) {
            telemetry.record(sql, parameters, -1)
            session.execute(sql, parameters)
        }
        override fun scan(sql: String, parameters: List<SqlValue>, visit: (SqlRow) -> Unit) {
            var count = 0
            session.scan(sql, parameters) { row -> count++; visit(row) }
            telemetry.record(sql, parameters, count)
        }
    }

    private class Wrapped(private val database: SqliteDatabase, private val telemetry: QueryTelemetry) : SqliteDatabase {
        override fun <T> withSession(work: (SqlSession) -> T): T =
            database.withSession { work(Session(it, telemetry)) }

        override fun <T> transaction(work: (SqlSession) -> T): T =
            database.transaction { work(Session(it, telemetry)) }

        override fun afterCommit(action: () -> Unit) = database.afterCommit(action)
        override fun close() = database.close()
    }
}

private val metricDirectory = File("build/reports/s22-perf")
internal fun writeMetric(name: String, value: org.json.JSONObject) {
    metricDirectory.mkdirs()
    File(metricDirectory, name + ".json").writeText(value.toString(2))
}
