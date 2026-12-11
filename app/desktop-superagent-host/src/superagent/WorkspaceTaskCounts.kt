package com.mindtravel.reduction.app.desktopsuperagent.superagent

import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import org.json.JSONObject

/**
 * The engine's `orchestrator.sqlite` is a rebuildable cache, not the application's session fact.
 * These read-only views may query it directly; [SessionProjection.taskCounts] can recompute the
 * same counts from committed ticket snapshots in `session-log.sqlite3` alone.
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
            statement.executeQuery("SELECT 1 FROM ticket WHERE open=1 AND json_type(value, '$.attention')='object' LIMIT 1").use {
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
                    WHEN open=1 AND json_type(value, '$.attention')='object' THEN 'waiting'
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
