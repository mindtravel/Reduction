package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.io.EntryFile
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import org.json.JSONObject
import java.io.File

/** One workspace's short description and when it was written, keyed by the workspace project id. */
data class WorkspaceSummary(val text: String, val at: Long)

/**
 * The workspace summaries live in the desktop config directory, apart from any workspace directory,
 * so a read-only workspace can still maintain its own summary.
 */
class WorkspaceSummaries(private val file: File) {
    fun read(): Map<String, WorkspaceSummary> = declaration.readEntries(file)

    fun replace(project: String, text: String, at: Long) =
        declaration.saveEntry(file, project, WorkspaceSummary(text, at))

    companion object {
        internal val declaration: EntryFile<WorkspaceSummary> = EntryFile(
            name = "workspace-summaries.json",
            writes = 1,
            reads = 1..1,
            parse = { _, value ->
                val row = value as? JSONObject ?: error("不是对象")
                WorkspaceSummary(row.getString("text"), row.getLong("at"))
            },
            render = { JSONObject().put("text", it.text).put("at", it.at) },
            onUnreadableSave = SavePolicy.BackupThenOverwrite,
            report = { Logs.add(it) }
        )
    }
}
