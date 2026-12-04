package com.mindtravel.reduction.app.desktophost.host.activity

import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * The desktop panel's window on agent work started by host tools. It is a desktop concern:
 * a harness never writes here, and the panel shows nothing when no tool is running.
 */
object AgentActivity {
    private val rows = LinkedHashMap<Long, JSONObject>()
    private val sequence = AtomicLong()
    @Volatile var onChange: () -> Unit = {}

    fun begin(kind: String, title: String, write: Boolean): Long {
        val id = sequence.incrementAndGet()
        val firstLine = title.lineSequence().firstOrNull().orEmpty().ifBlank { kind }
        val now = System.currentTimeMillis()
        synchronized(rows) {
            rows[id] = JSONObject().put("number", "T$id").put("label", firstLine.take(60))
                .put("kind", kind).put("title", firstLine.take(100)).put("write", write)
                .put("startedAt", now).put("updatedAt", now).put("endedAt", 0)
                .put("finished", false).put("bound", false).put("status", "进行中")
                .put("folder", "").put("attemptCount", 1).put("recoveryBlock", "")
                .put("dispatchError", "").put("result", "").put("evidence", "")
                .put("reviewer", 0).put("reviewVerdict", "").put("reviewEvidence", JSONArray())
        }
        onChange()
        return id
    }

    fun progress(id: Long, version: String, step: String) {
        synchronized(rows) {
            val row = rows[id] ?: return
            if (row.optString("version") == version && row.optString("step") == step) return
            rows[id] = JSONObject(row.toString()).put("version", version).put("step", step)
                .put("updatedAt", System.currentTimeMillis())
        }
        onChange()
    }

    fun end(id: Long) {
        synchronized(rows) { rows.remove(id) }
        onChange()
    }

    fun json(limit: Int): String {
        val live = synchronized(rows) { rows.values.toList() }
        val shown = if (limit == Int.MAX_VALUE) live else live.take(limit)
        val runs = JSONArray()
        val counts = LinkedHashMap<String, Int>()
        for (row in shown) {
            runs.put(JSONObject(row.toString()))
            val kind = row.getString("kind")
            counts[kind] = (counts[kind] ?: 0) + 1
        }
        val kinds = JSONArray()
        for ((kind, count) in counts) kinds.put(JSONObject().put("kind", kind).put("count", count))
        return JSONObject().put("total", live.size).put("kinds", kinds).put("runs", runs)
            .put("workflows", JSONArray()).put("backlog", emptyBacklog()).toString()
    }

    /** The panel's backlog contract: every state present, none of them holding work. */
    private fun emptyBacklog(): JSONObject {
        val open = listOf("待执行", "执行中", "受阻", "待返工", "待验收")
        val counts = JSONObject()
        val members = JSONObject()
        for (state in open + listOf("已验收", "已取消")) counts.put(state, 0)
        for (state in open) members.put(state, JSONArray())
        return JSONObject().put("counts", counts).put("open", members).put("attempts", 0)
            .put("unclassifiedLegacyParents", JSONArray())
    }

    /** Full bodies are read only when a disclosure is opened. */
    fun detail(target: ActivityTarget): String {
        if (target is ActivityTarget.Node) return "{}"
        val row = synchronized(rows) {
            val number = when (target) {
                is ActivityTarget.Task -> "T${target.number}"
                is ActivityTarget.Attempt -> "T${target.number}"
                is ActivityTarget.Node -> return "{}"
            }
            rows.values.firstOrNull { it.getString("number") == number }
        } ?: return "{}"
        return JSONObject().put("result", row.optString("result"))
            .put("dispatchError", row.optString("dispatchError"))
            .put("evidence", row.optString("evidence"))
            .put("task", row.optString("title")).toString()
    }
}
