package com.mindtravel.reduction.runtime.permissions

import com.mindtravel.reduction.logging.diagnostics.Logs
import com.mindtravel.reduction.runtime.api.diagnostics.WorkspaceStageProbe
import com.mindtravel.reduction.runtime.api.io.EntryFile
import com.mindtravel.reduction.runtime.api.io.SavePolicy
import org.json.JSONObject
import java.io.File

/**
 * Host-owned sidecar that stores exactly one [TicketGrant] per ticket. The engine Ticket format is
 * frozen, so the grant lives beside it and is written the first time the ticket or a caller asks.
 * Reading is strict: a row with an unknown field or a bad value is refused, never ignored.
 */
class TicketGrantStore(private val file: File) {
    private val lock = Any()

    private val entries = EntryFile<TicketGrant>(
        name = "ticket-grants.json",
        writes = 1,
        reads = 1..1,
        parse = { _, value -> TicketGrant.fromJson(value as? JSONObject ?: error("不是对象")) },
        render = { it.toJson() },
        onUnreadableSave = SavePolicy.BackupThenOverwrite,
        report = { Logs.add("ticket-grants.json：$it") }
    )

    fun read(ticketId: String): TicketGrant? {
        if (!file.isFile) return null
        return synchronized(lock) { WorkspaceStageProbe.measure("grant.read") { entries.readEntriesStrict(file)[ticketId] } }
    }

    /** Return the stored grant, or derive, persist and return it exactly once. */
    fun ensure(ticketId: String, derive: () -> TicketGrant): TicketGrant = WorkspaceStageProbe.measure("grant.ensure") {
        synchronized(lock) {
            val stored = if (file.isFile) entries.readEntriesStrict(file)[ticketId] else null
            if (stored != null) return@synchronized stored
            val grant = derive()
            entries.saveEntry(file, ticketId, grant)
            grant
        }
    }

    fun write(ticketId: String, grant: TicketGrant) = synchronized(lock) {
        entries.saveEntry(file, ticketId, grant)
    }
}
