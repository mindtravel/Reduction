/* Kotlin port of pinned SuperAgent app/store-read.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread

data class TimelinePlace(val at: String, val id: String)
data class Page<T>(val items: List<T>, val more: Boolean)
data class TicketPage(val items: List<Ticket>, val total: Int)
data class TriggerStats(val received: Long, val filtered: Long, val lastAt: String)
data class Flow(val judged: Long, val accepted: Long)
data class Neighbours(val before: Trigger?, val after: Trigger?)
data class FailingReply(val receipt: Receipt, val attempts: Long, val error: String)

/** Read-only projections for tools, Source polling and management views. */
class StoreRead internal constructor(private val store: Store) {
    fun recentTriggers(offset: Int = 0, limit: Int = 50) =
        store.values("SELECT value FROM trigger ORDER BY rowid DESC LIMIT ? OFFSET ?", limit, offset).map(Trigger::fromJson)
    fun triggerStats(since: String): Map<String, TriggerStats> = store.readSql { db ->
        db.query("SELECT json_extract(t.value,'$.source'),COALESCE(MAX(t.at),''),COALESCE(SUM(t.at>=?),0)," +
            "COALESCE(SUM(t.at>=? AND json_extract(d.value,'$.filtered') IS NOT NULL),0) " +
            "FROM trigger t LEFT JOIN disposition d ON d.id=t.id GROUP BY json_extract(t.value,'$.source')",
            since,since).associate { it.text(0) to TriggerStats(it.long(2),it.long(3),it.text(1)) }
    }
    fun flow(since: String): Flow = store.readSql { db ->
        val judged = db.query("SELECT COUNT(DISTINCT t.id) FROM decision d,json_each(json_extract(d.value,'$.triggerIds')) j " +
            "JOIN trigger t ON t.id=j.value WHERE t.at>=? AND NOT EXISTS " +
            "(SELECT 1 FROM disposition s WHERE s.id=t.id AND json_extract(s.value,'$.filtered') IS NOT NULL)",since).single().long(0)
        val accepted = db.query("SELECT COUNT(DISTINCT d.id) FROM decision d,json_each(json_extract(d.value,'$.triggerIds')) j " +
            "JOIN trigger t ON t.id=j.value WHERE json_extract(d.value,'$.kind') IN ('accept','reopen') AND t.at>=?",since).single().long(0)
        Flow(judged,accepted)
    }
    fun triggers(source: String? = null, filtered: Boolean = false, offset: Int = 0, limit: Int = 50): Page<Trigger> {
        val where = mutableListOf<String>(); val args = mutableListOf<Any?>()
        if (!source.isNullOrEmpty()) { where.add("json_extract(t.value,'$.source')=?"); args.add(source) }
        if (filtered) where.add("json_extract(d.value,'$.filtered') IS NOT NULL")
        val query = "SELECT t.value FROM trigger t LEFT JOIN disposition d ON d.id=t.id" +
            (if (where.isEmpty()) "" else " WHERE "+where.joinToString(" AND ")) + " ORDER BY t.at DESC LIMIT ? OFFSET ?"
        args.add(limit+1); args.add(offset)
        val rows=store.values(query,*args.toTypedArray())
        return Page(rows.take(limit).map(Trigger::fromJson),rows.size>limit)
    }
    fun threadTriggers(key: String, limit: Int = 50, before: TimelinePlace? = null, through: Boolean = false): List<Trigger> {
        val bound=if(before==null) "" else " AND (x.at,x.id) "+(if(through) "<=" else "<")+" (?,?)"
        val args=listOf(key)+ (before?.let { listOf(it.at,it.id) } ?: emptyList()) + listOf(limit)
        return store.values("SELECT t.value FROM trigger_thread x JOIN trigger t ON t.id=x.id WHERE x.thread=?"+bound+
            " ORDER BY x.at DESC,x.id DESC LIMIT ?",*args.toTypedArray()).map(Trigger::fromJson).reversed()
    }
    fun threadPage(key: String, offset: Int, limit: Int) =
        store.values("SELECT t.value FROM trigger_thread x JOIN trigger t ON t.id=x.id WHERE x.thread=? " +
            "ORDER BY x.at DESC,t.rowid DESC LIMIT ? OFFSET ?",key,limit,offset).map(Trigger::fromJson)
    fun neighbours(key: String, at: String, id: String): Neighbours {
        fun nearest(side: String): Trigger? = store.values(
            "SELECT t.value FROM trigger_thread x JOIN trigger t ON t.id=x.id WHERE x.thread=? AND (x.at,x.id) "+side+" (?,?) " +
                "AND json_extract(t.value,'$.meta.ci') IS NULL ORDER BY x.at "+(if(side=="<") "DESC" else "ASC")+
                ",x.id "+(if(side=="<") "DESC" else "ASC")+" LIMIT 1",key,at,id).firstOrNull()?.let(Trigger::fromJson)
        return Neighbours(nearest("<"),nearest(">"))
    }
    fun firstTrigger(key: String, humanOnly: Boolean = false): Trigger? =
        store.values("SELECT t.value FROM trigger_thread x JOIN trigger t ON t.id=x.id WHERE x.thread=? "+
            (if(humanOnly) "AND x.human=1 " else "")+"ORDER BY x.at ASC,t.rowid ASC LIMIT 1",key).firstOrNull()?.let(Trigger::fromJson)
    fun search(query: String, limit: Int = 20): List<Trigger> {
        val escaped=query.replace("\\","\\\\").replace("%","\\%").replace("_","\\_")
        return store.values("SELECT value FROM trigger WHERE id=? OR json_extract(value,'$.url') LIKE ? ESCAPE '\\' " +
            "OR json_extract(value,'$.meta.messageId')=? OR json_extract(value,'$.text') LIKE ? ESCAPE '\\' ORDER BY at DESC LIMIT ?",
            query,escaped+"%",query,"%"+escaped+"%",limit).map(Trigger::fromJson)
    }
    fun recentDecisions(offset: Int = 0, limit: Int = 50) =
        store.values("SELECT value FROM decision ORDER BY rowid DESC LIMIT ? OFFSET ?",limit,offset).map(Decision::fromJson)
    fun decisions(kinds: List<String>, since: String, offset: Int, limit: Int): Page<Decision> {
        val where=mutableListOf<String>(); val args=mutableListOf<Any?>()
        if(kinds.isNotEmpty()) { where.add("json_extract(d.value,'$.kind') IN ("+kinds.joinToString(",") { "?" }+")"); args.addAll(kinds) }
        if(since.isNotEmpty()) {
            where.add("EXISTS (SELECT 1 FROM json_each(json_extract(d.value,'$.triggerIds')) j JOIN trigger t ON t.id=j.value WHERE t.at>=?)")
            args.add(since)
        }
        val query="SELECT d.value FROM decision d"+(if(where.isEmpty()) "" else " WHERE "+where.joinToString(" AND "))+
            " ORDER BY d.rowid DESC LIMIT ? OFFSET ?"
        args.add(limit+1); args.add(offset)
        val rows=store.values(query,*args.toTypedArray())
        return Page(rows.take(limit).map(Decision::fromJson),rows.size>limit)
    }
    fun decisionsOfKinds(kinds: List<String>, limit: Int = 30) =
        store.values("SELECT value FROM decision WHERE json_extract(value,'$.kind') IN ("+kinds.joinToString(",") { "?" }+
            ") ORDER BY rowid DESC LIMIT ?",*(kinds+listOf(limit)).toTypedArray()).map(Decision::fromJson)
    fun failingReplies(): List<FailingReply> = store.readSql { db ->
        db.query("SELECT o.value,e.attempts,e.error FROM effect e JOIN outbox o ON o.id=e.key " +
            "WHERE e.kind='reply' AND e.attempts>0 ORDER BY e.seq").map {
            FailingReply(Receipt.fromJson(org.json.JSONObject(it.text(0))),it.long(1),it.text(2))
        }
    }
    fun droppedReplies(limit: Int = 20) = store.values(
        "SELECT value FROM outbox WHERE dropped IS NOT NULL ORDER BY dropped DESC LIMIT ?",limit).map(Receipt::fromJson)
    fun droppedSince(since: String): Long = store.readSql {
        it.query("SELECT COUNT(*) FROM outbox WHERE dropped>=?",since).single().long(0)
    }
    /** One statement keeps the total and the newest page from the same SQLite snapshot. */
    fun ticketPage(offset: Long, limit: Int): TicketPage = store.readSql { db ->
        require(limit >= 0) { "Page limit cannot be negative" }
        val rows = db.query(
            "WITH page AS (SELECT rowid AS ticket_rowid, value FROM ticket ORDER BY rowid DESC LIMIT ? OFFSET ?), " +
                "total AS (SELECT COUNT(*) AS total FROM ticket) " +
                "SELECT total.total, page.value FROM total LEFT JOIN page ON 1=1 ORDER BY page.ticket_rowid DESC",
            limit, offset.coerceAtLeast(0L))
        val total = (rows.firstOrNull()?.long(0) ?: 0L).toInt()
        TicketPage(rows.mapNotNull { row -> if (row.isNull(1)) null else Ticket.fromJson(org.json.JSONObject(row.text(1))) }, total)
    }
    fun subscribedThreads(source: String? = null): List<AgentThread> =
        (if(!source.isNullOrEmpty()) store.values("SELECT value FROM thread WHERE subscribed=? ORDER BY rowid",source)
        else store.values("SELECT value FROM thread INDEXED BY thread_subscribed WHERE subscribed IS NOT NULL ORDER BY rowid"))
            .map(AgentThread::fromJson)
}
