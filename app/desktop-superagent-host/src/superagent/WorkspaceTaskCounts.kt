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
 * This one read-only transaction returns the folder's four counts and its waiting list together,
 * so a row's number and the list opened from it cannot disagree.
 *
 * A long question is truncated here; the existing ticket attention page returns its full text.
 */
internal fun workspaceTaskFacts(database: File): JSONObject {
    val counts = JSONObject().put("succeeded", 0).put("inProgress", 0).put("waiting", 0).put("interrupted", 0)
    val waiting = JSONArray()
    val facts = JSONObject().put("taskCounts", counts).put("waiting", waiting)
    if (Files.notExists(database.toPath())) return facts
    DriverManager.getConnection("jdbc:sqlite:" + database.toURI().toASCIIString() + "?mode=ro").use { connection ->
        connection.autoCommit = false
        try {
            connection.createStatement().use { statement ->
                // A newly opened workspace can still be creating its schema in another transaction.
                statement.executeQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='ticket'").use {
                    if (!it.next()) return facts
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
                statement.executeQuery("""
                    SELECT json_extract(value, '$.id') AS id,
                           json_extract(value, '$.title') AS title,
                           json_extract(value, '$.attention.question') AS question
                    FROM ticket WHERE $OPEN_ATTENTION ORDER BY rowid
                """.trimIndent()).use { rows ->
                    while (rows.next()) {
                        val id = rows.getString("id") ?: continue
                        val question = rows.getString("question").orEmpty()
                        waiting.put(JSONObject()
                            .put("ticket_id", id)
                            .put("title", rows.getString("title").orEmpty())
                            .put("question", preview(question))
                            .put("chars", question.length)
                            .put("read", "ticket/$id/attention"))
                    }
                }
            }
        } finally {
            connection.rollback()
        }
    }
    return facts
}
