package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.preview
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import org.json.JSONArray
import org.json.JSONObject

/** The same open-attention predicate decides both the waiting count and the waiting list. */
private const val OPEN_ATTENTION = "open=1 AND json_type(value, '$.attention')='object'"

/**
 * The engine's `orchestrator.sqlite` is a rebuildable cache, not the application's session fact.
 * These read-only views query it directly.
 *
 * Polling for questions should only start a runtime when a committed Ticket has a question.
 */
internal fun workspaceHasOpenAttention(database: File): Boolean {
    if (Files.notExists(database.toPath())) return false
    DriverManager.getConnection("jdbc:sqlite:" + database.toURI().toASCIIString() + "?mode=ro").use { connection ->
        connection.createStatement().use { statement ->
            // A newly opened workspace can still be creating its schema in another transaction.
            statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='ticket'").use {
                if (!it.next()) return false
            }
            statement.executeQuery("SELECT 1 FROM ticket WHERE $OPEN_ATTENTION LIMIT 1").use {
                return it.next()
            }
        }
    }
}

/** The directory can be viewed before any workspace engine has started. Counts are a cache view. */
internal fun workspaceTaskCounts(database: File): JSONObject {
    val counts = JSONObject().put("succeeded", 0).put("inProgress", 0).put("waiting", 0).put("interrupted", 0)
    if (Files.notExists(database.toPath())) return counts
    DriverManager.getConnection("jdbc:sqlite:" + database.toURI().toASCIIString() + "?mode=ro").use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='ticket'").use {
                if (!it.next()) return counts
            }
            statement.executeQuery("""
                SELECT CASE
                    WHEN json_extract(value, '$.ended.outcome') IN ('completed','merged') THEN 'succeeded'
                    WHEN json_extract(value, '$.ended') IS NOT NULL THEN 'interrupted'
                    WHEN $OPEN_ATTENTION THEN 'waiting'
                    WHEN json_extract(value, '$.assignments[#-1].report.state') IN ('failed','blocked') THEN 'interrupted'
                    ELSE 'inProgress'
                END AS category, COUNT(*) FROM ticket GROUP BY category
            """.trimIndent()).use { rows ->
                while (rows.next()) counts.put(rows.getString(1), rows.getLong(2))
            }
        }
    }
    return counts
}

/**
 * Every task waiting for an answer, unpaged, from the same read-only cache as the count. A long
 * question is truncated here; the existing ticket attention page still returns its full text.
 */
internal fun workspaceWaitingTickets(database: File): JSONArray {
    val tickets = JSONArray()
    if (Files.notExists(database.toPath())) return tickets
    DriverManager.getConnection("jdbc:sqlite:" + database.toURI().toASCIIString() + "?mode=ro").use { connection ->
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='ticket'").use {
                if (!it.next()) return tickets
            }
            statement.executeQuery("""
                SELECT json_extract(value, '$.id') AS id,
                       json_extract(value, '$.title') AS title,
                       json_extract(value, '$.attention.question') AS question
                FROM ticket WHERE $OPEN_ATTENTION ORDER BY rowid
            """.trimIndent()).use { rows ->
                while (rows.next()) {
                    val id = rows.getString("id") ?: continue
                    val question = rows.getString("question").orEmpty()
                    tickets.put(JSONObject()
                        .put("ticket_id", id)
                        .put("title", rows.getString("title").orEmpty())
                        .put("question", preview(question))
                        .put("chars", question.length)
                        .put("read", "ticket/$id/attention"))
                }
            }
        }
    }
    return tickets
}
