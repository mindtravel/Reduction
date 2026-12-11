package com.mindtravel.reduction.app.desktopsuperagent.host

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.io.EntryFile
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import org.json.JSONArray
import java.io.File

/**
 * Host-owned sidecar with one workspace list per ticket, beside the ticket grant sidecar. The
 * engine Ticket is frozen, so the list lives here. Reading is strict: a row that is not a string
 * array is refused rather than silently dropped. A ticket with no row has no workspace.
 */
class TicketWorkspaceStore(private val file: File) {
    private val lock = Any()

    private val entries = EntryFile<List<String>>(
        name = "ticket-workspaces.json",
        writes = 1,
        reads = 1..1,
        parse = { _, value ->
            val array = value as? JSONArray ?: throw IllegalArgumentException("不是数组")
            (0 until array.length()).map { index ->
                array.opt(index) as? String ?: throw IllegalArgumentException("工作区名不是字符串")
            }
        },
        render = { JSONArray(it) },
        onUnreadableSave = SavePolicy.BackupThenOverwrite,
        report = { Logs.add("ticket-workspaces.json：$it") }
    )

    fun read(ticketId: String): List<String>? {
        if (!file.isFile) return null
        return synchronized(lock) { entries.readEntriesStrict(file)[ticketId] }
    }

    fun write(ticketId: String, workspaces: List<String>) = synchronized(lock) {
        entries.saveEntry(file, ticketId, workspaces)
    }
}
