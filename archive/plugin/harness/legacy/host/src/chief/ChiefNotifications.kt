package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

data class ChiefNotificationTarget(
    val source: String,
    val turn: String,
    val originMessageId: String,
    val originAt: Long
) {
    init {
        require(source == DESKTOP || source.startsWith("phone/"))
        require(turn.length in 1..128 && originMessageId.length in 1..128 && originAt > 0)
    }

    companion object {
        const val DESKTOP = "desktop"
    }
}

/** A durable notification references one immutable Chief report and one conversation origin. */
internal object ChiefNotifications {
    private const val PAGE_SIZE = 8
    private const val IN_SCOPE = """EXISTS (SELECT 1 FROM json_each(?) binding
        WHERE json_extract(binding.value,'$.project')=n.project AND json_extract(binding.value,'$.root')=n.root)"""

    fun initialize(sql: LedgerSql) {
        sql.execute("""CREATE TABLE IF NOT EXISTS chief_notification_subscription(
            id TEXT PRIMARY KEY, ticket TEXT NOT NULL REFERENCES ticket(id), source TEXT NOT NULL, turn TEXT NOT NULL,
            origin_message_id TEXT NOT NULL, origin_at INTEGER NOT NULL, UNIQUE(ticket,source,origin_message_id))""")
        sql.execute("""CREATE TABLE IF NOT EXISTS chief_notification(
            seq INTEGER PRIMARY KEY, id TEXT UNIQUE NOT NULL, ticket TEXT NOT NULL REFERENCES ticket(id),
            project TEXT NOT NULL, root TEXT NOT NULL, revision TEXT NOT NULL, kind TEXT NOT NULL,
            summary TEXT NOT NULL, question TEXT NOT NULL, card_links TEXT,
            UNIQUE(ticket,revision))""")
        sql.execute("CREATE INDEX IF NOT EXISTS chief_notification_ticket ON chief_notification(ticket,seq)")
        sql.execute("CREATE INDEX IF NOT EXISTS chief_notification_subscription_source ON chief_notification_subscription(source)")
        sql.execute("""CREATE TABLE IF NOT EXISTS chief_notification_delivery(
            id TEXT PRIMARY KEY, subscription TEXT NOT NULL REFERENCES chief_notification_subscription(id),
            event TEXT NOT NULL REFERENCES chief_notification(id), acknowledged INTEGER NOT NULL DEFAULT 0,
            UNIQUE(subscription,event))""")
        sql.execute("""CREATE TABLE IF NOT EXISTS chief_notification_seen(
            delivery TEXT NOT NULL REFERENCES chief_notification_delivery(id), recipient TEXT NOT NULL,
            PRIMARY KEY(delivery,recipient))""")
    }

    private fun digest(vararg values: String) = MessageDigest.getInstance("SHA-256").digest(
        JSONArray(values.toList()).toString().toByteArray(Charsets.UTF_8)
    ).joinToString("") { "%02x".format(it) }

    private fun subscriptionId(ticket: String, source: String, message: String) = digest(ticket, source, message)

    fun subscribe(sql: LedgerSql, ticket: JSONObject, target: ChiefNotificationTarget): Boolean {
        val id = ticket.getString("id")
        val subscription = subscriptionId(id, target.source, target.originMessageId)
        sql.execute("INSERT OR IGNORE INTO chief_notification_subscription VALUES(?,?,?,?,?,?)",
            subscription, id, target.source, target.turn, target.originMessageId, target.originAt.toString())
        if (!changed(sql)) return false
        val state = ticket.getString("status")
        val row = sql.rows("""SELECT revision,summary,card_references FROM chief_report
            WHERE ticket=? AND status=? ORDER BY seq DESC LIMIT 1""", id, state).singleOrNull() ?: return false
        return deliver(sql, subscription, event(sql, ticket, PublishedChiefReport(row[0], row[1],JSONArray(row[2]))))
    }

    fun isBound(sql: LedgerSql, id: String, target: ChiefNotificationTarget) = sql.rows(
        "SELECT 1 FROM chief_notification_subscription WHERE id=?",
        subscriptionId(id, target.source, target.originMessageId)
    ).isNotEmpty()

    private fun changed(sql: LedgerSql) = sql.rows("SELECT changes()").single()[0] == "1"

    private fun deliver(sql: LedgerSql, subscription: String, event: String): Boolean {
        sql.execute("INSERT OR IGNORE INTO chief_notification_delivery(id,subscription,event) VALUES(?,?,?)",
            digest(subscription, event), subscription, event)
        return changed(sql)
    }

    fun publish(sql: LedgerSql, ticket: JSONObject, report: PublishedChiefReport): Boolean {
        val subscriptions = sql.rows("SELECT id FROM chief_notification_subscription WHERE ticket=?", ticket.getString("id"))
        if (subscriptions.isEmpty()) return false
        val event = event(sql, ticket, report)
        var created = false
        for (subscription in subscriptions) {
            if (deliver(sql, subscription[0], event)) created = true
        }
        return created
    }

    private fun event(sql: LedgerSql, ticket: JSONObject, report: PublishedChiefReport): String {
        val state = ticket.getString("status")
        val question = ChiefOutcome.userQuestion(ticket)
        val kind = when {
            state == "cancelled" -> "cancelled"
            question.isNotBlank() -> "input"
            state == "paused" -> "paused"
            else -> "delivery"
        }
        val rawSummary = when (state) {
            "paused" -> ChiefOutcome.blocked(ticket).reason
            "cancelled" -> ticket.optJSONObject("cancellation")?.let { cancellation ->
                when {
                    !cancellation.optBoolean("stopped") -> "已请求停止，尚未确认停止完成。"
                    !cancellation.optBoolean("effectKnown") -> "执行已停止，已有操作的结果仍待核对。"
                    else -> "这项工作已停止。"
                }
            } ?: "已请求停止，尚未确认停止完成。"
            else -> report.summary
        }
        val cards = if (state=="cancelled") emptyList() else CardDeliveries.list(ticket).objects() + report.cardReferences.objects()
        val links = cards.filter { it.optString("href").startsWith("#card=") }.associateBy { it.getString("href") }
        val deliverySummary = com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown.retainTargets(rawSummary,links::containsKey)
        val linked = com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown.targets(deliverySummary)
        val summary = buildString {
            append(deliverySummary)
            for (card in cards.distinctBy { it.optString("href").ifEmpty { it.getString("id") } }) {
                if (card.optString("href") !in linked) append("\n\n").append(CardDeliveries.markdownLink(card))
            }
        }
        val id = ticket.getString("id")
        val event = digest(id, report.revision)
        val cardLinks = JSONArray(links.values.map { JSONObject().put("href",it.getString("href")).put("title",it.getString("title")) })
        sql.execute("""INSERT OR IGNORE INTO chief_notification(id,ticket,project,root,revision,kind,summary,question,card_links)
            VALUES(?,?,?,?,?,?,?,?,?)""", event, id, ticket.getString("project"), ticket.getString("root"), report.revision,
            kind, summary, question, cardLinks.toString())
        return event
    }

    fun pending(sql: LedgerSql, source: String, bindings: JSONArray, counterpart: String? = null): JSONArray {
        val rows = sql.rows("""SELECT d.id,x.turn,n.project,n.ticket,n.revision,n.kind,n.summary,n.question,
            x.origin_message_id,x.origin_at,coalesce(n.card_links,''),x.source,x.id
            FROM chief_notification_delivery d JOIN chief_notification_subscription x ON x.id=d.subscription
            JOIN chief_notification n ON n.id=d.event
            JOIN ticket t ON t.id=n.ticket
            WHERE ((x.source=? AND d.acknowledged=0) OR
                (x.source=? AND (x.source!='desktop' OR d.acknowledged=1) AND NOT EXISTS
                 (SELECT 1 FROM chief_notification_seen s WHERE s.delivery=d.id AND s.recipient=?)
                 AND NOT EXISTS (SELECT 1 FROM chief_notification_subscription own WHERE own.source=?
                    AND own.ticket=x.ticket AND own.origin_message_id=x.origin_message_id AND own.origin_at=x.origin_at)))
            AND t.status IN ('done','paused','cancelled') AND $IN_SCOPE
            AND NOT EXISTS (SELECT 1 FROM chief_notification_delivery later
                JOIN chief_notification newer ON newer.id=later.event
                WHERE later.subscription=d.subscription AND newer.seq>n.seq)
            ORDER BY n.seq,d.rowid LIMIT $PAGE_SIZE""", source, counterpart.orEmpty(), source, source, bindings.toString())
        return JSONArray(rows.map { row ->
            JSONObject().put("id", row[0]).put("turn", row[1]).put("project", row[2])
                .put("ticket", row[3]).put("revision", row[4]).put("kind", row[5]).put("summary", row[6])
                .put("reportHref", ChiefReports.href(row[2],row[3],row[4]))
                .put("targetSource",row[11]).put("recipientSource",source).put("subscriptionId",row[12])
                .put("originMessageId", row[8]).put("originAt", row[9].toLong()).apply {
                    if (row[11] != source) put("mirrored", true)
                    if (row[7].isNotBlank()) put("question", row[7])
                    if (row[10].isNotEmpty()) put("cardLinks",JSONArray(row[10]))
                }
        })
    }

    fun acknowledge(sql: LedgerSql, source: String, id: String, bindings: JSONArray, counterpart: String? = null): Boolean {
        val match = sql.rows("""SELECT d.acknowledged,x.source FROM chief_notification_delivery d
            JOIN chief_notification_subscription x ON x.id=d.subscription
            JOIN chief_notification n ON n.id=d.event WHERE d.id=? AND x.source IN (?,?) AND $IN_SCOPE""",
            id, source, counterpart.orEmpty(), bindings.toString()).singleOrNull() ?: return false
        if (match[1] != source) sql.execute("INSERT OR IGNORE INTO chief_notification_seen VALUES(?,?)", id, source)
        else if (match[0] == "0") sql.execute("UPDATE chief_notification_delivery SET acknowledged=1 WHERE id=?", id)
        return true
    }
}
