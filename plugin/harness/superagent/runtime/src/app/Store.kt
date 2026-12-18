/*
 * Port of SuperAgent src/app/store.ts domain storage and receipts, pinned 8c32a9d.
 * MIT, Copyright (c) 2026 DeepSeek Harness Team; see bundled license.
 */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.runtime.api.storage.SqlSession
import com.mindtravel.reduction.plugin.harness.superagent.core.ChannelRef
import com.mindtravel.reduction.plugin.harness.superagent.core.CoreRecord
import com.mindtravel.reduction.plugin.harness.superagent.core.Decision
import com.mindtravel.reduction.plugin.harness.superagent.core.DecisionRepository
import com.mindtravel.reduction.plugin.harness.superagent.core.OutboundMessage
import com.mindtravel.reduction.plugin.harness.superagent.core.Repositories
import com.mindtravel.reduction.plugin.harness.superagent.core.ThreadRepository
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.core.TicketRepository
import com.mindtravel.reduction.plugin.harness.superagent.core.Trigger
import com.mindtravel.reduction.plugin.harness.superagent.core.TriggerDisposition
import com.mindtravel.reduction.plugin.harness.superagent.core.TriggerRepository
import com.mindtravel.reduction.plugin.harness.superagent.core.instantTime
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.record
import com.mindtravel.reduction.plugin.harness.superagent.core.threadKey
import com.mindtravel.reduction.plugin.harness.superagent.core.Thread as AgentThread
import org.json.JSONObject
import org.json.JSONTokener
import java.time.Instant
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.SuperAgentSettings
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.RoleModel

data class DroppedAt(val at: String, val reason: String)
data class Receipt(val message: OutboundMessage, val status: String, val dropped: DroppedAt? = null) : CoreRecord {
    override fun toJson() = message.toJson().put("status", status).also {
        dropped?.let { d -> it.put("dropped", JSONObject().put("at", d.at).put("reason", d.reason)) }
    }
    companion object {
        fun fromJson(j: JSONObject) = Receipt(
            OutboundMessage(j.getString("id"), ChannelRef.fromJson(j.getJSONObject("channel")),
                j.getString("text"), j.getString("kind"), if (!j.has("ticketId") || j.isNull("ticketId")) null else j.getString("ticketId")),
            j.getString("status"), j.optJSONObject("dropped")?.let { DroppedAt(it.getString("at"), it.getString("reason")) })
    }
}

/**
 * New SuperAgent namespace, through the native SQLite connection port.
 * Windows/Android connection ownership and file locking belong to the workspace host.
 * Opens empty/schema-11 stores; Reduction legacy task databases are never imported here.
 */
class Store(private val connection: SqliteDatabase) :
    Repositories, AutoCloseable {
    init {
        try {
        connection.transaction { sql ->
            val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").map { it.text(0) }
            require(tables.isEmpty() || "kv" in tables) { "The target is not a SuperAgent store; use a new state directory" }
            sql.execute("CREATE TABLE IF NOT EXISTS kv (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
            val version = get("schema")
            require(version == null || version is Number && version.toDouble() == 11.0) {
                "Unsupported SuperAgent database schema $version; this port starts from an empty or schema-11 store"
            }
            sql.execute("CREATE TABLE IF NOT EXISTS trigger (id TEXT PRIMARY KEY, value TEXT NOT NULL, at TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS disposition (id TEXT PRIMARY KEY, value TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS thread (key TEXT PRIMARY KEY, value TEXT NOT NULL, " +
                "active INTEGER AS (CASE WHEN json_array_length(value, '$.pending') > 0 OR json_extract(value, '$.evaluating') IS NOT NULL THEN 1 END), " +
                "subscribed TEXT AS (CASE WHEN json_array_length(value, '$.subscriptions') > 0 THEN json_extract(value, '$.ref.source') END))")
            sql.execute("CREATE TABLE IF NOT EXISTS ticket (id TEXT PRIMARY KEY, value TEXT NOT NULL, " +
                "open INTEGER AS (CASE WHEN json_extract(value, '$.ended') IS NULL THEN 1 END), " +
                "active INTEGER AS (CASE WHEN json_array_length(value, '$.undelivered') > 0 OR json_extract(value, '$.assignments[#-1].state') IN ('pending','running') THEN 1 END))")
            sql.execute("CREATE TABLE IF NOT EXISTS decision (id TEXT PRIMARY KEY, thread TEXT NOT NULL, value TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS outbox (id TEXT PRIMARY KEY, value TEXT NOT NULL, " +
                "dropped TEXT AS (json_extract(value, '$.dropped.at')), " +
                "pending TEXT AS (CASE WHEN json_extract(value, '$.status')='pending' AND json_extract(value, '$.ticketId') IS NOT NULL " +
                "THEN json_extract(value, '$.ticketId') || ' ' || json_extract(value, '$.channel.thread') END))")
            sql.execute("CREATE TABLE IF NOT EXISTS trigger_thread (thread TEXT NOT NULL, id TEXT NOT NULL, at TEXT NOT NULL, human INTEGER NOT NULL, PRIMARY KEY(thread,id))")
            sql.execute("CREATE TABLE IF NOT EXISTS effect (kind TEXT NOT NULL, key TEXT NOT NULL, value TEXT NOT NULL, seq INTEGER NOT NULL, " +
                "generation INTEGER NOT NULL DEFAULT 0, attempts INTEGER NOT NULL DEFAULT 0, error TEXT NOT NULL DEFAULT '', due INTEGER NOT NULL, " +
                "since TEXT NOT NULL, PRIMARY KEY(kind,key))")
            sql.execute("CREATE INDEX IF NOT EXISTS trigger_at ON trigger(at)")
            sql.execute("CREATE INDEX IF NOT EXISTS trigger_thread_at ON trigger_thread(thread,at)")
            sql.execute("CREATE INDEX IF NOT EXISTS decision_thread ON decision(thread)")
            sql.execute("CREATE INDEX IF NOT EXISTS effect_due ON effect(kind,due,seq)")
            for ((table, columns) in mapOf("thread" to listOf("active", "subscribed"), "ticket" to listOf("open", "active"), "outbox" to listOf("dropped", "pending")))
                for (column in columns) sql.execute("CREATE INDEX IF NOT EXISTS " + table + "_" + column + " ON " + table + "(" + column + ") WHERE " + column + " IS NOT NULL")
            if (version == null) set("schema", 11)
        }
        // Journal changes only follow successful namespace/schema validation.
        connection.withSession { it.query("PRAGMA journal_mode=WAL") }
        } catch (failure: Throwable) {
            try { connection.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }

    override fun <T> atomic(work: () -> T): T = connection.transaction { work() }
    fun afterCommit(action: () -> Unit) = connection.afterCommit(action)
    /** SQL access for the upstream StoreRead/Effects parts, never model-provided SQL. */
    internal fun <T> sql(work: (SqlSession) -> T): T = connection.transaction(work)
    internal fun <T> readSql(work: (SqlSession) -> T): T = connection.withSession(work)
    internal fun values(query: String, vararg parameters: Any?): List<JSONObject> =
        connection.withSession { db -> db.query(query, *parameters).map { JSONObject(it.text(0)) } }
    fun get(key: String): Any? = connection.withSession { db -> db.query("SELECT value FROM kv WHERE key=?", key).firstOrNull()?.let { JSONTokener(it.text(0)).nextValue() } }
    fun ticketDeliverables(ticketId: String): List<String> =
        (get("ticket-deliverables:$ticketId") as? org.json.JSONArray)?.let { array ->
            (0 until array.length()).mapNotNull { array.opt(it) as? String }
        }.orEmpty()
    fun saveTicketDeliverables(ticketId: String, kinds: List<String>) = set("ticket-deliverables:$ticketId", kinds)
    /** Who does a ticket: fixed when first decided and changed only when the person hands it over. */
    fun ticketExecutor(ticketId: String): RoleModel? = (get("ticket-executor:$ticketId") as? JSONObject)?.let {
        RoleModel(it.getString("provider"), it.getString("model"), it.optString("reasoningEffort").ifEmpty { null })
    }
    fun saveTicketExecutor(ticketId: String, executor: RoleModel) = set("ticket-executor:$ticketId", executor.toValue())
    fun set(key: String, value: Any?) = sql { db -> db.execute(
        "INSERT INTO kv(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value",
        key, jsonText(value)) }
    fun delete(key: String) = sql { db -> db.execute("DELETE FROM kv WHERE key=?", key) }
    private val settingsRecords = StoreSettings(this)
    fun settings(): SuperAgentSettings = settingsRecords.current()
    fun blockRevision(block: String): Long = settingsRecords.blockRevision(block)
    fun saveSettings(value: SuperAgentSettings, record: SettingsSaveRecord = SettingsSaveRecord()): SuperAgentSettings =
        settingsRecords.save(value,record)
    fun settingsHistory(limit: Int = 20): List<SettingsVersion> = settingsRecords.history(limit)
    fun keys(prefix: String): List<String> = connection.withSession { db -> db.query("SELECT key FROM kv WHERE key LIKE ? ESCAPE '\\'",
        prefix.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%").map { it.text(0) } }
    override fun close() = connection.close()

    override val triggers = object : TriggerRepository {
        override fun get(id: String) = values("SELECT value FROM trigger WHERE id=?", id).firstOrNull()?.let(Trigger::fromJson)
        override fun save(trigger: Trigger) = sql { db ->
            db.execute("INSERT INTO trigger(id,value,at) VALUES(?,?,?) ON CONFLICT(id) DO UPDATE SET value=excluded.value,at=excluded.at",
                trigger.id, jsonText(trigger), trigger.at)
            db.execute("DELETE FROM trigger_thread WHERE id=?", trigger.id)
            for (ref in trigger.threads) db.execute("INSERT OR IGNORE INTO trigger_thread(thread,id,at,human) VALUES(?,?,?,?)",
                threadKey(ref), trigger.id, trigger.at, trigger.human)
        }
        override fun disposition(id: String) = values("SELECT value FROM disposition WHERE id=?", id).firstOrNull()?.let(TriggerDisposition::fromJson)
        override fun saveDisposition(id: String, value: TriggerDisposition) = sql { db ->
            db.execute("INSERT INTO disposition(id,value) VALUES(?,?) ON CONFLICT(id) DO UPDATE SET value=excluded.value", id, jsonText(value))
        }
    }
    override val threads = object : ThreadRepository {
        override fun get(key: String) = values("SELECT value FROM thread WHERE key=?", key).firstOrNull()?.let(AgentThread::fromJson)
        override fun save(thread: AgentThread) = sql { db ->
            db.execute("INSERT INTO thread(key,value) VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", thread.key, jsonText(thread))
        }
        override fun list() = values("SELECT value FROM thread ORDER BY rowid").map(AgentThread::fromJson)
        override fun active() = values("SELECT value FROM thread WHERE active=1 ORDER BY rowid").map(AgentThread::fromJson)
    }
    override val tickets = object : TicketRepository {
        override fun get(id: String) = values("SELECT value FROM ticket WHERE id=?", id).firstOrNull()?.let(Ticket::fromJson)
        override fun save(ticket: Ticket) = sql { db ->
            db.execute("INSERT INTO ticket(id,value) VALUES(?,?) ON CONFLICT(id) DO UPDATE SET value=excluded.value", ticket.id, jsonText(ticket))
        }
        override fun list() = values("SELECT value FROM ticket ORDER BY rowid DESC").map(Ticket::fromJson)
        override fun open() = values("SELECT value FROM ticket WHERE open=1 ORDER BY rowid DESC").map(Ticket::fromJson)
        override fun active() = values("SELECT value FROM ticket WHERE active=1 ORDER BY rowid DESC").map(Ticket::fromJson)
    }
    override val decisions = object : DecisionRepository {
        override fun get(id: String) = values("SELECT value FROM decision WHERE id=?", id).firstOrNull()?.let(Decision::fromJson)
        override fun save(decision: Decision) = sql { db ->
            db.execute("INSERT INTO decision(id,thread,value) VALUES(?,?,?) ON CONFLICT(id) DO UPDATE SET value=excluded.value,thread=excluded.thread",
                decision.id, decision.threadKey, jsonText(decision))
        }
        override fun byThread(key: String) = values("SELECT value FROM decision WHERE thread=? ORDER BY rowid", key).map(Decision::fromJson)
    }

    val read = StoreRead(this)
    val receipts = Receipts()
    inner class Receipts internal constructor() {
        fun get(id: String) = values("SELECT value FROM outbox WHERE id=?", id).firstOrNull()?.let(Receipt::fromJson)
        fun waiting() = values("SELECT value FROM outbox WHERE json_extract(value,'$.status')='pending' ORDER BY rowid").map(Receipt::fromJson)
        fun behind(id: String, failures: Int): Boolean = connection.withSession { db -> db.query(
            "SELECT 1 FROM outbox earlier JOIN outbox message ON message.id=? " +
                "LEFT JOIN effect ON effect.kind='reply' AND effect.key=earlier.id " +
                "WHERE earlier.pending=message.pending AND earlier.rowid < message.rowid AND IFNULL(effect.attempts,0) < ? LIMIT 1",
            id, failures).isNotEmpty() }
        fun add(message: OutboundMessage): Boolean = sql { db ->
            db.execute("INSERT OR IGNORE INTO outbox(id,value) VALUES(?,?)", message.id, jsonText(Receipt(message, "pending")))
            db.query("SELECT changes()").single().long(0) > 0
        }
        fun settle(message: OutboundMessage, outcome: String, at: String = instantTime(Instant.now())) = sql { db ->
            val status = if (outcome == "sent") "sent" else "dropped"
            val dropped = if (outcome == "sent") null else DroppedAt(at, outcome)
            val patch = JSONObject().put("status", status).also { if (dropped != null)
                it.put("dropped", JSONObject().put("at", dropped.at).put("reason", dropped.reason)) }
            db.execute("UPDATE outbox SET value=json_patch(value,?) WHERE id=? AND json_extract(value,'$.status')='pending'",
                jsonText(patch), message.id)
            if (db.query("SELECT changes()").single().long(0) == 0L)
                db.execute("INSERT OR IGNORE INTO outbox(id,value) VALUES(?,?)", message.id, jsonText(Receipt(message, status, dropped)))
        }
        fun withdraw(id: String): Boolean = sql { db ->
            db.execute("DELETE FROM outbox WHERE id=? AND json_extract(value,'$.status')='pending'", id)
            db.query("SELECT changes()").single().long(0) > 0
        }
    }
}
