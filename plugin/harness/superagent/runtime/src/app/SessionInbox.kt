/*
 * Native session persistence adapter for pinned SuperAgent app/delivery.ts.
 * Domain state stays in Store; this database replaces the DSH session inbox/history.
 */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app

import com.mindtravel.reduction.runtime.api.storage.SqliteDatabase
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.core.jsonText
import com.mindtravel.reduction.plugin.harness.superagent.core.wellFormedJson
import org.json.JSONObject

enum class SessionBox { nextTurn, nextStep, history }
enum class SessionRole { orchestrator, worker }
data class SessionInfo(val id: String, val directory: String, val title: String, val role: SessionRole)

/** Encoded immutable snapshot: callers cannot mutate a stored message through a JSONObject. */
class SessionMessage(val id: String, message: JSONObject, source: JSONObject) {
    private val encodedMessage = jsonText(message)
    private val encodedSource = jsonText(source)
    fun message() = JSONObject(encodedMessage)
    fun source() = JSONObject(encodedSource)
    /** Same legacy source recognition as the upstream deliveryId(). */
    fun deliveryId(): String? {
        val source = source()
        return when {
            source.optString("kind") == "dsh-superagent" -> id
            source.optString("kind") == "plugin" && source.optString("plugin") == "dsh-superagent" -> id
            source.optString("kind") == "user" && source.opt("rpcId") is String ->
                "dsh-superagent:" + source.getString("rpcId")
            else -> null
        }
    }
    internal fun encoded() = jsonText(JSONObject().put("id", id).put("message", message()).put("source", source()))
    companion object {
        internal fun decode(value: String) = JSONObject(value).let {
            SessionMessage(it.getString("id"), it.getJSONObject("message"), it.getJSONObject("source"))
        }
    }
}

/**
 * Synchronous durable commits replace DSH's event journal + flush. Acknowledgement
 * never precedes COMMIT. Separate namespace: do not pass the Engine or personal DB.
 */
class SessionInbox(private val database: SqliteDatabase) : AutoCloseable {
    init {
        try {
            database.transaction { sql ->
                val tables = sql.query("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").map { it.text(0) }
                require(tables.isEmpty() || "superagent_session_schema" in tables) { "The target is not a SuperAgent session database" }
                if (tables.isNotEmpty()) {
                    require(sql.query("SELECT version FROM superagent_session_schema").map { it.long(0) } == listOf(1L)) {
                        "Unsupported SuperAgent session schema"
                    }
                } else {
                    sql.execute("CREATE TABLE superagent_session_schema (version INTEGER NOT NULL)")
                    sql.execute("INSERT INTO superagent_session_schema VALUES(1)")
                }
                sql.execute("CREATE TABLE IF NOT EXISTS agent_session (id TEXT PRIMARY KEY, directory TEXT NOT NULL, title TEXT NOT NULL, role TEXT NOT NULL)")
                sql.execute("CREATE TABLE IF NOT EXISTS session_message (seq INTEGER PRIMARY KEY AUTOINCREMENT, session TEXT NOT NULL, id TEXT NOT NULL, " +
                    "delivery_id TEXT, box TEXT NOT NULL, history_order INTEGER, value TEXT NOT NULL, UNIQUE(session,delivery_id))")
                sql.execute("CREATE INDEX IF NOT EXISTS session_message_box ON session_message(session,box,seq)")
                sql.execute("CREATE INDEX IF NOT EXISTS session_message_delivery ON session_message(session,delivery_id)")
                sql.execute("CREATE INDEX IF NOT EXISTS session_message_history ON session_message(session,history_order)")
                sql.execute("CREATE TABLE IF NOT EXISTS session_event (session TEXT NOT NULL,event_key TEXT NOT NULL,message_seq INTEGER NOT NULL,PRIMARY KEY(session,event_key))")
                sql.execute("CREATE TABLE IF NOT EXISTS session_state (session TEXT NOT NULL,name TEXT NOT NULL,value TEXT NOT NULL,PRIMARY KEY(session,name))")
            }
            database.withSession { it.query("PRAGMA journal_mode=WAL") }
        } catch (failure: Throwable) {
            try { database.close() } catch (closing: Throwable) { failure.addSuppressed(closing) }
            throw failure
        }
    }
    fun ensure(info: SessionInfo): SessionInfo = database.transaction { sql ->
        require(info.id.isNotBlank() && info.directory.isNotBlank()) { "Session identity and directory are required" }
        val previous = session(info.id)
        if (previous != null) {
            require(previous.role == info.role) { "会话角色与保存的记录不一致。" }
            require(previous.directory == info.directory) { "会话的工作目录已变更，请在原工作区中打开任务。" }
            sql.execute("UPDATE agent_session SET title=? WHERE id=?", info.title, info.id)
        } else sql.execute("INSERT INTO agent_session(id,directory,title,role) VALUES(?,?,?,?)",
            info.id, info.directory, info.title, info.role.name)
        info
    }
    fun session(id: String): SessionInfo? = database.withSession { sql ->
        sql.query("SELECT directory,title,role FROM agent_session WHERE id=?", id).singleOrNull()?.let {
            SessionInfo(id, it.text(0), it.text(1), SessionRole.valueOf(it.text(2)))
        }
    }
    fun messages(sessionId: String, box: SessionBox): List<SessionMessage> = database.withSession { sql ->
        val order = if (box == SessionBox.history) "history_order" else "seq"
        sql.query("SELECT value FROM session_message WHERE session=? AND box=? ORDER BY $order", sessionId, box.name)
            .map { SessionMessage.decode(it.text(0)) }
    }
    /** Append-only history rows after [afterOrder], each with the order used to keep snapshots aligned. */
    internal fun historyAfter(sessionId: String, afterOrder: Long): List<Pair<Long, SessionMessage>> = database.withSession { sql ->
        sql.query("SELECT history_order,value FROM session_message WHERE session=? AND box='history' AND history_order>? ORDER BY history_order", sessionId, afterOrder)
            .map { it.long(0) to SessionMessage.decode(it.text(1)) }
    }
    fun holds(sessionId: String, deliveryId: String): Boolean = database.withSession {
        it.query("SELECT 1 FROM session_message WHERE session=? AND delivery_id=? LIMIT 1", sessionId, deliveryId).isNotEmpty()
    }
    internal fun pendingDeliveries(sessionId: String): Map<String,SessionBox> = database.withSession { sql ->
        sql.query("SELECT delivery_id,box FROM session_message WHERE session=? AND box<>'history' AND delivery_id IS NOT NULL ORDER BY seq",sessionId)
            .associate { it.text(0) to SessionBox.valueOf(it.text(1)) }
    }
    /** Called by delivery or by the model adapter, never by a model tool with SQL access. */
    fun append(sessionId: String, message: SessionMessage, box: SessionBox): Boolean = database.transaction { sql ->
        require(session(sessionId) != null) { "Session not found: $sessionId" }
        val duplicate = message.deliveryId()?.let { holds(sessionId, it) } == true
        if (duplicate) false else {
            val order = if (box == SessionBox.history)
                sql.query("SELECT COALESCE(MAX(history_order),0)+1 FROM session_message WHERE session=?", sessionId).single().long(0) else null
            sql.execute("INSERT INTO session_message(session,id,delivery_id,box,history_order,value) VALUES(?,?,?,?,?,?)",
                sessionId, message.id, message.deliveryId(), box.name, order, message.encoded())
            true
        }
    }
    /** Move the step's inputs into history before exposing them to the inference request. */
    fun beginStep(sessionId: String, newTurn: Boolean): List<SessionMessage> = beginStepOrdered(sessionId, newTurn).map { it.second }
    internal fun beginStepOrdered(sessionId: String, newTurn: Boolean): List<Pair<Long, SessionMessage>> = database.transaction { sql ->
        require(session(sessionId) != null) { "Session not found: $sessionId" }
        val boxes = if (newTurn) "box IN ('nextTurn','nextStep')" else "box='nextStep'"
        val rows = sql.query("SELECT seq,value FROM session_message WHERE session=? AND $boxes ORDER BY seq", sessionId)
        if (rows.isEmpty()) return@transaction emptyList()
        var order = sql.query("SELECT COALESCE(MAX(history_order),0) FROM session_message WHERE session=?", sessionId).single().long(0)
        val adopted = ArrayList<Pair<Long, SessionMessage>>(rows.size)
        for (row in rows) {
            val next = ++order
            sql.execute("UPDATE session_message SET box='history',history_order=? WHERE seq=?", next, row.long(0))
            adopted += next to SessionMessage.decode(row.text(1))
        }
        adopted
    }
    /** Host event idempotency is distinct from producer delivery IDs and ordinary message IDs. */
    fun appendOnce(sessionId: String, eventKey: String, message: SessionMessage): Boolean = database.transaction { sql ->
        require(eventKey.isNotBlank())
        require(session(sessionId) != null) { "Session not found: $sessionId" }
        if (sql.query("SELECT 1 FROM session_event WHERE session=? AND event_key=?",sessionId,eventKey).isNotEmpty()) false
        else {
            val order=sql.query("SELECT COALESCE(MAX(history_order),0)+1 FROM session_message WHERE session=?",sessionId).single().long(0)
            sql.execute("INSERT INTO session_message(session,id,delivery_id,box,history_order,value) VALUES(?,?,?,'history',?,?)",
                sessionId,message.id,message.deliveryId(),order,message.encoded())
            val seq=sql.query("SELECT last_insert_rowid()").single().long(0)
            sql.execute("INSERT INTO session_event(session,event_key,message_seq) VALUES(?,?,?)",sessionId,eventKey,seq)
            true
        }
    }
    /** Remove only this producer's still-pending message; history remains immutable. */
    fun removePending(sessionId: String, deliveryId: String): Boolean = database.transaction { sql ->
        sql.execute("DELETE FROM session_message WHERE session=? AND delivery_id=? AND box<>'history'",sessionId,deliveryId)
        sql.query("SELECT changes()").single().long(0)>0
    }
    fun clearPending(sessionId: String) = database.transaction { sql ->
        sql.execute("DELETE FROM session_message WHERE session=? AND box<>'history'",sessionId)
    }
    fun <T> atomic(work:()->T):T = database.transaction { work() }
    fun state(sessionId:String,name:String):String? = database.withSession {
        it.query("SELECT value FROM session_state WHERE session=? AND name=?",sessionId,name).singleOrNull()?.text(0)
    }
    /** Host-encoded JSON, including opaque model payloads wrapped as JSON strings. */
    fun saveState(sessionId:String,name:String,value:String?) = database.transaction {
        require(session(sessionId)!=null) { "Session not found: $sessionId" }
        if(value==null)it.execute("DELETE FROM session_state WHERE session=? AND name=?",sessionId,name)
        else it.execute("INSERT INTO session_state(session,name,value) VALUES(?,?,?) ON CONFLICT(session,name) DO UPDATE SET value=excluded.value",sessionId,name,wellFormedJson(value))
    }
    override fun close() = database.close()
}

sealed interface DeliveryMode {
    data object Queue : DeliveryMode
    data object Steer : DeliveryMode
    data class Inject(val summary: String) : DeliveryMode
}

/** An active instance, deliberately separate from its durable session ID. */
class SessionTarget internal constructor(val info: SessionInfo)

/**
 * Mirrors AgentDelivery's history/inbox deduplication and Sessions.prompt's key.
 * A shared monitor replaces the JS event-loop's synchronous authorize/enqueue region.
 * wake only schedules model work; it must not wait for a model or a tool.
 */
class AgentDelivery(private val inbox: SessionInbox, private val wake: (SessionTarget, DeliveryMode) -> Unit) {
    private val active = linkedMapOf<String, SessionTarget>()
    /** Only successful scheduling is remembered; a thrown scheduler call is retried. */
    private val scheduled = mutableMapOf<SessionTarget,MutableSet<String>>()
    @Synchronized fun ensure(info: SessionInfo): SessionTarget {
        val saved = inbox.ensure(info)
        return active.getOrPut(saved.id) { SessionTarget(saved) }
    }
    @Synchronized fun dispose(target: SessionTarget) {
        if (active[target.info.id] === target) active.remove(target.info.id)
        scheduled.remove(target)
    }
    @Synchronized fun current(id: String): SessionTarget? = active[id]
    fun promptedId(requestId: String) = "dsh-superagent:" + key(requestId)
    fun holds(target: SessionTarget, requestId: String) = inbox.holds(target.info.id, promptedId(requestId))
    fun prompt(target: SessionTarget, requestId: String, text: String, mode: DeliveryMode,
               checkActive: () -> Unit = {}, authorize: () -> Unit = {}, accepted: () -> Unit = {}) =
        send(target, key(requestId), text, mode, checkActive, authorize, accepted)

    /** requestId here is already hashed, except for the upstream notice:name:hash form. */
    @Synchronized fun send(target: SessionTarget, requestId: String, text: String, mode: DeliveryMode,
                          checkActive: () -> Unit = {}, authorize: () -> Unit = {}, accepted: () -> Unit = {}) {
        checkActive()
        check(active[target.info.id] === target) { "Delivery target was disposed" }
        authorize()
        val source = JSONObject().put("kind", "dsh-superagent").put("form", if (mode is DeliveryMode.Inject) "notice" else "relay")
        if (mode is DeliveryMode.Inject) source.put("summary", mode.summary)
        val message = SessionMessage("dsh-superagent:$requestId", JSONObject().put("role", "user").put("content", text), source)
        val box = when (mode) { DeliveryMode.Queue -> SessionBox.nextTurn; DeliveryMode.Steer -> SessionBox.nextStep; is DeliveryMode.Inject -> SessionBox.history }
        inbox.append(target.info.id, message, box)
        val pending = inbox.pendingDeliveries(target.info.id)
        val alreadyScheduled = scheduled.getOrPut(target) { mutableSetOf() }
        alreadyScheduled.retainAll(pending.keys)
        if (message.id in pending && message.id !in alreadyScheduled) {
            wake(target,if (pending[message.id] == SessionBox.nextTurn) DeliveryMode.Queue else DeliveryMode.Steer)
            alreadyScheduled.add(message.id)
        }
        accepted()
    }
}
