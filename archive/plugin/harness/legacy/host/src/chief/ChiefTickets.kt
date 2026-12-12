package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.CallDisposition
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketTopics
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceArtifactAccess
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.WorkspaceTicketProtocol
import com.mindtravel.reduction.runtime.workspace.TicketPaperArtifacts

import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.harness.shared.WorkspaceCardExchange

import com.mindtravel.reduction.plugin.harness.shared.QuestionPresentation

import com.mindtravel.reduction.runtime.api.storage.LedgerConnection

import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticRecorder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.security.MessageDigest

/** The request receipt and its ticket are committed together. Node outputs live in the same durable snapshot. */
class ChiefTickets internal constructor(private val directory: File, private val db: LedgerConnection,
                           private val diagnostics: () -> DiagnosticRecorder?,
                           private val topicCatalog: TicketTopics = TicketTopics(),
                           private val artifactAccess: (JSONObject) -> WorkspaceArtifactAccess? = { null }) {
    @Volatile var onNotificationReady: (() -> Unit)? = null
    init {
        db.transaction { sql ->
            val version = sql.rows("PRAGMA user_version").single().single().toInt()
            val tables = sql.rows("SELECT name FROM sqlite_master WHERE type='table' AND name NOT LIKE 'sqlite_%'").map { it.single() }.toSet()
            val populated = tables.isNotEmpty()
            val required = setOf("ticket", "ticket_topic", "ticket_event", "intake", "workspace_call", "workspace_card_alias",
                "chief_report", "chief_report_page", "chief_notification_subscription", "chief_notification", "chief_notification_delivery",
                "chief_notification_seen", "order_review", "order_review_answer")
            require(version != 1 || tables.containsAll(required)) { "工作区账本结构不完整；禁止重建缺失表" }
            require(version == 1 || version == 0 && !populated) { "工作区账本需要离线转换；原账本保持不变" }
            require(sql.rows("SELECT 1 FROM sqlite_master WHERE type='table' AND name='staff_call'").isEmpty()) {
                "工作区含旧 Staff 副作用证据，须离线核验转换"
            }
            sql.execute("CREATE TABLE IF NOT EXISTS ticket(id TEXT PRIMARY KEY, project TEXT NOT NULL, intent TEXT NOT NULL, status TEXT NOT NULL, updated INTEGER NOT NULL, body TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS ticket_topic(target TEXT PRIMARY KEY, topic TEXT NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS ticket_event(seq INTEGER PRIMARY KEY, ticket TEXT NOT NULL REFERENCES ticket(id), at INTEGER NOT NULL, snapshot TEXT NOT NULL)")
            sql.execute("CREATE INDEX IF NOT EXISTS ticket_event_ticket ON ticket_event(ticket,seq)")
            sql.execute("CREATE TABLE IF NOT EXISTS intake(request TEXT PRIMARY KEY, ticket TEXT NOT NULL, intent TEXT NOT NULL)")
            sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS active_intent ON ticket(project,intent) WHERE status IN ('queued','running','paused')")
            sql.execute("CREATE TABLE IF NOT EXISTS workspace_call(id TEXT PRIMARY KEY, operation TEXT NOT NULL, actor TEXT NOT NULL CHECK(actor IN ('chief','staff')), ticket TEXT NOT NULL REFERENCES ticket(id), node TEXT NOT NULL, epoch INTEGER NOT NULL, attempt INTEGER NOT NULL, name TEXT NOT NULL, fingerprint TEXT NOT NULL, slot TEXT NOT NULL, started INTEGER NOT NULL, ended INTEGER, status TEXT NOT NULL, error TEXT, receipts TEXT NOT NULL, reserved INTEGER NOT NULL)")
            sql.execute("CREATE TABLE IF NOT EXISTS workspace_tool_turn(ticket TEXT NOT NULL REFERENCES ticket(id), owner TEXT NOT NULL, epoch INTEGER NOT NULL, attempt INTEGER NOT NULL, actor TEXT NOT NULL, active INTEGER NOT NULL, PRIMARY KEY(ticket,owner))")
            sql.execute("CREATE INDEX IF NOT EXISTS workspace_call_ticket ON workspace_call(ticket,started)")
            sql.execute("CREATE UNIQUE INDEX IF NOT EXISTS workspace_call_reservation ON workspace_call(operation) WHERE reserved=1")
            sql.execute("CREATE TABLE IF NOT EXISTS workspace_card_alias(alias TEXT NOT NULL,operation TEXT NOT NULL,PRIMARY KEY(alias,operation))")
            sql.execute("CREATE INDEX IF NOT EXISTS workspace_card_alias_operation ON workspace_card_alias(operation)")
            ChiefReports.initialize(sql)
            ChiefNotifications.initialize(sql)
            OrderReviews.initialize(sql)
            require(sql.rows("SELECT 1 FROM ticket,json_each(ticket.body,'$.deliveredCards') AS card WHERE json_type(card.value,'$.id') IS NOT 'text' LIMIT 1").isEmpty()) {
                "工作区含旧卡片交付记录，须离线转换"
            }
            require(sql.rows("SELECT 1 FROM ticket WHERE json_type(body,'$.pdfSha256') IS NOT NULL OR " +
                "(json_type(body,'$.arxivId') IS NOT NULL AND json_type(body,'$.card') IS NOT NULL) LIMIT 1").isEmpty()) {
                "工作区含旧论文回执，须先离线核验转换；原始证据未修改"
            }
            sql.scan("SELECT body FROM ticket WHERE json_type(body,'$.papers') IS NOT NULL") { row ->
                TicketPaperArtifacts.list(JSONObject(row.single()))
            }
            val unidentified = sql.rows("SELECT c.ticket,c.node,c.operation,c.fingerprint FROM workspace_call c WHERE c.name='card' AND c.reserved=1 " +
                "AND NOT EXISTS (SELECT 1 FROM workspace_card_alias a WHERE a.operation=c.operation)")
            require(unidentified.none { (ticket,node,operation,fingerprint) ->
                operation == StaffDeliveries.digest(JSONArray(listOf(ticket,node,"card",fingerprint)).toString().toByteArray())
            }) { "工作区有缺少资源身份的旧调用证据，须离线核验转换" }
            require(sql.rows("PRAGMA table_info(chief_report)").any { it[1] == "card_references" } &&
                sql.rows("PRAGMA table_info(chief_notification)").any { it[1] == "card_links" }) { "工作区报告结构需要离线转换" }
            sql.execute("PRAGMA user_version=1")
        }
        drainDiagnostics()
    }
    private fun LedgerSql.get(id: String) = rows("SELECT body FROM ticket WHERE id=?",id).firstOrNull()?.let { JSONObject(it[0]) }
        ?: error("找不到工单")
    private fun JSONObject.withoutDiagnosticInternals() = apply {
        for(key in listOf("_diagnosticPending","_diagnosticSequence","_diagnosticExecutionReturns","_notificationClosures",
            "_notificationMirrorBindings","_notificationMirrorClosures","_taskReuseReceipts")) remove(key)
    }
    private fun diagnosticContext(ticket: JSONObject, component: String, span: String): DiagnosticSpan? =
        diagnostics()?.context(ticket.optString("diagnosticTraceId").ifBlank { ticket.getString("id") }, component,
            JSONObject().put("ticket", ticket.getString("id")).put("project", ticket.getString("project"))
                .put("epoch", ticket.optInt("epoch"))
                .put("originKnown",ticket.optBoolean("diagnosticExternalOrigin") || ticket.has("diagnosticConversationId")).apply {
                    ticket.optString("diagnosticConversationId").takeIf(String::isNotBlank)?.let { put("conversationId", it) }
                    if(ticket.optBoolean("diagnosticExternalOrigin") || ticket.has("diagnosticConversationId"))
                        ticket.optString("diagnosticTraceId").takeIf(String::isNotBlank)?.let { put("originMessageId", it) }
                }, spanId = span)
    private fun LedgerSql.queueDiagnostic(ticket: JSONObject, context: DiagnosticSpan?, type: String,
                                         data: JSONObject, outcome: String, eventId: String) {
        if (context == null) return
        val prepared = context.prepare(type, data, outcome, eventId)
        val pending = ticket.optJSONObject("_diagnosticPending") ?: JSONObject().also { ticket.put("_diagnosticPending", it) }
        val old = pending.optJSONObject(eventId)
        if (old != null && old.getJSONObject("dataRef").getString("sha256") == prepared.getJSONObject("dataRef").getString("sha256")) return
        require(old == null) { "Diagnostic outbox identity conflict" }
        val sequence=ticket.optLong("_diagnosticSequence")+1
        ticket.put("_diagnosticSequence",sequence)
        prepared.put("outboxSequence",sequence)
        pending.put(eventId, prepared)
        execute("UPDATE ticket SET body=? WHERE id=?",ticket.toString(),ticket.getString("id"))
    }
    /** Commit first, then publish. A crash before removal replays the same prepared identity on restart. */
    internal fun drainDiagnostics() {
        val log = diagnostics() ?: return
        try {
            val pending = db.transaction { sql -> sql.rows("SELECT id,body FROM ticket WHERE json_type(body,'$._diagnosticPending')='object'")
                .flatMap { row -> JSONObject(row[1]).getJSONObject("_diagnosticPending").let { events ->
                    events.keys().asSequence().map { key -> Triple(row[0],key,events.getJSONObject(key)) }.toList()
                } }
            }
            for ((ticketId,eventId,prepared) in pending.sortedWith(compareBy({ it.first },{ it.third.optLong("outboxSequence") }))) {
                if (log.publish(prepared) == null) continue
                db.transaction { sql ->
                    val ticket=sql.get(ticketId)
                    val events=ticket.optJSONObject("_diagnosticPending")
                    if (events?.optJSONObject(eventId)?.similar(prepared) == true) {
                        events.remove(eventId)
                        if (events.length()==0) ticket.remove("_diagnosticPending")
                        sql.execute("UPDATE ticket SET body=? WHERE id=?",ticket.toString(),ticketId)
                    }
                }
            }
        } catch (error: Exception) { System.err.println("Chief diagnostic delivery remains pending: " + error.javaClass.simpleName) }
    }
    private fun LedgerSql.recordEvent(t:JSONObject) {
        val id=t.getString("id")
        val snapshot=JSONObject().put("status",t.getString("status")).put("phase",t.getString("phase"))
            .put("epoch",t.getInt("epoch")).put("nodes",executionSummary(t.getJSONArray("nodes")))
        if(t.has("error"))snapshot.put("error",t.getString("error"))
        val previous=rows("SELECT snapshot FROM ticket_event WHERE ticket=? ORDER BY seq DESC LIMIT 1",id).firstOrNull()
        if(previous?.get(0)!=snapshot.toString()){
            execute("INSERT INTO ticket_event(ticket,at,snapshot) VALUES(?,?,?)",id,t.getLong("updated").toString(),snapshot.toString())
            val seq=rows("SELECT max(seq) FROM ticket_event WHERE ticket=?",id).single().single()
            val context=diagnosticContext(t,"task.persistence","task-state-$id-$seq")
            val data=JSONObject(snapshot.toString()).put("id",id).put("ticketEventSequence",seq.toLong()).put("at",t.getLong("updated"))
            if (previous == null) queueDiagnostic(t,diagnosticContext(t,"task","task-root-$id"),"task.accepted",data,"ok","task-accepted-$id")
            else if (t.getString("status")=="running" && (JSONObject(previous[0]).optString("status")!="running" ||
                    JSONObject(previous[0]).optInt("epoch") != t.optInt("epoch")))
                queueDiagnostic(t,diagnosticContext(t,"task.attempt",diagnosticAttemptSpan(id,t.optInt("epoch"))),
                    "task.started",data,"ok","task-started-$id-$seq")
            queueDiagnostic(t,context,"task.state.persisted",data,"ok","task-state-$id-$seq")
        }
    }

    /** Chief planning, supervision and report calls own real attempts even when no DAG node is running. */
    internal fun <T> withToolTurn(ticket: String, epoch: Int, stage: String, actor: WorkspaceActor, run: (JSONObject) -> T): T {
        val owner = "@turn/" + stage
        val attempt = db.transaction { sql ->
            val current = sql.get(ticket)
            check(current.getString("status") == "running" && current.getInt("epoch") == epoch) { "工单执行已失效" }
            val prior = sql.rows("SELECT epoch,attempt,active FROM workspace_tool_turn WHERE ticket=? AND owner=?", ticket, owner).singleOrNull()
            if (prior != null && prior[0].toInt() == epoch && prior[2] == "1")
                throw com.mindtravel.reduction.runtime.loading.tool.ToolProblem("permission", "当前阶段不能递归创建相同的执行上下文")
            val next = (prior?.get(1)?.toInt() ?: 0) + 1
            sql.execute("INSERT INTO workspace_tool_turn(ticket,owner,epoch,attempt,actor,active) VALUES(?,?,?,?,?,1) ON CONFLICT(ticket,owner) DO UPDATE SET epoch=excluded.epoch,attempt=excluded.attempt,actor=excluded.actor,active=1",
                ticket, owner, epoch.toString(), next.toString(), actor.value)
            next
        }
        try { return run(JSONObject().put("id", owner).put("attempts", attempt).put("actor", actor.value)) }
        finally { db.transaction { it.execute("UPDATE workspace_tool_turn SET active=0 WHERE ticket=? AND owner=? AND epoch=? AND attempt=?",
            ticket, owner, epoch.toString(), attempt.toString()) } }
    }

    private fun LedgerSql.ownsCall(current: JSONObject, ticket: String, owner: String, epoch: Int, attempt: Int, actor: String): Boolean {
        if (current.getString("status") != "running" || current.getInt("epoch") != epoch) return false
        if (owner.startsWith("@turn/")) return rows("SELECT 1 FROM workspace_tool_turn WHERE ticket=? AND owner=? AND epoch=? AND attempt=? AND actor=? AND active=1",
            ticket, owner, epoch.toString(), attempt.toString(), actor).isNotEmpty()
        val node = current.getJSONArray("nodes").objects().singleOrNull { it.getString("id") == owner } ?: return false
        return node.optString("status") == "running" && node.optInt("attempts") == attempt && node.optString("actor") == actor
    }

    /** Decide and reserve within the same transaction, including across concurrent runners. */
    internal fun startCall(call: String, ticket: String, node: String, epoch: Int, attempt: Int, actor: WorkspaceActor,
                  name: String, hash: String, slot: String, operation: String, reserve: Boolean,
                  aliases: Set<String> = emptySet(), requestedAlias: String? = null): CallDisposition =
        db.transaction { sql ->
            val current = sql.get(ticket)
            check(current.getString("status") == "running" && current.getInt("epoch") == epoch) { "工单执行已失效" }
            check(sql.ownsCall(current, ticket, node, epoch, attempt, actor.value)) { "工作项的执行者或尝试次数已变化" }
            val prior = if (reserve) sql.rows("SELECT id,status FROM workspace_call WHERE operation=? AND reserved=1", operation).singleOrNull() else null
            require(!(reserve && name == "card" && aliases.isEmpty() &&
                operation == StaffDeliveries.digest(JSONArray(listOf(ticket,node,name,hash)).toString().toByteArray()))) {
                "卡片写入必须先绑定明确资源身份"
            }
            // A recycled name needs a fresh, explicit ID.
            val reused = reserve && requestedAlias != null && sql.rows(
                "SELECT 1 FROM workspace_card_alias WHERE alias=? AND operation<>? LIMIT 1",requestedAlias,operation
            ).isNotEmpty()
            val uncertainAlias = reused
            if (reserve && !uncertainAlias) for (alias in aliases) {
                sql.execute("INSERT OR IGNORE INTO workspace_card_alias(alias,operation) VALUES(?,?)",alias,operation)
            }
            val decision = when {
                uncertainAlias -> CallDisposition.UNCERTAIN
                prior == null -> CallDisposition.EXECUTE
                prior[1] in setOf("ok","stale_ok","withheld_ok") -> CallDisposition.COMMITTED
                else -> {
                    val cards = current.optJSONObject("deliveredCards")
                    val stamped = cards != null && cards.keySet().any { key ->
                        cards.getJSONObject(key).optString("callId") == prior[0]
                    }
                    if (stamped) CallDisposition.COMMITTED else CallDisposition.UNCERTAIN
                }
            }
            sql.execute("INSERT INTO workspace_call(id,operation,actor,ticket,node,epoch,attempt,name,fingerprint,slot,started,status,receipts,reserved) VALUES(?,?,?,?,?,?,?,?,?,?,?,'started','[]',?)",
                call,operation,actor.value,ticket,node,epoch.toString(),attempt.toString(),name,hash,slot,System.currentTimeMillis().toString(),
                if (reserve && prior == null && !uncertainAlias) "1" else "0")
            decision
        }

    internal fun requireRunningCall(call: String): Unit = db.transaction { sql ->
        val row = sql.rows("SELECT ticket,node,epoch,attempt,actor FROM workspace_call WHERE id=? AND status='started'",call).singleOrNull()
            ?: throw java.util.concurrent.CancellationException("工具执行编号已失效")
        val ticket = sql.get(row[0])
        if (!sql.ownsCall(ticket, row[0], row[1], row[2].toInt(), row[3].toInt(), row[4]))
            throw java.util.concurrent.CancellationException("工具提交前工作项的执行者或尝试已变化")
    }

    internal fun finishCall(call: String, status: String, code: String?, receipts: JSONArray, authorizedAtReturn: Boolean = false,
                   diagnostic: DiagnosticSpan? = null, resultText: String = ""): Boolean {
        val result = db.transaction { sql ->
        val row = sql.rows("SELECT ticket,node,epoch,attempt,actor,operation FROM workspace_call WHERE id=? AND status='started'",call)
            .singleOrNull() ?: return@transaction false
        val current = sql.get(row[0])
        val active = sql.ownsCall(current, row[0], row[1], row[2].toInt(), row[3].toInt(), row[4])
        val finalStatus = when {
            !active -> "stale_" + status
            !authorizedAtReturn && status == "ok" -> "withheld_ok"
            !authorizedAtReturn && receipts.length() > 0 -> "withheld_" + status
            else -> status
        }
        sql.execute("UPDATE workspace_call SET ended=?,status=?,error=?,receipts=? WHERE id=?",
            System.currentTimeMillis().toString(),finalStatus,code.orEmpty(),receipts.toString(),call)
        sql.queueDiagnostic(current,diagnostic,"tool.receipt.persisted",JSONObject().put("status",finalStatus)
            .put("errorCode",code ?: JSONObject.NULL).put("text",resultText).put("authorizedAtReturn",authorizedAtReturn)
            .put("receipts",receipts),if(finalStatus=="ok") "ok" else if(status=="cancelled") "cancelled" else "failed","tool-receipt-$call")
        if (finalStatus == "ok") {
            val cards = current.optJSONObject("deliveredCards")
            val pending = cards?.let { snapshots ->
                snapshots.keySet().map(snapshots::getJSONObject).filter {
                    it.optString("operationId") == row[5] && it.optBoolean("pendingRelease")
                }
            }.orEmpty()
            if (pending.isNotEmpty()) {
                pending.forEach { it.remove("pendingRelease"); it.put("releaseCallId",call) }
                sql.save(current)
            }
        }
        active
        }
        drainDiagnostics()
        return result
    }

    internal fun calls(ticket: String): JSONArray = db.transaction { it.callHistory(ticket) }

    /** The failed node is durable before its lane is released. Include every unresolved current call. */
    internal fun pauseEmptyNetworkNode(id: String, epoch: Int): Boolean = withNotifications { sql ->
        val ticket = sql.get(id)
        val node = ticket.getJSONArray("nodes").objects().singleOrNull() ?: return@withNotifications false to false
        val progress = ticket.getJSONObject("deliveryProgress")
        if (ticket.getString("status") != "running" || ticket.getInt("epoch") != epoch ||
            node.optString("status") != "partial" || node.optString("stopReason") != ChiefNetworkRetry.Exhausted.KIND ||
            node.optString("output").isNotEmpty() || node.optString("textDelivery").isNotEmpty() ||
            progress.getJSONArray("fulfilled").length() != 0 || progress.getJSONArray("missing").length() == 0 ||
            ticket.has("artifactDir") || OrderReviews.hasBusinessArtifacts(ticket)) return@withNotifications false to false
        if (sql.rows("SELECT 1 FROM workspace_call WHERE ticket=? LIMIT 1", id).isNotEmpty()) return@withNotifications false to false
        ticket.put("failedPhase", ticket.getString("phase")).put("status", "paused").put("phase", "执行中断")
            .put("failureKind", ChiefNetworkRetry.Exhausted.KIND).put("error", node.getJSONObject("staffResult").getString("blocker"))
        true to sql.save(ticket, "running")
    }

    private fun LedgerSql.callHistory(ticket: String): JSONArray {
        val rows = JSONArray()
        scan("SELECT id,node,epoch,attempt,name,fingerprint,slot,started,coalesce(ended,0),status,coalesce(error,''),CASE WHEN status='ok' THEN receipts ELSE '[]' END,actor,operation FROM workspace_call WHERE ticket=? ORDER BY rowid",ticket) { r ->
            rows.put(JSONObject().put("callId",r[0]).put("node",r[1]).put("epoch",r[2].toInt()).put("attempt",r[3].toInt())
                .put("tool",r[4]).put("fingerprint",r[5]).put("slot",r[6]).put("started",r[7].toLong())
                .put("ended",r[8].toLong()).put("status",r[9]).put("errorCode",r[10]).put("receipts",JSONArray(r[11]))
                .put("actor",r[12]).put("operationId",r[13]))
        }
        return rows
    }

    internal fun executionLog(id:String):JSONArray = db.transaction { sql ->
        val entries=JSONArray()
        sql.scan("SELECT at,snapshot FROM ticket_event WHERE ticket=? ORDER BY seq",id) { row ->
            entries.put(JSONObject(row[1]).put("at",row[0].toLong()))
        }
        entries
    }

    private fun LedgerSql.notificationIds(ticket: String): Set<String> = rows(
        "SELECT d.id FROM chief_notification_delivery d JOIN chief_notification n ON n.id=d.event WHERE n.ticket=?",ticket).map { it[0] }.toSet()

    private fun notificationContext(ticket: JSONObject, origin: String, turn: String, targetSource: String,
                                    subscription: String, eventId: String, delivery: String? = null,
                                    revision: String? = null): DiagnosticSpan? {
        val log=diagnostics() ?: return null
        val refs=JSONObject().put("ticket",ticket.getString("id")).put("originMessageId",origin)
            .put("turnId",turn).put("source",targetSource).put("targetSource",targetSource).put("subscriptionId",subscription)
            .putOpt("deliveryId",delivery).putOpt("revision",revision)
        val observed=log.readTrace(origin)
        for(index in 0 until observed.length()) {
            val conversation=observed.getJSONObject(index).optJSONObject("businessRefs")?.optString("conversationId").orEmpty()
            if(conversation.isNotBlank()) { refs.put("conversationId",conversation);break }
        }
        return log.context(origin,"notification.persistence",refs,spanId=eventId)
    }

    private fun ticketFolder(ticket: JSONObject) = File(directory,"work/" +
        StaffDeliveries.digest(ticket.getString("project").toByteArray()).take(20) + "/" + ticket.getString("id"))

    private fun LedgerSql.reuseArtifacts(ticket: JSONObject, revision: String): JSONArray {
        val artifacts=JSONArray()
        for(row in rows("SELECT id,sha256,size FROM chief_report_artifact WHERE ticket=? AND revision=? ORDER BY id",ticket.getString("id"),revision))
            artifacts.put(JSONObject().put("kind","file").put("id",row[0]).put("sha256",row[1]).put("bytes",row[2].toLong()))
        for(card in CardDeliveries.list(ticket).objects()) artifacts.put(JSONObject().put("kind","card")
            .put("id",card.getString("id")).put("documentSha256",card.getString("sha256"))
            .putOpt("packageRevision",card.optString("packageRevision").takeIf(String::isNotBlank)))
        return artifacts
    }

    private fun verifyReusedArtifacts(ticket: JSONObject, artifacts: JSONArray): JSONArray {
        val folder=ticketFolder(ticket)
        val verified=JSONArray()
        fun fileDigest(file: File): Pair<String,Long> {
            val digest=MessageDigest.getInstance("SHA-256");var size=0L
            file.inputStream().use { input -> val bytes=ByteArray(65536)
                while(true) { val n=input.read(bytes);if(n<0)break;digest.update(bytes,0,n);size+=n }
            }
            return digest.digest().joinToString("") { "%02x".format(it) } to size
        }
        for(item in artifacts.objects()) {
            when(item.getString("kind")) {
                "file" -> {
                    val file=requireNotNull(TaskOriginals.findOutput(folder,item.getString("sha256"))) { "Frozen report output is missing" }
                    val (digest,size)=fileDigest(file)
                    require(digest==item.getString("sha256") && size==item.getLong("bytes")) { "Frozen report output digest mismatch" }
                    verified.put(JSONObject(item.toString()).put("coverage","complete_file"))
                }
                "card" -> {
                    val revision=item.optString("packageRevision")
                    if(revision.isNotBlank()) {
                        val packages=WorkspaceCardExchange.packages(folder)
                        packages.verify(revision)
                        val card=packages.card(revision)
                        require(card.id.value==item.getString("id") && StaffDeliveries.digest(card.document.toByteArray())==item.getString("documentSha256")) { "Frozen card identity mismatch" }
                        verified.put(JSONObject(item.toString()).put("coverage","document_and_originals"))
                    } else {
                        val sha=item.getString("documentSha256")
                        require(sha.matches(Regex("[a-f0-9]{64}")))
                        val (digest,_)=fileDigest(File(folder,"cards/$sha"))
                        require(digest==sha) { "Archived card document digest mismatch" }
                        verified.put(JSONObject(item.toString()).put("coverage","legacy_document_only"))
                    }
                }
                else -> error("Unsupported reused artifact kind")
            }
        }
        return verified
    }

    /** A new origin references an existing immutable report; it does not claim another execution occurred. */
    private fun LedgerSql.recordTaskReuse(ticket: JSONObject, notification: List<String>) {
        val original=ticket.optString("diagnosticTraceId")
        if(original==notification[1]) return
        val log=diagnostics() ?: return
        val report=rows("SELECT markdown,status,published FROM chief_report WHERE ticket=? AND revision=?",
            ticket.getString("id"),notification[4]).single()
        val eventId="task-reused-"+notification[0]
        val base=notificationContext(ticket,notification[1],notification[2],notification[3],notification[10],eventId,notification[0],notification[4]) ?: return
        val knownTrace=original.takeIf { it.matches(Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,159}")) }
        val links=JSONArray()
        if(knownTrace!=null) links.put(JSONObject().put("relation","reused_execution").put("traceId",knownTrace))
        val refs=JSONObject(base.businessRefs.toString()).put("epoch",ticket.optInt("epoch"))
        val context=log.context(notification[1],"task.reuse",refs,links=links,spanId=eventId)
        val data=JSONObject().put("reportRevision",notification[4]).put("reportStatus",report[1])
            .put("reportPublishedAt",report[2].toLong()).put("reportSourceSha256",StaffDeliveries.digest(report[0].toByteArray()))
            .put("reportEvidence",context.text(report[0],"text/markdown","reused-chief-report"))
            .put("sourceExecution","referenced").put("originalTraceId",knownTrace ?: JSONObject.NULL)
            .put("originalTraceStatus",if(knownTrace!=null && log.hasStoredTrace(knownTrace)) "referenced" else "legacy_unverified")
            .put("artifacts",reuseArtifacts(ticket,notification[4]))
        val receipts=ticket.optJSONObject("_taskReuseReceipts") ?: JSONObject().also { ticket.put("_taskReuseReceipts",it) }
        receipts.put(eventId,JSONObject(data.toString()).put("subscriptionId",notification[10]).put("deliveryId",notification[0])
            .put("originMessageId",notification[1]).put("targetSource",notification[3]))
        queueDiagnostic(ticket,context,"task.reused",data,"referenced",eventId)
    }

    private fun LedgerSql.recordMirrorBindings(ticket: JSONObject, target: ChiefNotificationTarget, ownerSubscription: String) {
        val prior=rows("SELECT d.id,x.id,x.source,x.origin_message_id,x.origin_at,x.turn,n.revision FROM chief_notification_delivery d "+
            "JOIN chief_notification_subscription x ON x.id=d.subscription JOIN chief_notification n ON n.id=d.event "+
            "WHERE n.ticket=? AND x.origin_message_id=? AND x.origin_at=CAST(? AS INTEGER) AND x.source<>? "+
            "AND NOT EXISTS (SELECT 1 FROM chief_notification_seen s WHERE s.delivery=d.id AND s.recipient=?)",
            ticket.getString("id"),target.originMessageId,target.originAt.toString(),target.source,target.source)
        if(prior.isEmpty()) return
        val bindings=ticket.optJSONObject("_notificationMirrorBindings") ?: JSONObject().also { ticket.put("_notificationMirrorBindings",it) }
        for(row in prior) {
            val key=StaffDeliveries.digest(JSONArray(listOf(row[0],target.source)).toString().toByteArray())
            if(bindings.has(key)) continue
            bindings.put(key,JSONObject().put("deliveryId",row[0]).put("subscriptionId",row[1]).put("targetSource",row[2])
                .put("recipientSource",target.source).put("ownerSubscriptionId",ownerSubscription)
                .put("originMessageId",row[3]).put("originAt",row[4].toLong()).put("turnId",row[5])
                .put("originalRevision",row[6]).put("boundAt",System.currentTimeMillis()))
        }
        execute("UPDATE ticket SET body=? WHERE id=?",ticket.toString(),ticket.getString("id"))
    }

    private fun LedgerSql.recordMirrorClosures(ticket: JSONObject, notification: List<String>): Boolean {
        val bindings=ticket.optJSONObject("_notificationMirrorBindings") ?: return false
        val closures=ticket.optJSONObject("_notificationMirrorClosures") ?: JSONObject()
        var changed=false
        for(key in bindings.keys()) {
            val binding=bindings.getJSONObject(key)
            if(binding.getString("ownerSubscriptionId")!=notification[10] || closures.has(key)) continue
            require(binding.getString("recipientSource")==notification[3] && binding.getString("originMessageId")==notification[1] &&
                binding.getLong("originAt")==notification[11].toLong()) { "Mirror replacement binding changed identity" }
            val fact=JSONObject(binding.toString()).put("schemaVersion",1).put("reason","mirror_replaced")
                .put("successorDeliveryId",notification[0]).put("successorRevision",notification[4])
                .put("closedAt",System.currentTimeMillis()).put("authority","owner_subscription")
            closures.put(key,fact);ticket.put("_notificationMirrorClosures",closures);changed=true
            val id="notification-mirror-closed-$key"
            val base=notificationContext(ticket,binding.getString("originMessageId"),binding.getString("turnId"),
                binding.getString("targetSource"),binding.getString("subscriptionId"),id,binding.getString("deliveryId"),binding.getString("originalRevision"))
            val context=base?.let { original ->
                val refs=JSONObject(original.businessRefs.toString()).put("source",binding.getString("recipientSource"))
                    .put("recipientSource",binding.getString("recipientSource")).put("ownerSubscriptionId",notification[10])
                diagnostics()?.context(original.traceId,"notification.mirror.persistence",refs,spanId=id)
            }
            queueDiagnostic(ticket,context,"notification.mirror.closed",fact,"ok",id)
        }
        return changed
    }

    private fun LedgerSql.recordNotificationPublications(ticket: JSONObject, before: Set<String>) {
        val rows=rows("SELECT d.id,x.origin_message_id,x.turn,x.source,n.revision,n.id,n.kind,n.summary,n.question,coalesce(n.card_links,'[]'),"+
            "x.id,x.origin_at,n.seq,d.acknowledged FROM chief_notification_delivery d JOIN chief_notification_subscription x ON x.id=d.subscription "+
            "JOIN chief_notification n ON n.id=d.event WHERE n.ticket=? ORDER BY d.rowid",ticket.getString("id"))
        var closuresChanged=false
        for(row in rows.filter { it[0] !in before }) {
            recordTaskReuse(ticket,row)
            val id="notification-published-"+row[0]
            val context=notificationContext(ticket,row[1],row[2],row[3],row[10],id,row[0],row[4])
            queueDiagnostic(ticket,context,"notification.published",JSONObject().put("messageId",row[5])
                .put("messageIdentityKind","chief_notification.id").put("deliveryId",row[0]).put("kind",row[6])
                .put("subscriptionId",row[10]).put("targetSource",row[3]).put("originMessageId",row[1]).put("originAt",row[11].toLong())
                .put("summary",row[7]).put("question",row[8]).put("cardLinks",JSONArray(row[9])),"ok",id)
            closuresChanged=recordMirrorClosures(ticket,row) || closuresChanged
            val oldRows=rows.filter { it[10]==row[10] && it[12].toLong()<row[12].toLong() && it[13]=="0" }
            for(old in oldRows) {
                val closures=ticket.optJSONObject("_notificationClosures") ?: JSONObject().also { ticket.put("_notificationClosures",it) }
                if(closures.has(old[0])) continue
                val fact=JSONObject().put("schemaVersion",1).put("reason","superseded").put("deliveryId",old[0])
                    .put("successorDeliveryId",row[0]).put("subscriptionId",row[10]).put("targetSource",row[3])
                    .put("originMessageId",row[1]).put("originAt",row[11].toLong()).put("closedAt",System.currentTimeMillis())
                    .put("originalRevision",old[4]).put("successorRevision",row[4]).put("authority","chief_subscription")
                closures.put(old[0],fact);closuresChanged=true
                val closeId="notification-closed-"+old[0]
                queueDiagnostic(ticket,notificationContext(ticket,old[1],old[2],old[3],old[10],closeId,old[0],old[4]),
                    "notification.closed",fact,"ok",closeId)
            }
        }
        if(closuresChanged) execute("UPDATE ticket SET body=? WHERE id=?",ticket.toString(),ticket.getString("id"))
    }

    private fun LedgerSql.save(t: JSONObject, previous: String = t.getString("status")): Boolean {
        TicketPaperArtifacts.list(t)
        if (t.optString("status") == "paused") {
            val outcome = ChiefOutcome.blocked(t)
            t.put("summary",outcome.reason).put("result",outcome.reason)
            if (outcome.question.isEmpty()) t.remove("userQuestion")
        }
        t.put("updated",System.currentTimeMillis())
        execute("UPDATE ticket SET status=?,updated=?,body=? WHERE id=?",t.getString("status"),t.getLong("updated").toString(),t.toString(),t.getString("id"))
        recordEvent(t)
        val report = ChiefReports.publish(this,t)
        val before=notificationIds(t.getString("id"))
        // Publish whenever the immutable report revision changes, not only on a status transition.
        // A cancellation can gain new stopped/unknown facts while the ticket stays cancelled; the
        // older waiting notice must be superseded even when its delivery was already acknowledged.
        val created=report != null && ChiefNotifications.publish(this, t, report)
        if(created) recordNotificationPublications(t,before)
        return created
    }
    internal fun pendingNotifications(source: String, bindings: JSONArray, counterpart: String? = null) = db.transaction {
        ChiefNotifications.pending(it, source, bindings, counterpart)
    }
    internal fun acknowledgeNotification(source: String, id: String, bindings: JSONArray, counterpart: String? = null): Boolean {
        val result = db.transaction { sql ->
            val accepted=ChiefNotifications.acknowledge(sql, source, id, bindings, counterpart)
            if (accepted) {
                val row=sql.rows("SELECT n.ticket,x.origin_message_id,x.turn,x.source,n.revision,x.id FROM chief_notification_delivery d " +
                    "JOIN chief_notification_subscription x ON x.id=d.subscription JOIN chief_notification n ON n.id=d.event WHERE d.id=?",id).single()
                val ticket=sql.get(row[0])
                val log=diagnostics()
                if (log != null) {
                    val refs=JSONObject().put("ticket",row[0]).put("deliveryId",id).put("originMessageId",row[1])
                        .put("turnId",row[2]).put("source",source).put("recipientSource",source)
                        .put("targetSource",row[3]).put("revision",row[4]).put("subscriptionId",row[5])
                    val observed=log.readTrace(row[1])
                    for (index in 0 until observed.length()) {
                        val conversation=observed.getJSONObject(index).optJSONObject("businessRefs")?.optString("conversationId").orEmpty()
                        if (conversation.isNotBlank()) { refs.put("conversationId",conversation); break }
                    }
                    val key="notification-ack-$id-" + StaffDeliveries.digest(source.toByteArray()).take(16)
                    val context=log.context(row[1],"notification.persistence",refs,spanId=key)
                    sql.queueDiagnostic(ticket,context,if(source==row[3]) "notification.acknowledged" else "notification.mirror.acknowledged",
                        JSONObject().put("acknowledged",true).put("source",source).put("recipientSource",source)
                            .put("targetSource",row[3]).put("turn",row[2]).put("revision",row[4]),"ok",key)
                }
            }
            accepted
        }
        drainDiagnostics()
        return result
    }
    internal fun notificationBound(id: String, target: ChiefNotificationTarget) = db.transaction {
        ChiefNotifications.isBound(it, id, target)
    }
    internal fun reportScopes()=db.transaction { sql -> sql.rows("SELECT DISTINCT project,json_extract(body,'$.root') FROM ticket") }
    internal fun reportIndex(project:String,root:String)=db.transaction { sql ->
        sql.rows("SELECT t.id,json_extract(t.body,'$.goal'),t.status,json_extract(t.body,'$.phase'),coalesce(c.revision,''),coalesce(c.summary,'') "+
            "FROM ticket t LEFT JOIN chief_report c ON c.seq=(SELECT max(seq) FROM chief_report WHERE ticket=t.id) "+
            "WHERE t.project=? AND json_extract(t.body,'$.root')=? ORDER BY t.updated DESC,t.id",project,root)
            .map { WorkspaceReportEntry(it[0],it[1],it[2],it[3],it[4],it[5]) }
    }
    internal fun reportText(project:String,root:String,ticket:String,revision:String)=db.transaction { sql ->
        sql.rows("SELECT markdown FROM chief_report WHERE project=? AND root=? AND ticket=? AND revision=?",project,root,ticket,revision).single().first()
    }
    internal fun reportOriginal(project:String,root:String,ticket:String,id:String,sha256:String):TaskOriginals.Ref? = db.transaction { sql ->
        sql.rows("SELECT a.path,a.sha256,a.size,a.source,a.card_title FROM chief_report_artifact a JOIN chief_report c ON c.ticket=a.ticket AND c.revision=a.revision " +
            "WHERE c.project=? AND c.root=? AND a.ticket=? AND a.id=? AND a.sha256=? ORDER BY c.seq DESC LIMIT 1",
            project,root,ticket,id,sha256).singleOrNull()?.let { row ->
                TaskOriginals.Ref(id,row[0],"output",row[1],row[2].toLong(),row[4].ifEmpty { null },row[3])
            }
    }
    internal fun deliveredReport(project:String,root:String,ticket:String,revision:String):Pair<String,String> = db.transaction { sql ->
        val row=sql.rows("SELECT title,markdown FROM chief_report WHERE project=? AND root=? AND ticket=? AND revision=? AND status='done'",
            project,root,ticket,revision).singleOrNull() ?: error("来源工作区没有这份已交付的汇报版本")
        row[0] to row[1]
    }
    internal fun pendingReports(project:String,root:String):Int = db.transaction { ChiefReports.pending(it,project,root) }
    internal fun report(project:String,root:String,args:JSONObject,trackReading:Boolean = true):JSONObject = db.transaction { sql ->
        val report = ChiefReports.read(sql,project,root,args,trackReading)
        if (report.has("markdown")) {
            // Pinned directory entries must carry the same host-issued links as a direct receipt.
            // Older report pages retain their frozen Markdown without acquiring a later personal-card link.
            val ticketId = args.getString("ticket")
            val latest = sql.rows("SELECT revision FROM chief_report WHERE ticket=? ORDER BY seq DESC LIMIT 1",ticketId).single()
            if (latest[0] == report.getString("revision")) {
                val links = CardDeliveries.list(sql.get(ticketId)).objects().filter { it.optString("href").startsWith("#card=") }
                    .map { JSONObject().put("title",it.getString("title")).put("href",it.getString("href")) }
                report.put("cardDeliveries",JSONArray(links))
            }
            val row = sql.rows("SELECT decision,note,at FROM order_review WHERE ticket=? AND revision=?",
                args.getString("ticket"),report.getString("revision")).singleOrNull()
            if (row != null) report.put("humanReview",JSONObject().put("decision",row[0]).put("note",row[1]).put("at",row[2].toLong()))
        }
        report
    }
    companion object {
        fun open(directory: File, database: LedgerConnection,
                 diagnostics: () -> DiagnosticRecorder?,
                 topics: TicketTopics = TicketTopics(), artifacts: (JSONObject) -> WorkspaceArtifactAccess? = { null }) =
            ChiefTickets(directory, database, diagnostics, topics, artifacts)

        fun diagnosticAttemptSpan(ticket: String, epoch: Int) = "task-attempt-$ticket-$epoch"
        fun executionSummary(nodes:JSONArray) = JSONArray((0 until nodes.length()).map { index ->
            val n=nodes.getJSONObject(index)
            JSONObject().put("id",n.getString("id")).put("status",n.getString("status")).put("attempts",n.getInt("attempts"))
        })
    }

    private fun LedgerSql.subscribe(id: String, target: ChiefNotificationTarget?): Boolean {
        if(target==null) return false
        val ticket=get(id)
        val wasBound=ChiefNotifications.isBound(this,id,target)
        val before=notificationIds(id)
        val created=ChiefNotifications.subscribe(this,ticket,target)
        if(!wasBound) {
            val row=rows("SELECT id,source,turn,origin_message_id,origin_at FROM chief_notification_subscription "+
                "WHERE ticket=? AND source=? AND origin_message_id=?",id,target.source,target.originMessageId).single()
            recordMirrorBindings(ticket,target,row[0])
            val eventId="notification-subscription-"+row[0]
            queueDiagnostic(ticket,notificationContext(ticket,row[3],row[2],row[1],row[0],eventId),
                "notification.subscription.bound",JSONObject().put("subscriptionId",row[0]).put("targetSource",row[1])
                    .put("turnId",row[2]).put("originMessageId",row[3]).put("originAt",row[4].toLong()),"ok",eventId)
        }
        if(created) recordNotificationPublications(ticket,before)
        return created
    }

    private fun <T> withNotifications(work: (LedgerSql) -> Pair<T, Boolean>): T {
        val (result, notification) = db.transaction(work)
        drainDiagnostics()
        if (notification) runCatching { onNotificationReady?.invoke() }
        return result
    }

    internal fun existing(request: String, intent: String, target: ChiefNotificationTarget? = null): String? =
        withNotifications { sql ->
            val row = sql.rows("SELECT ticket,intent FROM intake WHERE request=?",request).firstOrNull()
                ?: return@withNotifications null to false
            require(row[1] == intent) { "请求编号已用于其他目标" }
            row[0] to sql.subscribe(row[0], target)
        }
    /** The dispatch key uses the selected paths and content revisions in input order. */
    private fun snapshotRevision(ticket: JSONObject): String {
        val sources = ticket.optJSONArray("sources") ?: JSONArray()
        val materials = ticket.optJSONArray("materials") ?: JSONArray()
        val inputs = JSONArray()
        for (i in 0 until sources.length()) {
            val source = sources.getJSONObject(i)
            inputs.put(JSONArray(listOf("file", source.getString("path"), source.getString("sha256"))))
        }
        for (i in 0 until materials.length()) {
            val material = materials.getJSONObject(i)
            inputs.put(JSONArray(listOf(material.getString("kind"), material.getString("key"), material.getString("sha256"))))
        }
        val hash = MessageDigest.getInstance("SHA-256").digest(inputs.toString().toByteArray(Charsets.UTF_8))
        return hash.joinToString("") { "%02x".format(it) }
    }

    internal fun submit(request: String, intent: String, ticket: JSONObject, target: ChiefNotificationTarget? = null): String = withNotifications { sql ->
        val receipt = sql.rows("SELECT ticket,intent FROM intake WHERE request=?",request).firstOrNull()
        if (receipt != null) {
            require(receipt[1] == intent) { "请求编号已用于其他目标" }
            return@withNotifications receipt[0] to sql.subscribe(receipt[0], target)
        }
        val project = ticket.getString("project")
        val hasSnapshot = ticket.has("materials") || (ticket.optJSONArray("sources")?.length() ?: 0) > 0
        val compareSnapshots = hasSnapshot && !ticket.has("orderRevision") && !ticket.has("inputRevision")
        if (compareSnapshots) ticket.put("inputRevision",snapshotRevision(ticket))
        val order = ticket.optString("orderId")
        val sameOrder = "coalesce(json_extract(body,'$.orderId'),'')=?"
        val revision=ticket.optString("orderRevision").ifBlank { ticket.optString("inputRevision") }
        val savedRevision="coalesce(json_extract(body,'$.orderRevision'),json_extract(body,'$.inputRevision'))"
        val executionIntent=WorkspaceTicketProtocol.dispatchIntent(intent,ticket)
        val active=sql.rows("SELECT id FROM ticket WHERE project=? AND intent=? AND $sameOrder AND status IN ('queued','running','paused')",
            project,executionIntent,order).singleOrNull()?.first()
        val prior = if(active == null && revision.isNotEmpty()) sql.rows(
            "SELECT id FROM ticket WHERE project=? AND intent=? AND status='done' AND $sameOrder AND $savedRevision=? " +
                "AND NOT EXISTS (SELECT 1 FROM order_review v WHERE v.ticket=ticket.id AND v.decision='returned') ORDER BY updated DESC LIMIT 1",
            project,executionIntent,order,revision).singleOrNull()?.first() else null
        val reusable = prior?.takeIf { previous ->
            val old = sql.get(previous)
            val frozen = ticket.optJSONObject("deliveryContract")
            val requiresFiles = (frozen?.optJSONArray("requirements")?.length() ?: 0) > 0 ||
                old.getJSONArray("nodes").objects().any { node -> node.optJSONArray("deliverables")?.objects()?.any {
                    it.optString("kind") in setOf("file","zip")
                } == true }
            !requiresFiles || (frozen != null && frozen.similar(old.optJSONObject("deliveryContract")) && sql.verifiedWholeDelivery(old,false))
        }
        val id = active ?: reusable ?: run {
            ticket.put("diagnosticTraceId", target?.originMessageId ?: request)
                .put("diagnosticExternalOrigin",target!=null)
            val origin = target?.originMessageId ?: request
            diagnostics()?.let { log ->
                val events=log.readTrace(origin)
                for (i in 0 until events.length()) {
                    val value=events.getJSONObject(i).optJSONObject("businessRefs")?.optString("conversationId").orEmpty()
                    if (value.isNotBlank()) { ticket.put("diagnosticConversationId",value); break }
                }
            }
            val workOrder = ticket.optJSONObject("workOrder")
            if (workOrder != null) {
                val delivery = OrderReviews.latest(sql,project,ticket.getString("root"),order,workOrder.getString("title"))
                require(workOrder.optString("stage")!="done" && delivery?.optJSONObject("review")?.optString("decision")!="accepted") { "这项工单已经验收" }
            }
            sql.enqueue(ticket,executionIntent)
        }
        sql.execute("INSERT INTO intake VALUES(?,?,?)",request,id,intent)
        id to sql.subscribe(id, target)
    }
    private fun LedgerSql.enqueue(ticket: JSONObject, intent: String): String {
        TicketPaperArtifacts.list(ticket)
        val id = UUID.randomUUID().toString()
        val now = System.currentTimeMillis()
        ticket.put("protocol",WorkspaceTicketProtocol.VERSION).put("id",id).put("status","queued").put("updated",now).put("epoch",0)
            .put("nodes",JSONArray()).put("phase","已交办")
        execute("INSERT INTO ticket_topic(target,topic) VALUES(?,?)","chief/$id",topicCatalog.requireTopic(ticket.optString("topic","unknown")))
        execute("INSERT INTO ticket VALUES(?,?,?,?,?,?)",id,ticket.getString("project"),intent,"queued",now.toString(),ticket.toString())
        if(ticket.optString("diagnosticTraceId").isBlank()) ticket.put("diagnosticTraceId",id)
        val log=diagnostics()
        if(log!=null && !ticket.optBoolean("diagnosticExternalOrigin")) {
            val existing=log.readTrace(ticket.getString("diagnosticTraceId"))
            if((0 until existing.length()).none { existing.getJSONObject(it).optString("eventType")=="trace.started" }) {
                ticket.put("diagnosticEntry","background_task")
                queueDiagnostic(ticket,diagnosticContext(ticket,"task","task-root-$id"),"trace.started",
                    JSONObject().put("profile","background_task").put("profileVersion",2)
                        .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)
                            .put("notificationExpected",false)),"","task-trace-$id")
            }
        }
        recordEvent(ticket)
        return id
    }

    internal fun update(id: String, fn: (JSONObject)->Unit): JSONObject =
        withNotifications { sql ->
            val ticket = sql.get(id)
            val previous = ticket.getString("status")
            val contract = ticket.optJSONObject("deliveryContract")?.toString()
            fn(ticket)
            check(contract == null || contract == ticket.optJSONObject("deliveryContract")?.toString()) {
                "原工单的交付条件不能在执行中改写"
            }
            if (previous == "paused" && ticket.getString("status") in setOf("queued","running","done")) {
                val original = sql.get(id)
                val project = original.getString("project")
                val root = original.getString("root")
                val order = original.optString("orderId")
                if (order.isNotEmpty()) {
                    val replacement = sql.replacements(project,root,order)[id]
                    require(replacement == null) { "整单已由接续执行 $replacement 交付，原尝试不能再次执行" }
                    val title = original.optJSONObject("workOrder")?.optString("title").orEmpty()
                    require(OrderReviews.latest(sql,project,root,order,title)?.optJSONObject("review")?.optString("decision") != "accepted") {
                        "这项工单已经验收"
                    }
                }
            }
            ticket to sql.save(ticket, previous)
        }.withoutDiagnosticInternals()
    internal fun detail(id: String, includeCardReferences:Boolean=false) = db.transaction { sql -> sql.get(id).apply {
        withoutDiagnosticInternals()
        if (getString("status") == "paused" && has("orderId")) {
            sql.replacements(getString("project"),getString("root"),getString("orderId"))[id]?.let { put("supersededBy",it) }
        }
        if (includeCardReferences && getString("status") in setOf("done","paused","cancelled")) {
            val last = sql.rows("SELECT card_references FROM chief_report WHERE ticket=? ORDER BY seq DESC LIMIT 1",id)
                .singleOrNull()?.first()
            if (last != null && last != "[]") put("cardReferences",JSONArray(last))
        }
    } }
    internal fun summaries(project: String?,root:String?=null): JSONArray = db.transaction { sql ->
        val query = "SELECT id,project,status,updated,json_extract(body,'$.goal'),json_extract(body,'$.phase'),json_array_length(body,'$.nodes')," +
            "coalesce((SELECT sum(json_extract(value,'$.attempts')) FROM json_each(body,'$.nodes')),0),coalesce(json_extract(body,'$.orderId'),''),"+
            "status='done' AND (EXISTS(SELECT 1 FROM json_each(body,'$.papers') WHERE json_type(value,'$.card') IS NULL) OR EXISTS(SELECT 1 FROM json_each(body,'$.proposals') WHERE json_type(value,'$.receipt') IS NULL))," +
            "coalesce((SELECT json_object('seq',r.seq,'decision',v.decision) FROM chief_report r LEFT JOIN order_review v ON v.ticket=r.ticket AND v.revision=r.revision " +
            "WHERE r.ticket=ticket.id ORDER BY r.seq DESC LIMIT 1),''),coalesce(json_extract(body,'$.userQuestion'),''),json_extract(body,'$.root') FROM ticket" +
            (if (project==null) "" else " WHERE project=?") + (if(root==null)"" else " AND json_extract(body,'$.root')=?") + " ORDER BY updated DESC"
        val replacements = mutableMapOf<Triple<String,String,String>,Map<String,String>>()
        JSONArray().also { list ->
            sql.scan(query,*listOfNotNull(project,root).toTypedArray()) { row ->
                list.put(JSONObject().put("id",row[0]).put("project",row[1]).put("status",row[2]).put("updated",row[3].toLong())
                    .put("goal",row[4]).put("phase",row[5]).put("count",row[6].toInt()).put("attemptCount",row[7].toInt()).put("awaitingApproval",row.getOrNull(9)=="1").apply { if(row[8].isNotEmpty())put("orderId",row[8])
                        val successor = if (row[2] == "paused" && row[8].isNotEmpty()) {
                            replacements.getOrPut(Triple(row[1],row[12],row[8])) { sql.replacements(row[1],row[12],row[8]) }[row[0]]
                        } else null
                        if (successor != null) put("supersededBy",successor)
                        else if(row[11].isNotBlank())put("userQuestion",row[11])
                        if (row[10].isNotEmpty()) {
                            val report = JSONObject(row[10])
                            put("reportSeq",report.getLong("seq"))
                            if (!report.isNull("decision")) put("reviewDecision",report.getString("decision"))
                        }
                    })
            }
        }
    }
    internal fun orderPapers(project: String, root: String, order: String, linked: List<String>): JSONArray = db.transaction { sql ->
        val rows = sql.rows("SELECT id,body FROM ticket WHERE project=? AND json_extract(body,'$.root')=? AND status='done' " +
            "AND (json_extract(body,'$.orderId')=? OR (coalesce(json_extract(body,'$.orderId'),'')='' AND id IN (SELECT value FROM json_each(?)))) " +
            "ORDER BY updated DESC,id",
            project, root, order, JSONArray(linked).toString())
        val papers = rows.flatMap { row ->
            TicketPaperArtifacts.list(JSONObject(row[1])).map { it.put("id", row[0]).put("project", project) }
        }.sortedByDescending { it.has("card") }.distinctBy { it.getString("arxivId") to it.getString("pdfSha256") }
        JSONArray(papers)
    }

    private fun LedgerSql.replacements(project: String, root: String, order: String) =
        OrderReviews.superseded(this,project,root,order) { ticket, textOnly -> verifiedWholeDelivery(ticket,textOnly) }

    /** An explicit continuation owns the follow-up on its parent. Only a later, published
     * delivery with receipts can retire the old input request. Outstanding, named deliverables
     * on that branch still require matching receipts. This never changes execution or review. */
    internal fun resolvedInputTickets(project: String, root: String): Set<String> = db.transaction { sql ->
        data class Attempt(val parent: String, val order: String, val first: Long, val last: Long,
            val missing: Set<List<String>>, val delivered: Set<List<String>>)
        fun items(json: String) = JSONArray(json).objects().map { item ->
            listOf("kind","subject","action","to","trashId").map(item::optString)
        }.toSet()
        val attempts = sql.rows("""SELECT t.id,coalesce(json_extract(body,'$.parentTicket'),''),
            coalesce(json_extract(body,'$.orderId'),''),min(e.seq),max(e.seq),
            coalesce(json_extract(body,'$.deliveryProgress.missing'),'[]'),
            CASE WHEN t.status='done' AND json_extract(body,'$.protocol')=?
                AND json_array_length(body,'$.deliveryProgress.missing')=0
                AND NOT EXISTS(SELECT 1 FROM json_each(body,'$.deliveryProgress.fulfilled') f
                    WHERE coalesce(json_type(f.value,'$.receipt'),'')!='object' OR coalesce(json_extract(f.value,'$.receipt.ref'),'')='')
                AND coalesce(json_extract(body,'$.userQuestion'),'')=''
                AND EXISTS(SELECT 1 FROM chief_report r WHERE r.ticket=t.id AND r.project=t.project
                    AND r.root=? AND r.status='done' AND r.seq=(SELECT max(rr.seq) FROM chief_report rr WHERE rr.ticket=t.id)
                    AND NOT EXISTS(SELECT 1 FROM order_review v WHERE v.ticket=r.ticket AND v.revision=r.revision AND v.decision='returned'))
                THEN coalesce(json_extract(body,'$.deliveryProgress.fulfilled'),'[]') ELSE '[]' END
            FROM ticket t JOIN ticket_event e ON e.ticket=t.id
            WHERE t.project=? AND json_extract(body,'$.root')=? GROUP BY t.id""",
            WorkspaceTicketProtocol.VERSION,root,project,root).associate { row ->
                row[0] to Attempt(row[1],row[2],row[3].toLong(),row[4].toLong(),items(row[5]),items(row[6]))
            }
        buildSet {
            for (delivery in attempts.values.filter { it.delivered.isNotEmpty() }) {
                var child = delivery
                while (true) {
                    val parent = attempts[child.parent] ?: break
                    if (parent.order != child.order || parent.last >= child.first ||
                        !delivery.delivered.containsAll(parent.missing)) break
                    add(child.parent)
                    child = parent
                }
            }
        }
    }

    private fun LedgerSql.verifiedWholeDelivery(ticket: JSONObject, textOnly: Boolean): Boolean {
        if (ticket.optString("protocol") != WorkspaceTicketProtocol.VERSION) return false
        val saved = ticket.optJSONObject("deliveryProgress") ?: return false
        val nodes = ticket.optJSONArray("nodes") ?: return false
        if (nodes.length() == 0 || saved.optJSONArray("missing")?.length() != 0 ||
            (saved.optJSONArray("fulfilled")?.length() ?: 0) == 0) return false
        return try {
            if (nodes.objects().any { it.optString("status") != "done" || (it.optJSONArray("deliverables")?.length() ?: 0) == 0 }) return false
            val id = ticket.getString("id")
            val folder = File(directory,"work/" + StaffDeliveries.digest(ticket.getString("project").toByteArray()).take(20) + "/" + id)
            val slots = nodes.objects().flatMap { it.getJSONArray("deliverables").objects() }
            WorkspaceTicketProtocol.originalDelivery(ticket).requirePlanCoverage(slots)
            val access = if (slots.any { it.getString("kind") in setOf("file","zip") }) artifactAccess(ticket) else null
            StaffDeliveries.assess(ticket,folder,callHistory(id),access).similar(saved) &&
                (!textOnly || TextSynthesisProof.matches(this,directory,ticket,folder))
        } catch (_: Exception) { false } // Missing or unreadable proof keeps the original review blocker.
    }

    internal fun orderDelivery(project: String, root: String, order: String, title: String) = db.transaction { sql ->
        OrderReviews.latest(sql,project,root,order,title)?.apply {
            put("canReview",!has("review") && !OrderReviews.busy(sql,project,root,order) { ticket, textOnly -> sql.verifiedWholeDelivery(ticket,textOnly) })
        }
    }

    internal fun reviewReport(project: String, root: String, order: String, title: String, args: JSONObject) = db.transaction { sql ->
        val delivery = OrderReviews.latest(sql,project,root,order,title) ?: error("尚无整单交付")
        require(delivery.getString("ticket")==args.getString("ticket") && delivery.getString("revision")==args.getString("revision")) { "交付已更新，请重新查看" }
        ChiefReports.read(sql,project,root,JSONObject().put("ticket",args.getString("ticket")).put("revision",args.getString("revision"))
            .put("reportPage",args.get("page")),trackReading=false)
    }

    internal fun reviewAnswer(version: String): String? = db.transaction { sql ->
        sql.rows("SELECT answer FROM order_review_answer WHERE version=?", version).singleOrNull()?.single()
    }

    internal fun reviewOrder(project: String, root: String, order: String, title: String, args: JSONObject, acceptance: String? = null,
                    answer: OrderReviews.Answer? = null) {
        val ticket = args.getString("ticket")
        val revision = args.getString("revision")
        val decision = OrderReviews.Decision.parse(args.getString("decision"))
        val note = args.getString("note").trim()
        require(note.length<=2000 && (decision!=OrderReviews.Decision.RETURN || note.isNotEmpty())) { "请填写简短的修改意见（最多 2000 字）" }
        db.transaction { sql ->
            val previous = sql.get(ticket)
            require(previous.getString("project")==project && previous.getString("root")==root &&
                previous.optString("orderId")==order && previous.getString("goal")==title) { "交付与当前工单不匹配" }
            val recorded = sql.rows("SELECT decision,note FROM order_review WHERE ticket=? AND revision=?",ticket,revision).singleOrNull()
            fun saveAnswer() {
                if (answer == null) return
                val prior = sql.rows("SELECT ticket,revision,answer FROM order_review_answer WHERE version=?", answer.version).singleOrNull()
                if (prior != null) {
                    require(prior == listOf(ticket, revision, answer.value)) { "这一版问题已经答复" }
                } else {
                    sql.execute("INSERT INTO order_review_answer(version,ticket,revision,answer,shown_question,source_question) VALUES(?,?,?,?,?,?)",
                        answer.version, ticket, revision, answer.value, answer.shown, answer.original)
                }
            }
            if (recorded != null) {
                require(recorded==listOf(decision.wire,note)) { "这一版交付已经审核" }
                saveAnswer()
                return@transaction
            }
            val delivery = OrderReviews.latest(sql,project,root,order,title)
            require(delivery?.getString("ticket")==ticket && delivery.getString("revision")==revision) { "交付已更新，请重新查看" }
            val criteria=acceptance ?: previous.optJSONObject("workOrder")?.optString("acceptance").orEmpty()
            require(decision != OrderReviews.Decision.ACCEPT ||
                !QuestionPresentation.independentReviewPending(criteria,delivery.getString("summary"),previous)) {
                "请先补齐独立审核人的签署结论"
            }
            require(!OrderReviews.busy(sql,project,root,order) { ticket, textOnly -> sql.verifiedWholeDelivery(ticket,textOnly) }) { "工单还有未结束的执行，请在交付后审核" }
            val now = System.currentTimeMillis()
            sql.execute("INSERT INTO order_review(ticket,revision,decision,note,at) VALUES(?,?,?,?,?)",ticket,revision,decision.wire,note,now.toString())
            sql.execute("UPDATE chief_report SET received=0 WHERE ticket=? AND revision=?",ticket,revision)
            sql.execute("DELETE FROM chief_report_page WHERE ticket=? AND revision=?",ticket,revision)
            if (decision == OrderReviews.Decision.RETURN) {
                val successor = OrderReviews.revisionInput(previous,note,now)
                val intent = WorkspaceTicketProtocol.reviewedIntent(successor)
                sql.enqueue(successor,WorkspaceTicketProtocol.dispatchIntent(intent,successor))
            }
            saveAnswer()
        }
    }

    internal fun referencedDeliveries(project:String,root:String,goal:String,context:TicketContext):JSONArray = db.transaction { sql ->
        val list=JSONArray()
        val ids=Regex("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}").findAll(goal)
            .map { it.value.lowercase() }.distinct()
        for(id in ids) sql.scan("SELECT json_extract(body,'$.result') FROM ticket WHERE id=? AND project=? AND status='done' AND json_extract(body,'$.root')=?",id,project,root) {
            list.put(JSONObject().put("ticket",id).put("result",context.workspaceText("ticket/$id/result",it[0])))
        }
        list
    }
    internal fun linkedReports(project:String,root:String,ids:List<String>,context:TicketContext):JSONArray {
        val result=JSONArray()
        for(id in ids.distinct()){
            val doc=db.transaction { sql ->
                sql.rows("SELECT markdown FROM chief_report WHERE project=? AND root=? AND ticket=? ORDER BY seq DESC LIMIT 1",project,root,id).singleOrNull()
            } ?: continue
            result.put(JSONObject().put("report",context.workspaceText("order/$id/report",doc[0]))
                .put("executionLog",context.workspaceText("order/$id/log",executionLog(id).toString())))
        }
        return result
    }

    /** Cancellation intent and epoch revocation are one business transaction. */
    internal fun requestCancellation(id: String, authorize: (JSONObject) -> Unit): JSONObject = withNotifications { sql ->
        val ticket=sql.get(id)
        authorize(ticket)
        val existing=ticket.optJSONObject("cancellation")
        if(ticket.getString("status")=="cancelled" && existing!=null) return@withNotifications JSONObject(existing.toString()) to false
        val previous=ticket.getString("status")
        require(previous in setOf("queued","running","paused")) { "工单已结束" }
        val epoch=ticket.getInt("epoch")
        val callCount=sql.rows("SELECT count(*) FROM workspace_call WHERE ticket=?",id).single().single().toInt()
        val running=sql.rows("SELECT count(*) FROM ticket_event WHERE ticket=? AND json_extract(snapshot,'$.status')='running'",id).single().single().toInt()
        val neverStarted=previous=="queued" && epoch==0 && callCount==0 && running==0
        val requestId="cancel-$id-$epoch"
        val target=if(neverStarted) "task-root-$id" else diagnosticAttemptSpan(id,epoch)
        val cancellation=JSONObject().put("requestId",requestId).put("targetEpoch",epoch).put("targetSpanId",target)
            .put("requestedAt",System.currentTimeMillis()).put("stopped",false).put("effectKnown",false)
        ticket.put("cancellation",cancellation).put("status","cancelled").put("phase","已请求停止").put("epoch",epoch+1)
        val oldAttempt=JSONObject(ticket.toString()).put("epoch",epoch)
        sql.queueDiagnostic(ticket,diagnosticContext(oldAttempt,"task.cancellation",requestId),"cancellation.requested",
            JSONObject().put("requestId",requestId).put("targetSpanId",target).put("targetEpoch",epoch)
                .put("previousStatus",previous),"pending",requestId)
        val settled=ticket.optJSONObject("_diagnosticExecutionReturns")?.optJSONObject(epoch.toString())
        when {
            neverStarted -> sql.observeCancellation(ticket,JSONObject().put("stopped",true).put("effectKnown",true)
                .put("localExecutionEnded",false).put("evidence",JSONObject().put("kind","never_started")
                    .put("ticket",id).put("epoch",epoch).put("statusAtRequest",previous).put("callCount",callCount)
                    .put("runningEventCount",running).put("workloadStopObserved",true).put("notStarted",true)))
            settled!=null -> sql.observeCancellation(ticket,settled)
        }
        JSONObject(cancellation.toString()) to sql.save(ticket,previous)
    }

    internal fun isAttemptRunning(id: String, epoch: Int): Boolean = db.transaction { sql ->
        sql.rows("SELECT 1 FROM ticket WHERE id=? AND status='running' AND json_extract(body,'$.epoch')=CAST(? AS INTEGER)",id,epoch.toString()).isNotEmpty()
    }

    /** Called after the actual owner has returned and its cleanup has run, never when merely signalling it. */
    internal fun executionReturned(id: String, epoch: Int, cleanupComplete: Boolean = true): JSONObject = withNotifications { sql ->
        val ticket=sql.get(id)
        val returns=ticket.optJSONObject("_diagnosticExecutionReturns") ?: JSONObject().also { ticket.put("_diagnosticExecutionReturns",it) }
        returns.optJSONObject(epoch.toString())?.let { return@withNotifications JSONObject(it.toString()) to false }
        require(sql.rows("SELECT 1 FROM ticket_event WHERE ticket=? AND json_extract(snapshot,'$.status')='running' "+
            "AND json_extract(snapshot,'$.epoch')=CAST(? AS INTEGER) LIMIT 1",id,epoch.toString()).isNotEmpty()) { "没有这次执行的领取回执" }
        val calls=sql.rows("SELECT id,name,status,reserved,receipts,coalesce(ended,0),epoch FROM workspace_call WHERE ticket=? AND epoch<=? ORDER BY rowid",id,epoch.toString())
        val outstanding=calls.filter { it[2]=="started" || it[5].toLong()==0L }
        val uncertain=calls.filter { it[3]=="1" && !(it[2] in setOf("ok","stale_ok","withheld_ok") && JSONArray(it[4]).length()>0) }
        val shellCalls=calls.filter { it[1]=="shell" }
        val shellEvidence=JSONArray()
        val observedShells=linkedMapOf<String,JSONObject>()
        diagnostics()?.let { log ->
            val trace=log.readTrace(ticket.optString("diagnosticTraceId").ifBlank { id })
            for(index in 0 until trace.length()) {
                val event=trace.getJSONObject(index)
                val refs=event.optJSONObject("businessRefs") ?: continue
                if(refs.optString("ticket")!=id || refs.optInt("epoch",Int.MAX_VALUE)>epoch) continue
                if(event.optString("eventType")=="shell.exited") {
                    val data=runCatching { JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8)) }.getOrNull() ?: continue
                    if(data.opt("exitCode") is Number && data.optBoolean("processStopped")) observedShells[event.getString("spanId")]=data
                }
            }
        }
        for((span,data) in observedShells) shellEvidence.put(JSONObject().put("spanId",span).put("scope",data.optString("scope"))
            .put("executorHost",data.optString("executorHost")).put("processStopped",data.optBoolean("processStopped"))
            .put("outputReaderStopped",data.optBoolean("outputReaderStopped")).put("exitCode",data.get("exitCode")))
        // An executor_process receipt is deliberately not promoted into a WSL workload-tree stop receipt.
        val workloadStopObserved=shellCalls.isEmpty()
        val stopped=outstanding.isEmpty() && workloadStopObserved
        val effectKnown=outstanding.isEmpty() && uncertain.isEmpty() && cleanupComplete
        val evidence=JSONObject().put("kind","chief_execution_return").put("ticket",id).put("epoch",epoch)
            .put("ownerReturned",true).put("cleanupComplete",cleanupComplete)
            .put("workloadStopObserved",workloadStopObserved)
            .put("localExecutorStopped",shellCalls.isEmpty() || observedShells.size>=shellCalls.size)
            .put("executorReceipts",shellEvidence).put("unclosedCalls",JSONArray(outstanding.map { it[0] }))
            .put("unknownEffectCalls",JSONArray(uncertain.map { it[0] }))
            .put("calls",JSONArray(calls.map { row -> JSONObject().put("callId",row[0]).put("tool",row[1])
                .put("status",row[2]).put("reserved",row[3]=="1").put("receipts",JSONArray(row[4])).put("ended",row[5].toLong()) }))
        val observed=JSONObject().put("epoch",epoch).put("returnedAt",System.currentTimeMillis()).put("localExecutionEnded",true)
            .put("scope","local_task_owner").put("stopped",stopped).put("effectKnown",effectKnown).put("evidence",evidence)
        returns.put(epoch.toString(),observed)
        val attempt=JSONObject(ticket.toString()).put("epoch",epoch)
        sql.queueDiagnostic(ticket,diagnosticContext(attempt,"task.attempt",diagnosticAttemptSpan(id,epoch)),
            "task.execution.returned",observed,"returned","task-returned-$id-$epoch")
        val cancellation=ticket.optJSONObject("cancellation")
        val notify=if(cancellation!=null && cancellation.optInt("targetEpoch")==epoch && !cancellation.has("observedAt")) {
            sql.observeCancellation(ticket,observed)
            sql.save(ticket)
        } else {
            sql.execute("UPDATE ticket SET body=? WHERE id=?",ticket.toString(),id)
            false
        }
        JSONObject(observed.toString()) to notify
    }

    /**
     * CN08: append new effect evidence after an execution already returned with an unknown
     * outcome. The persisted execution return is never rewritten; the clarification is linked
     * beside it and the immutable report/notification revision is published from the new facts.
     */
    internal fun clarifyCancellation(id: String, effectKnown: Boolean, evidence: JSONObject = JSONObject(),
                            authorize: (JSONObject) -> Unit = {}): JSONObject = withNotifications { sql ->
        val ticket = sql.get(id)
        authorize(ticket)
        val cancellation = ticket.optJSONObject("cancellation")
            ?: throw IllegalStateException("这项工单没有取消请求")
        require(cancellation.has("observedAt")) { "执行者尚未返回停止事实" }
        require(cancellation.optBoolean("stopped")) { "工作负载尚未确认停止，不能补充效果结论" }
        if (cancellation.optBoolean("effectKnown") == effectKnown)
            return@withNotifications JSONObject(cancellation.toString()) to false
        val now = System.currentTimeMillis()
        val clarifications = cancellation.optJSONArray("clarifications")
            ?: JSONArray().also { cancellation.put("clarifications", it) }
        clarifications.put(JSONObject().put("at", now).put("stopped", cancellation.getBoolean("stopped"))
            .put("effectKnown", effectKnown).put("source", "owner")
            .put("evidence", JSONObject(evidence.toString())))
        cancellation.put("effectKnown", effectKnown).put("effectClarifiedAt", now)
            .put("effectEvidence", JSONObject(evidence.toString()))
        ticket.put("phase", if (effectKnown) "已停止" else "已停止，效果待核对")
        val requestId = cancellation.optString("requestId")
        sql.queueDiagnostic(ticket, diagnosticContext(JSONObject(ticket.toString())
                .put("epoch", cancellation.optInt("targetEpoch")), "task.cancellation", requestId),
            "cancellation.effect.clarified", JSONObject().put("requestId", requestId)
                .put("targetSpanId", cancellation.optString("targetSpanId"))
                .put("stopped", cancellation.getBoolean("stopped")).put("effectKnown", effectKnown)
                .put("evidence", JSONObject(evidence.toString())),
            if (effectKnown) "cancelled" else "effect_unknown", "clarified-$requestId-$now")
        JSONObject(cancellation.toString()) to sql.save(ticket)
    }

    private fun LedgerSql.observeCancellation(ticket: JSONObject, observation: JSONObject) {
        val cancellation=ticket.getJSONObject("cancellation")
        if(cancellation.has("observedAt")) return
        val stopped=observation.getBoolean("stopped")
        val effectKnown=observation.getBoolean("effectKnown")
        cancellation.put("observedAt",System.currentTimeMillis()).put("stopped",stopped).put("effectKnown",effectKnown)
            .put("evidence",JSONObject(observation.getJSONObject("evidence").toString()))
        ticket.put("phase",if(stopped) { if(effectKnown) "已停止" else "已停止，效果待核对" } else "已请求停止，执行范围待核对")
        val requestId=cancellation.getString("requestId")
        val context=diagnosticContext(JSONObject(ticket.toString()).put("epoch",cancellation.getInt("targetEpoch")),"task.cancellation",requestId)
        queueDiagnostic(ticket,context,"cancellation.observed",JSONObject().put("requestId",requestId)
            .put("targetSpanId",cancellation.getString("targetSpanId")).put("stopped",stopped).put("effectKnown",effectKnown)
            .put("evidence",cancellation.getJSONObject("evidence")),
            if(stopped&&effectKnown) "cancelled" else "effect_unknown","observed-$requestId")
    }

    internal fun claim(project: String): JSONObject? = withNotifications { sql ->
        val row=sql.rows("SELECT body FROM ticket WHERE project=? AND status='queued' ORDER BY rowid LIMIT 1",project).firstOrNull()
        if (row==null) null to false else {
            val ticket=JSONObject(row[0]).apply { remove("error"); put("status","running"); put("epoch",getInt("epoch")+1) }
            ticket to sql.save(ticket)
        }
    }?.withoutDiagnosticInternals()
    /** Independent readback from business tables, never inferred from a diagnostic success string. */
    private fun reusedDiagnosticEvidence(request: JSONObject): JSONObject {
        val refs=request.getJSONObject("businessRefs")
        val data=request.getJSONObject("data")
        val captured=db.transaction { sql ->
            val ticket=sql.get(refs.getString("ticket"))
            val saved=ticket.optJSONObject("_taskReuseReceipts")?.optJSONObject(request.getString("eventId"))
            val row=sql.rows("SELECT r.markdown,r.status,r.published,x.source,x.origin_message_id,x.id,n.revision,n.ticket "+
                "FROM chief_notification_delivery d JOIN chief_notification_subscription x ON x.id=d.subscription "+
                "JOIN chief_notification n ON n.id=d.event JOIN chief_report r ON r.ticket=n.ticket AND r.revision=n.revision WHERE d.id=?",
                refs.optString("deliveryId")).singleOrNull()
            if(saved==null || row==null) return@transaction null
            val facts=JSONObject(saved.toString()).apply { for(key in listOf("subscriptionId","deliveryId","originMessageId","targetSource")) remove(key) }
            val valid=facts.similar(data) && row[3]==refs.optString("targetSource") && row[4]==refs.optString("originMessageId") &&
                row[5]==refs.optString("subscriptionId") && row[6]==data.optString("reportRevision") && row[7]==refs.optString("ticket") &&
                row[1]==data.optString("reportStatus") && row[2].toLong()==data.optLong("reportPublishedAt") &&
                StaffDeliveries.digest(row[0].toByteArray())==data.optString("reportSourceSha256")
            if(!valid) null else ticket to JSONObject(saved.toString())
        } ?: return JSONObject().put("verified",false).put("evidence",JSONObject().put("reason","reused_report_reference_mismatch"))
        // Frozen artifacts are read after leaving the business DB transaction.
        val artifacts=verifyReusedArtifacts(captured.first,captured.second.getJSONArray("artifacts"))
        return JSONObject().put("verified",true).put("evidence",JSONObject().put("kind","existing_chief_report")
            .put("ticket",refs.getString("ticket")).put("reportRevision",data.getString("reportRevision"))
            .put("reportSourceSha256",data.getString("reportSourceSha256")).put("reportStatus",data.getString("reportStatus"))
            .put("subscriptionId",refs.getString("subscriptionId")).put("deliveryId",refs.getString("deliveryId"))
            .put("originalTraceStatus",data.getString("originalTraceStatus")).put("artifacts",artifacts))
    }

    internal fun diagnosticEvidence(request: JSONObject): JSONObject {
        if(request.getString("eventType")=="task.reused") return reusedDiagnosticEvidence(request)
        return db.transaction { sql ->
        val refs=request.getJSONObject("businessRefs")
        val data=request.getJSONObject("data")
        fun result(verified:Boolean,evidence:JSONObject) = JSONObject().put("verified",verified).put("evidence",evidence)
        when(request.getString("eventType")) {
            "task.execution.returned" -> {
                val ticket=sql.get(refs.getString("ticket"))
                val epoch=data.optInt("epoch",-1)
                val stored=ticket.optJSONObject("_diagnosticExecutionReturns")?.optJSONObject(epoch.toString())
                if(stored==null) result(false,JSONObject().put("reason","execution_return_missing")) else
                    result(stored.optBoolean("localExecutionEnded") && stored.optBoolean("stopped")==data.optBoolean("stopped") &&
                        stored.optBoolean("effectKnown")==data.optBoolean("effectKnown"),
                        JSONObject().put("kind","chief_execution_return").put("ticket",refs.getString("ticket"))
                            .put("epoch",epoch).put("observation",JSONObject(stored.toString())))
            }
            "cancellation.requested", "cancellation.observed" -> {
                val ticket=sql.get(refs.getString("ticket"))
                val cancellation=ticket.optJSONObject("cancellation")
                val observed=request.getString("eventType")=="cancellation.observed"
                val valid=cancellation!=null && cancellation.optString("requestId")==data.optString("requestId") &&
                    cancellation.optString("targetSpanId")==data.optString("targetSpanId") &&
                    (!observed || cancellation.has("observedAt") && cancellation.optBoolean("stopped")==data.optBoolean("stopped") &&
                        cancellation.optBoolean("effectKnown")==data.optBoolean("effectKnown"))
                result(valid,JSONObject().put("kind","chief_cancellation").put("ticket",refs.getString("ticket"))
                    .put("observation",cancellation ?: JSONObject.NULL))
            }
            "tool.receipt.persisted" -> {
                val call=refs.optString("callId")
                val row=sql.rows("SELECT ticket,node,epoch,attempt,operation,name,status,receipts,coalesce(error,''),coalesce(ended,0) FROM workspace_call WHERE id=?",call).singleOrNull()
                if(row==null) result(false,JSONObject().put("reason","call_missing")) else {
                    val receipts=JSONArray(row[7])
                    val verified=row[0]==refs.optString("ticket") && row[1]==refs.optString("node") &&
                        row[4]==refs.optString("operationId") && row[5]==refs.optString("tool") &&
                        row[6]==data.optString("status") && receipts.similar(data.optJSONArray("receipts")) &&
                        row[8]==data.optString("errorCode") && row[9].toLong()>0
                    result(verified,JSONObject().put("kind","workspace_call_receipt").put("callId",call)
                        .put("ticket",row[0]).put("operationId",row[4]).put("status",row[6])
                        .put("receipts",receipts).put("ended",row[9].toLong())
                        .put("scope",JSONArray(listOf("identity","status","receipts","errorCode","ended"))))
                }
            }
            "task.state.persisted" -> {
                val ticket=refs.optString("ticket")
                val seq=data.optLong("ticketEventSequence",-1)
                val row=sql.rows("SELECT at,snapshot FROM ticket_event WHERE ticket=? AND seq=?",ticket,seq.toString()).singleOrNull()
                if(row==null) result(false,JSONObject().put("reason","ticket_event_missing")) else {
                    val snapshot=JSONObject(row[1])
                    val supplied=JSONObject().put("status",data.opt("status")).put("phase",data.opt("phase"))
                        .put("epoch",data.opt("epoch")).put("nodes",data.opt("nodes"))
                    val state=JSONObject(snapshot.toString()).apply { remove("error") }
                    result(state.similar(supplied) && snapshot.has("error")==data.has("error"),
                        JSONObject().put("kind","ticket_event").put("ticket",ticket)
                            .put("sequence",seq).put("at",row[0].toLong()).put("snapshot",state)
                            .put("errorPresent",snapshot.has("error"))
                            .put("scope",JSONArray(listOf("status","phase","epoch","nodes","errorPresence"))))
                }
            }
            "notification.subscription.bound" -> {
                val subscription=refs.optString("subscriptionId")
                val row=sql.rows("SELECT ticket,source,turn,origin_message_id,origin_at FROM chief_notification_subscription WHERE id=?",subscription).singleOrNull()
                if(row==null) result(false,JSONObject().put("reason","subscription_missing")) else
                    result(row[0]==refs.optString("ticket") && row[1]==refs.optString("source") &&
                        row[1]==refs.optString("targetSource") && row[3]==refs.optString("originMessageId") &&
                        data.optString("subscriptionId")==subscription && data.optString("targetSource")==row[1] &&
                        data.optString("turnId")==row[2] && data.optString("originMessageId")==row[3] && data.optLong("originAt")==row[4].toLong(),
                        JSONObject().put("kind","notification_subscription").put("subscriptionId",subscription).put("ticket",row[0])
                            .put("targetSource",row[1]).put("turnId",row[2]).put("originMessageId",row[3]).put("originAt",row[4].toLong()))
            }
            "notification.closed" -> {
                val ticket=sql.get(refs.getString("ticket"))
                val delivery=refs.optString("deliveryId")
                val recorded=ticket.optJSONObject("_notificationClosures")?.optJSONObject(delivery)
                val successor=data.optString("successorDeliveryId")
                val row=sql.rows("SELECT old.subscription,oldn.seq,x.source,x.origin_message_id,oldn.revision,"+
                    "newd.subscription,newn.seq,newn.revision,oldn.ticket FROM chief_notification_delivery old "+
                    "JOIN chief_notification oldn ON oldn.id=old.event JOIN chief_notification_subscription x ON x.id=old.subscription "+
                    "JOIN chief_notification_delivery newd ON newd.id=? JOIN chief_notification newn ON newn.id=newd.event WHERE old.id=?",
                    successor,delivery).singleOrNull()
                if(recorded==null || row==null) result(false,JSONObject().put("reason","closure_receipt_missing")) else
                    result(data.optString("reason")=="superseded" && recorded.similar(data) && row[0]==row[5] &&
                        row[6].toLong()>row[1].toLong() && row[0]==refs.optString("subscriptionId") &&
                        row[0]==data.optString("subscriptionId") && row[2]==refs.optString("targetSource") &&
                        row[2]==refs.optString("source") && row[3]==refs.optString("originMessageId") &&
                        row[8]==refs.optString("ticket"),
                        JSONObject().put("kind","notification_supersession").put("deliveryId",delivery)
                            .put("successorDeliveryId",successor).put("subscriptionId",row[0]).put("targetSource",row[2])
                            .put("originMessageId",row[3]).put("oldSequence",row[1].toLong()).put("newSequence",row[6].toLong())
                            .put("closure",JSONObject(recorded.toString())))
            }
            "notification.mirror.closed" -> {
                val ticket=sql.get(refs.getString("ticket"))
                val delivery=refs.optString("deliveryId")
                val recipient=refs.optString("recipientSource")
                val key=StaffDeliveries.digest(JSONArray(listOf(delivery,recipient)).toString().toByteArray())
                val saved=ticket.optJSONObject("_notificationMirrorClosures")?.optJSONObject(key)
                val binding=ticket.optJSONObject("_notificationMirrorBindings")?.optJSONObject(key)
                val row=sql.rows("SELECT oldn.ticket,old.subscription,oldx.source,oldx.origin_message_id,oldx.origin_at,"+
                    "newn.ticket,newd.subscription,newx.source,newx.origin_message_id,newx.origin_at "+
                    "FROM chief_notification_delivery old JOIN chief_notification oldn ON oldn.id=old.event "+
                    "JOIN chief_notification_subscription oldx ON oldx.id=old.subscription "+
                    "JOIN chief_notification_delivery newd ON newd.id=? JOIN chief_notification newn ON newn.id=newd.event "+
                    "JOIN chief_notification_subscription newx ON newx.id=newd.subscription WHERE old.id=?",
                    data.optString("successorDeliveryId"),delivery).singleOrNull()
                if(saved==null || binding==null || row==null) result(false,JSONObject().put("reason","mirror_replacement_missing")) else
                    result(data.optString("reason")=="mirror_replaced" && saved.similar(data) &&
                        row[0]==row[5] && row[0]==refs.optString("ticket") && row[3]==row[8] && row[4]==row[9] &&
                        row[2]!=recipient && row[7]==recipient && row[2]==refs.optString("targetSource") &&
                        row[3]==refs.optString("originMessageId") && row[1]==refs.optString("subscriptionId") &&
                        row[6]==refs.optString("ownerSubscriptionId") && row[6]==binding.optString("ownerSubscriptionId") &&
                        recipient==refs.optString("source"),
                        JSONObject().put("kind","mirror_replaced_by_owner_subscription").put("deliveryId",delivery)
                            .put("successorDeliveryId",data.getString("successorDeliveryId")).put("targetSource",row[2])
                            .put("recipientSource",recipient).put("ownerSubscriptionId",row[6]).put("originMessageId",row[3])
                            .put("originAt",row[4].toLong()).put("closure",JSONObject(saved.toString())))
            }
            "notification.published" -> {
                val delivery=refs.optString("deliveryId")
                val row=sql.rows("SELECT n.id,n.ticket,x.origin_message_id,x.source,n.revision,x.id,x.origin_at FROM chief_notification_delivery d "+
                    "JOIN chief_notification_subscription x ON x.id=d.subscription JOIN chief_notification n ON n.id=d.event WHERE d.id=?",delivery).singleOrNull()
                if(row==null) result(false,JSONObject().put("reason","notification_missing")) else
                    result(row[0]==data.optString("messageId") && row[1]==refs.optString("ticket") &&
                        row[2]==refs.optString("originMessageId") && row[3]==refs.optString("source") && row[4]==refs.optString("revision") &&
                        row[3]==refs.optString("targetSource") && row[5]==refs.optString("subscriptionId") && row[3]==data.optString("targetSource") &&
                        row[5]==data.optString("subscriptionId") && row[2]==data.optString("originMessageId") && row[6].toLong()==data.optLong("originAt"),
                        JSONObject().put("kind","notification_publication").put("messageId",row[0]).put("deliveryId",delivery)
                            .put("ticket",row[1]).put("originMessageId",row[2]).put("source",row[3]).put("targetSource",row[3])
                            .put("subscriptionId",row[5]).put("originAt",row[6].toLong()).put("revision",row[4]))
            }
            "notification.acknowledged", "notification.mirror.acknowledged" -> {
                val delivery=refs.optString("deliveryId")
                val source=refs.optString("source")
                val row=sql.rows("SELECT n.ticket,x.origin_message_id,x.turn,x.source,n.revision,d.acknowledged,"+
                    "EXISTS(SELECT 1 FROM chief_notification_seen s WHERE s.delivery=d.id AND s.recipient=?) "+
                    "FROM chief_notification_delivery d JOIN chief_notification_subscription x ON x.id=d.subscription "+
                    "JOIN chief_notification n ON n.id=d.event WHERE d.id=?",source,delivery).singleOrNull()
                if(row==null) result(false,JSONObject().put("reason","notification_missing")) else {
                    val acknowledged=if(source==row[3]) row[5]=="1" else row[6]=="1"
                    result(acknowledged && data.optBoolean("acknowledged") && row[0]==refs.optString("ticket") &&
                        row[1]==refs.optString("originMessageId") && row[4]==refs.optString("revision") &&
                        row[3]==refs.optString("targetSource") && source==refs.optString("recipientSource") &&
                        source==data.optString("recipientSource") && row[3]==data.optString("targetSource") &&
                        (request.getString("eventType")=="notification.acknowledged")== (source==row[3]),
                        JSONObject().put("kind","notification_delivery").put("deliveryId",delivery)
                            .put("originMessageId",row[1]).put("ticket",row[0]).put("recipient",source)
                            .put("targetSource",row[3]).put("recipientSource",source).put("revision",row[4]).put("acknowledged",acknowledged))
                }
            }
            else -> result(false,JSONObject().put("reason","unsupported_business_reference"))
        }
        }
    }

    internal fun topics(): Map<String,String> = db.transaction { sql ->
        sql.rows("SELECT target,topic FROM ticket_topic").associate { it[0] to it[1] }
    }
    internal fun setTopic(target:String,topic:String) = db.transaction { sql ->
        sql.execute("INSERT INTO ticket_topic(target,topic) VALUES(?,?) ON CONFLICT(target) DO UPDATE SET topic=excluded.topic",target,topicCatalog.requireTopic(topic))
    }
    internal fun queuedProjects() = db.transaction { it.rows("SELECT DISTINCT project FROM ticket WHERE status='queued'").map { row -> row[0] } }
    internal fun mismatchedCardReceipts() = db.transaction { sql ->
        sql.rows("""SELECT DISTINCT t.id FROM ticket t,
            json_each(t.body,'$.deliveryProgress.fulfilled') f,
            json_each(t.body,'$.deliveredCards') c
            WHERE json_extract(f.value,'$.kind')='card'
              AND (c.key=json_extract(f.value,'$.subject') OR json_extract(c.value,'$.title')=json_extract(f.value,'$.subject'))
              AND c.key<>json_extract(f.value,'$.receipt.ref')
              AND json_extract(c.value,'$.node')=json_extract(f.value,'$.node')
              AND json_extract(c.value,'$.slot')=json_extract(f.value,'$.id')""").map { it[0] }
    }

    internal fun recover() = withNotifications { sql ->
        var notification=false
        for (row in sql.rows("SELECT body FROM ticket WHERE status='running'")) {
            val t=JSONObject(row[0]).put("status","paused").put("error","上次执行中断。继续原单将保留已完成节点。")
            notification=sql.save(t, "running") || notification
        }
        Unit to notification
    }
}
