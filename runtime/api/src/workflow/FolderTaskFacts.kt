package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONObject

/**
 * The task facts of one bound folder, independent of the harness behind it.
 *
 * A folder row shows four counts and the management view reads task details. Both read this
 * interface instead of the harness itself, so switching harnesses does not change the folder UI.
 * The current SuperAgent harness implements it by wrapping calls it already exposes; see
 * docs/plugin/standard/tasks.md.
 */
interface FolderTaskFacts {
    /**
     * The four counts on a folder row: `succeeded`, `inProgress`, `waiting` and `interrupted`,
     * each a non-negative integer. This is the same object the harness `workspaces()` row carries
     * as `taskCounts`.
     */
    fun taskCounts(project: String): JSONObject

    /**
     * The task details the management view reads. This wraps the harness `read(project, query,
     * offset)` view; it does not add a second task protocol.
     */
    fun taskDetails(project: String, query: String? = null, offset: Long = 0): JSONObject
}
