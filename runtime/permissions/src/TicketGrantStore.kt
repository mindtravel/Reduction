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

    /**
     * The parsed file, kept until the file changes. Every write through this store drops it, and a
     * file changed from outside has a new time or size, so a revoked grant is seen on the next read.
     */
    private var parsed: Map<String, TicketGrant>? = null
    private var parsedStamp: Pair<Long, Long>? = null

    private fun stored(): Map<String, TicketGrant> {
        val stamp = file.lastModified() to file.length()
        parsed?.takeIf { parsedStamp == stamp }?.let { return it }
        val fresh = WorkspaceStageProbe.measure("grant.parse") { entries.readEntriesStrict(file) }
        parsed = fresh
        parsedStamp = stamp
        return fresh
    }

    fun read(ticketId: String): TicketGrant? {
        if (!file.isFile) return null
        return synchronized(lock) { WorkspaceStageProbe.measure("grant.read") { stored()[ticketId] } }
    }

    /** Return the stored grant, or derive, persist and return it exactly once. */
    fun ensure(ticketId: String, derive: () -> TicketGrant): TicketGrant = WorkspaceStageProbe.measure("grant.ensure") {
        synchronized(lock) {
            val stored = if (file.isFile) stored()[ticketId] else null
            if (stored != null) return@synchronized stored
            val grant = derive()
            parsed = null
            entries.saveEntry(file, ticketId, grant)
            grant
        }
    }

    fun write(ticketId: String, grant: TicketGrant) = synchronized(lock) {
        parsed = null
        entries.saveEntry(file, ticketId, grant)
    }
}
