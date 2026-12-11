package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.data.storage.sqlite.JdbcSqliteDatabase
import com.mindtravel.reduction.plugin.harness.shared.SessionSchema
import com.mindtravel.reduction.runtime.api.storage.SqlValue
import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** One immutable fact in the application's append-only conversation log. */
data class SessionRecord(
    val sequence: Long,
    val sessionId: String,
    val kind: String,
    val content: String,
    val at: Long,
    val source: String,
) {
    /** Strictly decode the stored fact; a truncated or corrupt record is reported, never skipped. */
    fun payload(): JSONObject = try {
        JSONObject(content)
    } catch (failure: RuntimeException) {
        throw IllegalStateException("Corrupt session event at sequence $sequence: ${failure.message}", failure)
    }
}

/** Reads and appends the application's only conversation fact. */
class SessionLog(private val database: SqliteDatabase) {
    fun append(sessionId: String, kind: String, content: JSONObject, source: String, at: Long = System.currentTimeMillis()): Long {
        require(sessionId.isNotBlank()) { "Session id is required" }
        require(kind.isNotBlank()) { "Session event kind is required" }
        require(source.isNotBlank()) { "Session event source is required" }
        return database.transaction { sql ->
            sql.execute("INSERT INTO ${SessionSchema.EVENT_TABLE}(session_id, kind, content, at, source) VALUES(?,?,?,?,?)",
                sessionId, kind, content.toString(), at, source)
            sql.query("SELECT last_insert_rowid()").single().long(0)
        }
    }

    fun read(sessionId: String, after: Long = 0L, limit: Int = 1_000): List<SessionRecord> {
        require(after >= 0) { "Session cursor cannot be negative" }
        require(limit in 1..10_000) { "Session page size is out of range" }
        return database.withSession { sql ->
            sql.query("SELECT seq, session_id, kind, content, at, source FROM ${SessionSchema.EVENT_TABLE} " +
                "WHERE session_id=? AND seq>? ORDER BY seq LIMIT ?", sessionId, after, limit).map(::record)
        }
    }

    fun all(): List<SessionRecord> = database.withSession { sql ->
        sql.query("SELECT seq, session_id, kind, content, at, source FROM ${SessionSchema.EVENT_TABLE} ORDER BY seq").map(::record)
    }

    fun lastSequence(): Long = database.withSession { sql ->
        sql.query("SELECT COALESCE(MAX(seq), 0) FROM ${SessionSchema.EVENT_TABLE}").single().long(0)
    }

    private fun record(row: com.mindtravel.reduction.runtime.api.storage.SqlRow) = SessionRecord(
        row.long(0), row.text(1), row.text(2), row.text(3), row.long(4), row.text(5))
}

/**
 * The one application session store. The fixed SuperAgent engine's `orchestrator.sqlite` and
 * `sessions.sqlite` remain rebuildable caches; this file is where the app records its own
 * delivery receipts and assistant questions, and where their projection can always be rebuilt.
 */
object SessionStore {
    const val FILE_NAME = "session-log.sqlite3"
    private const val DIRECTORY = "native-runtime"

    fun file(data: File): File = File(File(data, DIRECTORY), FILE_NAME)

    fun ensure(file: File): JdbcSqliteDatabase {
        prepare(file)
        val database = JdbcSqliteDatabase(file)
        try {
            database.transaction { SessionSchema.installCore(it) }
        } catch (failure: Throwable) {
            runCatching { database.close() }
            throw failure
        }
        return database
    }

    fun install(file: File) {
        ensure(file).use { database ->
            database.transaction { sql ->
                SessionSchema.installConversationTables(sql)
                SessionSchema.installQuestionTables(sql)
                SessionSchema.installTriggers(sql)
            }
        }
    }

    /** WAL keeps one reader from blocking the writer while several workspaces share this file. */
    private fun prepare(file: File) {
        file.absoluteFile.parentFile.mkdirs()
        java.sql.DriverManager.getConnection("jdbc:sqlite:" + file.absolutePath).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("PRAGMA busy_timeout=15000")
                statement.execute("PRAGMA journal_mode=WAL")
            }
        }
    }
}

/** Rebuilds the delivery/question projections and task counts from the log alone. */
object SessionProjection {
    fun rebuild(database: SqliteDatabase): Int {
        val records = SessionLog(database).all()
        database.transaction { sql ->
            val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table'").map { it.text(0) }.toSet()
            SessionSchema.dropTriggers(sql)
            SessionSchema.projectionTables().filter { it in tables }.forEach { sql.execute("DELETE FROM $it") }
            for (record in records) {
                val table = SessionSchema.eventKindToTable(record.kind) ?: continue
                if (table !in tables) continue
                insert(sql, table, record.payload())
            }
            SessionSchema.installTriggers(sql)
        }
        return records.size
    }

    /** Counts work from a log of committed ticket snapshots, without reading the engine cache. */
    fun taskCounts(records: List<SessionRecord>): JSONObject {
        val counts = JSONObject().put("succeeded", 0).put("inProgress", 0).put("waiting", 0).put("interrupted", 0)
        for (record in records) {
            if (record.kind != "task.snapshot") continue
            val category = ticketCategory(record.payload())
            counts.put(category, counts.getInt(category) + 1)
        }
        return counts
    }

    fun taskSnapshot(ticket: JSONObject): JSONObject = JSONObject(ticket.toString())

    fun ticketCategory(ticket: JSONObject): String {
        val ended = ticket.opt("ended")
        val hasEnded = ended != null && ended != JSONObject.NULL
        val outcome = (ended as? JSONObject)?.optString("outcome")
        if (outcome == "completed" || outcome == "merged") return "succeeded"
        if (hasEnded) return "interrupted"
        if (ticket.opt("attention") is JSONObject) return "waiting"
        val assignments = ticket.optJSONArray("assignments")
        val last = assignments?.optJSONObject(assignments.length() - 1)
        val report = last?.optJSONObject("report")
        if (report?.optString("state") == "failed" || report?.optString("state") == "blocked") return "interrupted"
        return "inProgress"
    }

    private fun insert(sql: com.mindtravel.reduction.runtime.api.storage.SqlSession, table: String, value: JSONObject) {
        val columns = value.keys().asSequence().toList()
        if (columns.isEmpty()) return
        val parameters = columns.map { key -> jsonValue(value.get(key)) }
        sql.execute("INSERT OR REPLACE INTO $table(${columns.joinToString(",")}) " +
            "VALUES(${columns.joinToString(",") { "?" }})", parameters)
    }

    private fun jsonValue(value: Any?): SqlValue = when (value) {
        null, JSONObject.NULL -> SqlValue.Null
        is Number -> if (value is Double || value is Float) SqlValue.Real(value.toDouble()) else SqlValue.Integer(value.toLong())
        is Boolean -> SqlValue.Integer(if (value) 1 else 0)
        is JSONArray, is JSONObject -> SqlValue.Text(value.toString())
        else -> SqlValue.Text(value.toString())
    }
}
