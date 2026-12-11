package com.mindtravel.reduction.plugin.harness.shared

import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import com.mindtravel.reduction.runtime.api.storage.SqlSession

/**
 * The one application-owned session store. Every row change in the delivery and question
 * tables appends an immutable event to `session_event` in the same SQLite transaction, so the
 * delivery/question tables are a rebuildable view of that log. The fixed SuperAgent engine's
 * `orchestrator.sqlite` and `sessions.sqlite` are caches owned by that engine, not this store.
 */
object SessionSchema {
    const val CURRENT_VERSION = 1L
    const val EVENT_TABLE = "session_event"
    const val VERSION_TABLE = "session_store_schema"
    const val MIGRATION_TABLE = "legacy_session_migration"

    class UnsupportedVersion(message: String) : IllegalStateException(message)

    private val core = listOf(
        "CREATE TABLE IF NOT EXISTS $VERSION_TABLE(id INTEGER PRIMARY KEY CHECK(id=1), version INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS $EVENT_TABLE(seq INTEGER PRIMARY KEY AUTOINCREMENT, session_id TEXT NOT NULL, " +
            "kind TEXT NOT NULL, content TEXT NOT NULL, at INTEGER NOT NULL, source TEXT NOT NULL)",
        "CREATE INDEX IF NOT EXISTS ${EVENT_TABLE}_session ON $EVENT_TABLE(session_id, seq)",
        "CREATE TABLE IF NOT EXISTS $MIGRATION_TABLE(source TEXT PRIMARY KEY, size INTEGER NOT NULL, " +
            "sha256 TEXT NOT NULL, at INTEGER NOT NULL)",
        "CREATE TRIGGER IF NOT EXISTS ${EVENT_TABLE}_no_update BEFORE UPDATE ON $EVENT_TABLE " +
            "BEGIN SELECT RAISE(ABORT, 'session_event is append-only'); END",
        "CREATE TRIGGER IF NOT EXISTS ${EVENT_TABLE}_no_delete BEFORE DELETE ON $EVENT_TABLE " +
            "BEGIN SELECT RAISE(ABORT, 'session_event is append-only'); END",
    )

    private val conversationTables = listOf(
        "CREATE TABLE IF NOT EXISTS conversation_delivery_schema(version INTEGER NOT NULL, scope TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS conversation_route(id TEXT PRIMARY KEY, value TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS conversation_message(seq INTEGER PRIMARY KEY AUTOINCREMENT, id TEXT UNIQUE NOT NULL, " +
            "core_id TEXT UNIQUE NOT NULL, route TEXT NOT NULL, value TEXT NOT NULL, offerable INTEGER NOT NULL DEFAULT 1)",
        "CREATE TABLE IF NOT EXISTS conversation_offer(message TEXT NOT NULL, recipient TEXT NOT NULL, at INTEGER NOT NULL, " +
            "PRIMARY KEY(message, recipient))",
        "CREATE TABLE IF NOT EXISTS conversation_receipt(message TEXT NOT NULL, recipient TEXT NOT NULL, displayed TEXT, " +
            "saved_at INTEGER, cleared_at INTEGER, legacy_at INTEGER, PRIMARY KEY(message, recipient))",
        "CREATE TABLE IF NOT EXISTS conversation_clear(recipient TEXT PRIMARY KEY, cutoff INTEGER NOT NULL)",
        "CREATE TABLE IF NOT EXISTS conversation_confirmation(seq INTEGER PRIMARY KEY AUTOINCREMENT, " +
            "message TEXT UNIQUE NOT NULL, outcome TEXT NOT NULL, applied INTEGER NOT NULL DEFAULT 0)",
    )

    private val questionTables = listOf(
        "CREATE TABLE IF NOT EXISTS super_question(id TEXT PRIMARY KEY, project TEXT NOT NULL, " +
            "root TEXT NOT NULL, prompt TEXT NOT NULL, choices TEXT NOT NULL, recipient TEXT NOT NULL DEFAULT 'super', " +
            "subject_context TEXT NOT NULL DEFAULT '')",
        "CREATE TABLE IF NOT EXISTS user_answer(version TEXT PRIMARY KEY, answer TEXT NOT NULL, " +
            "shown_question TEXT, source_question TEXT)",
        "CREATE TABLE IF NOT EXISTS answer_delivery(version TEXT PRIMARY KEY REFERENCES user_answer(version), " +
            "project TEXT NOT NULL, scope TEXT NOT NULL, origin TEXT NOT NULL, pending TEXT NOT NULL)",
        "CREATE TABLE IF NOT EXISTS question_archive(version TEXT PRIMARY KEY, project TEXT NOT NULL, " +
            "item TEXT NOT NULL, source TEXT NOT NULL, prompt TEXT NOT NULL, at INTEGER NOT NULL)",
    )

    private data class RowEvents(
        val table: String,
        val kind: String,
        val source: String,
        val columns: List<String>,
        val session: (String) -> String,
    )

    private val conversationEvents = listOf(
        RowEvents("conversation_route", "conversation.route", "conversation-delivery", listOf("id", "value")) { p ->
            "COALESCE(json_extract($p.value, '$.conversationId'), $p.id)"
        },
        RowEvents("conversation_message", "conversation.message", "conversation-delivery",
            listOf("seq", "id", "core_id", "route", "value", "offerable")) { p ->
            "COALESCE((SELECT json_extract(r.value, '$.conversationId') FROM conversation_route r " +
                "WHERE r.id=$p.route), $p.id)"
        },
        RowEvents("conversation_offer", "conversation.offer", "conversation-delivery",
            listOf("message", "recipient", "at")) { p -> messageSession(p) },
        RowEvents("conversation_receipt", "conversation.receipt", "conversation-delivery",
            listOf("message", "recipient", "displayed", "saved_at", "cleared_at", "legacy_at")) { p -> messageSession(p) },
        RowEvents("conversation_clear", "conversation.clear", "conversation-delivery", listOf("recipient", "cutoff")) { p ->
            "$p.recipient"
        },
        RowEvents("conversation_confirmation", "conversation.confirmation", "conversation-delivery",
            listOf("seq", "message", "outcome", "applied")) { p -> messageSession(p) },
    )

    private val questionEvents = listOf(
        RowEvents("super_question", "question.super_question", "assistant-questions",
            listOf("id", "project", "root", "prompt", "choices", "recipient", "subject_context")) { p -> "$p.project" },
        RowEvents("user_answer", "question.user_answer", "assistant-questions",
            listOf("version", "answer", "shown_question", "source_question")) { p -> "$p.version" },
        RowEvents("answer_delivery", "question.answer_delivery", "assistant-questions",
            listOf("version", "project", "scope", "origin", "pending")) { p -> "$p.version" },
        RowEvents("question_archive", "question.question_archive", "assistant-questions",
            listOf("version", "project", "item", "source", "prompt", "at", "origin", "restored_at")) { p -> "$p.version" },
    )

    private val allEvents = conversationEvents + questionEvents

    fun installCore(sql: SqlSession) {
        core.forEach(sql::execute)
        val version = sql.query("SELECT version FROM $VERSION_TABLE WHERE id=1").singleOrNull()?.long(0)
        if (version == null) sql.execute("INSERT INTO $VERSION_TABLE(id, version) VALUES(1, ?)", CURRENT_VERSION)
        else requireVersion(version)
    }

    fun installCore(sql: LedgerSql) {
        core.forEach { sql.execute(it) }
        val version = sql.rows("SELECT version FROM $VERSION_TABLE WHERE id=1").singleOrNull()?.single()?.toLong()
        if (version == null) sql.execute("INSERT INTO $VERSION_TABLE(id, version) VALUES(1, ?)", CURRENT_VERSION.toString())
        else requireVersion(version)
    }

    fun installConversationTables(sql: SqlSession) = conversationTables.forEach(sql::execute)
    fun installConversationTables(sql: LedgerSql) = conversationTables.forEach { sql.execute(it) }

    fun installQuestionTables(sql: SqlSession) {
        questionTables.forEach(sql::execute)
        addArchiveColumns(sql.query("PRAGMA table_info(question_archive)").map { it.text(1) },
            { sql.execute("ALTER TABLE question_archive ADD COLUMN origin TEXT") },
            { sql.execute("ALTER TABLE question_archive ADD COLUMN restored_at INTEGER") })
    }

    fun installQuestionTables(sql: LedgerSql) {
        questionTables.forEach { sql.execute(it) }
        addArchiveColumns(sql.rows("PRAGMA table_info(question_archive)").map { it[1] },
            { sql.execute("ALTER TABLE question_archive ADD COLUMN origin TEXT") },
            { sql.execute("ALTER TABLE question_archive ADD COLUMN restored_at INTEGER") })
    }

    /** Installs the row-change log triggers for the tables that already exist. */
    fun installTriggers(sql: SqlSession) {
        val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table'").map { it.text(0) }.toSet()
        eventStatements().filter { it.first in tables }.forEach { (_, statements) -> statements.forEach(sql::execute) }
    }

    fun installTriggers(sql: LedgerSql) {
        val tables = sql.rows("SELECT name FROM sqlite_master WHERE type='table'").map { it.single() }.toSet()
        eventStatements().filter { it.first in tables }.forEach { (_, statements) -> statements.forEach { sql.execute(it) } }
    }

    fun dropTriggers(sql: SqlSession) = allEvents.forEach { event ->
        listOf("insert", "update", "delete").forEach { op -> sql.execute("DROP TRIGGER IF EXISTS ${triggerName(event, op)}") }
    }

    fun dropTriggers(sql: LedgerSql) = allEvents.forEach { event ->
        listOf("insert", "update", "delete").forEach { op -> sql.execute("DROP TRIGGER IF EXISTS ${triggerName(event, op)}") }
    }

    /** Projection tables in the order a rebuild must clear them when foreign keys are on. */
    fun projectionTables(): List<String> = listOf(
        "answer_delivery", "user_answer", "question_archive", "super_question",
        "conversation_confirmation", "conversation_clear", "conversation_receipt",
        "conversation_offer", "conversation_message", "conversation_route",
    )

    fun eventKindToTable(kind: String): String? = when (kind.substringBeforeLast('.')) {
        "conversation.route" -> "conversation_route"
        "conversation.message" -> "conversation_message"
        "conversation.offer" -> "conversation_offer"
        "conversation.receipt" -> "conversation_receipt"
        "conversation.clear" -> "conversation_clear"
        "conversation.confirmation" -> "conversation_confirmation"
        "question.super_question" -> "super_question"
        "question.user_answer" -> "user_answer"
        "question.answer_delivery" -> "answer_delivery"
        "question.question_archive" -> "question_archive"
        else -> null
    }

    private fun requireVersion(version: Long) {
        if (version > CURRENT_VERSION)
            throw UnsupportedVersion("Session store schema version $version is newer than supported version $CURRENT_VERSION")
        if (version < CURRENT_VERSION)
            throw UnsupportedVersion("Session store schema version $version is older than supported version $CURRENT_VERSION")
    }

    private fun addArchiveColumns(columns: List<String>, addOrigin: () -> Unit, addRestoredAt: () -> Unit) {
        if ("origin" !in columns) addOrigin()
        if ("restored_at" !in columns) addRestoredAt()
    }

    private fun messageSession(prefix: String) =
        "COALESCE((SELECT json_extract(r.value, '$.conversationId') FROM conversation_message m " +
            "JOIN conversation_route r ON r.id=m.route WHERE m.id=$prefix.message), $prefix.message)"

    private fun eventStatements(): List<Pair<String, List<String>>> = allEvents.map { event ->
        event.table to listOf("insert", "update", "delete").map { operation ->
            val recent = if (operation == "delete") "OLD" else "NEW"
            val columns = event.columns.joinToString(",") { "'$it', $recent.$it" }
            "CREATE TRIGGER IF NOT EXISTS ${triggerName(event, operation)} AFTER ${operation.uppercase()} ON ${event.table} " +
                "BEGIN INSERT INTO $EVENT_TABLE(session_id, kind, content, at, source) VALUES(" +
                "(${event.session(recent)}), '${event.kind}.$operation', json_object($columns), " +
                "CAST(strftime('%s', 'now') AS INTEGER) * 1000, '${event.source}'); END"
        }
    }

    private fun triggerName(event: RowEvents, operation: String) = "${event.table}_session_$operation"
}
