package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceTicketProtocol
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray
import org.json.JSONObject

/** A desktop review belongs to one immutable, whole-order delivery in the currently bound workspace. */
internal object OrderReviews {
    enum class Decision(val wire: String) {
        ACCEPT("accepted"), RETURN("returned");

        companion object {
            fun parse(value: String) = entries.firstOrNull { it.wire == value }
                ?: throw IllegalArgumentException("未知审核结论")
        }
    }

    fun initialize(sql: LedgerSql) {
        sql.execute("CREATE TABLE IF NOT EXISTS order_review(ticket TEXT NOT NULL,revision TEXT NOT NULL," +
            "decision TEXT NOT NULL CHECK(decision IN ('accepted','returned')),note TEXT NOT NULL,at INTEGER NOT NULL," +
            "PRIMARY KEY(ticket,revision),FOREIGN KEY(ticket,revision) REFERENCES chief_report(ticket,revision))")
        sql.execute("CREATE TABLE IF NOT EXISTS order_review_answer(version TEXT PRIMARY KEY, ticket TEXT NOT NULL, revision TEXT NOT NULL, answer TEXT NOT NULL, shown_question TEXT NOT NULL, source_question TEXT NOT NULL, FOREIGN KEY(ticket,revision) REFERENCES order_review(ticket,revision))")
    }

    data class Answer(val version: String, val value: String, val shown: String, val original: String)

    fun latest(sql: LedgerSql, project: String, root: String, order: String, title: String): JSONObject? {
        val row = sql.rows("SELECT r.ticket,r.revision,r.summary,coalesce(v.decision,''),coalesce(v.note,''),coalesce(v.at,0) FROM chief_report r " +
            "JOIN ticket t ON t.id=r.ticket LEFT JOIN order_review v ON v.ticket=r.ticket AND v.revision=r.revision " +
            "WHERE r.project=? AND r.root=? AND r.status='done' AND t.status='done' " +
            "AND json_extract(t.body,'$.orderId')=? AND json_extract(t.body,'$.goal')=? ORDER BY r.seq DESC LIMIT 1",
            project,root,order,title).singleOrNull() ?: return null
        return JSONObject().put("ticket",row[0]).put("revision",row[1]).put("summary",row[2]).apply {
            if (row[3].isNotEmpty()) put("review",JSONObject().put("decision",row[3]).put("note",row[4]).put("at",row[5].toLong()))
        }
    }

    /** A complete continuation can cover a failed planning or text synthesis attempt when the
     * records prove it left no outstanding work or effects. Keep the original report and history. */
    fun superseded(sql: LedgerSql, project: String, root: String, order: String, verifyDelivery: (JSONObject, Boolean) -> Boolean): Map<String,String> {
        if (order.isEmpty()) return emptyMap()
        val scope = "project=? AND json_extract(body,'$.root')=? AND json_extract(body,'$.orderId')=?"
        val candidates = sql.rows("SELECT id,body FROM ticket WHERE $scope AND status='paused' AND " +
            "json_extract(body,'$.failureKind')='network_retries_exhausted' AND (" +
            "(json_array_length(body,'$.nodes')=0 AND NOT EXISTS (SELECT 1 FROM workspace_call c WHERE c.ticket=ticket.id) " +
            "AND NOT EXISTS (SELECT 1 FROM ticket_event e WHERE e.ticket=ticket.id AND json_array_length(e.snapshot,'$.nodes')>0)) " +
            "OR (json_array_length(body,'$.nodes')>0 AND json_extract(body,'$.failedPhase')=?))",
            project,root,order,FINAL_SYNTHESIS_PHASE).associate { it[0] to JSONObject(it[1]) }.toMutableMap()
        if (candidates.isEmpty()) return emptyMap()
        candidates.values.removeAll { old ->
            old.optString("protocol") != WorkspaceTicketProtocol.VERSION || old.has("artifactDir") || hasBusinessArtifacts(old) ||
                if (old.getJSONArray("nodes").length() == 0)
                    (old.optJSONObject("deliveryProgress")?.optJSONArray("fulfilled")?.length() ?: 0) > 0
                else !verifyDelivery(old, true)
        }
        if (candidates.isEmpty()) return emptyMap()
        val lastEvent = sql.rows("SELECT t.id,max(e.seq) FROM ticket t JOIN ticket_event e ON e.ticket=t.id " +
            "WHERE t.project=? AND json_extract(t.body,'$.root')=? AND json_extract(t.body,'$.orderId')=? GROUP BY t.id",
            project,root,order).associate { it[0] to it[1].toLong() }
        val covered = mutableMapOf<String,String>()
        val deliveries = sql.rows("SELECT t.body,r.revision,r.markdown FROM ticket t JOIN chief_report r ON " +
            "r.ticket=t.id AND r.project=t.project AND r.root=json_extract(t.body,'$.root') AND r.status='done' " +
            "WHERE t.project=? AND r.root=? AND json_extract(t.body,'$.orderId')=? AND t.status='done' " +
            "AND json_extract(t.body,'$.goal')=json_extract(t.body,'$.workOrder.title') AND r.title=json_extract(t.body,'$.goal') " +
            "AND json_extract(t.body,'$.parentTicket') IN (SELECT value FROM json_each(?)) " +
            "AND NOT EXISTS (SELECT 1 FROM chief_report newer WHERE newer.ticket=t.id AND newer.seq>r.seq) " +
            "ORDER BY r.seq DESC",project,root,order,JSONArray(candidates.keys.toList()).toString())
        for ((raw, revision, markdown) in deliveries) {
            val done = JSONObject(raw)
            if (done.optString("parentTicket") !in candidates || !verifyDelivery(done, false) ||
                StaffDeliveries.digest(markdown.toByteArray(Charsets.UTF_8)) != revision) continue
            val textSuccessor by lazy { !hasBusinessArtifacts(done) && verifyDelivery(done, true) }
            var child = done
            while (true) {
                val parent = candidates[child.optString("parentTicket")] ?: break
                val id = parent.getString("id")
                val older = lastEvent[id] ?: break
                val newer = lastEvent[child.getString("id")] ?: break
                if (id in covered || older >= newer || !sameOrderInputs(parent,child)) break
                if (parent.getJSONArray("nodes").length() > 0 && !textSuccessor) break
                covered[id] = done.getString("id")
                child = parent
            }
        }
        return covered
    }

    const val FINAL_SYNTHESIS_PHASE = "主管汇总"

    fun hasBusinessArtifacts(ticket: JSONObject) =
        listOf("toolCall","card","papers","pdfSha256","proposalBatch","proposals").any(ticket::has) ||
            (ticket.optJSONObject("deliveredCards")?.length() ?: 0) > 0

    private fun sameOrderInputs(parent: JSONObject, child: JSONObject): Boolean {
        val before = parent.optJSONObject("workOrder") ?: return false
        val after = child.optJSONObject("workOrder") ?: return false
        if (parent.getString("goal") != child.getString("goal") || before.optString("title") != parent.getString("goal") ||
            listOf("title","deliverable","acceptance").any { before.optString(it) != after.optString(it) } ||
            parent.optBoolean("usePersonalCards") != child.optBoolean("usePersonalCards")) return false
        fun retains(previous: JSONObject, next: JSONObject, key: String): Boolean {
            val retained = next.optJSONArray(key)?.objects().orEmpty()
            return previous.optJSONArray(key)?.objects().orEmpty().all { original -> retained.any(original::similar) }
        }
        return listOf("sources","materials","orderMembers").all { retains(parent,child,it) } && retains(before,after,"evidence")
    }

    fun busy(sql: LedgerSql, project: String, root: String, order: String, verifyDelivery: (JSONObject, Boolean) -> Boolean): Boolean {
        val active = sql.rows("SELECT id,status FROM ticket WHERE project=? AND json_extract(body,'$.root')=? AND json_extract(body,'$.orderId')=? " +
            "AND status IN ('queued','running','paused')",project,root,order)
        if (active.isEmpty()) return false
        if (active.any { it[1] != "paused" }) return true
        val covered = superseded(sql,project,root,order,verifyDelivery)
        return active.any { it[0] !in covered }
    }

    /** Keep selected sources and authority. The successor has its own execution history under the same original order. */
    fun revisionInput(previous: JSONObject, note: String, at: Long): JSONObject {
        val next = JSONObject()
        for (name in listOf("project","root","goal","topic","sources","materials","handoff","orderId","orderMembers",
            "orderRevision","inputRevision","workOrder","parentTicket","usePersonalCards")) {
            if (previous.has(name)) next.put(name,previous.get(name))
        }
        if (previous.optString("protocol") == WorkspaceTicketProtocol.VERSION) {
            for (name in listOf("skill","arxivId","toolCall")) if (previous.has(name)) next.put(name, previous.get(name))
        }
        val order = next.getJSONObject("workOrder")
        addFeedback(order,previous.getString("id"),note,at)
        next.put("revisionNote",note)
        return next
    }

    fun addFeedback(order: JSONObject, ticket: String, note: String, at: Long) {
        val evidence = order.optJSONArray("evidence") ?: JSONArray().also { order.put("evidence",it) }
        evidence.put(JSONObject().put("source","feedback").put("at",at).put("note",note)
            .put("target","chief/$ticket"))
    }
}
