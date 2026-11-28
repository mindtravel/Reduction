package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.diagnostics.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** Business commit and diagnostic delivery are interrupted at both sides of the publication boundary. */
internal fun verifyChiefDiagnosticOutbox(temp: File) {
    val root=File(temp,"chief-diagnostic-outbox").apply { mkdirs() }
    val folder=File(root,"office")
    DiagnosticLog(File(root,"diagnostics"),"outbox-contract").use { log ->
        val origin=UUID.randomUUID().toString()
        val conversation=UUID.randomUUID().toString()
        val trace=log.context(origin,"conversation",JSONObject().put("conversationId",conversation).put("originMessageId",origin).put("notificationSource","desktop"))
        trace.registerSecrets("private-outbox-credential")
        trace.event("trace.started",JSONObject().put("profile","text_chat").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false).put("modelExpected",false)))
        val store=ChiefTickets(folder,diagnostics={log},deliverDiagnostic={_,_->null})
        val target=ChiefNotificationTarget("desktop","fixture-turn",origin,1)
        val ticket=store.submit(origin,"diagnostic-outbox",JSONObject().put("project","fixture")
            .put("root",root.canonicalPath).put("goal","Isolated outbox contract").put("sources",JSONArray()),target)
        val active=requireNotNull(store.claim("fixture"))
        val epoch=active.getInt("epoch")
        check(store.isAttemptRunning(ticket,epoch)) { "A real claimed integer epoch must match the ledger's string-bound query parameter" }
        check(!store.isAttemptRunning(ticket,epoch+1))
        check(runCatching { store.executionReturned(ticket,epoch+1) }.isFailure) { "A nonexistent attempt must not acquire a return receipt" }
        store.update(ticket) { it.put("nodes",JSONArray().put(JSONObject().put("id","worker").put("status","running")
            .put("attempts",1).put("actor","staff").put("title","fixture worker").put("task","isolated diagnostic fixture")
            .put("deps",JSONArray()))) }
        val call=UUID.randomUUID().toString()
        val operation="outbox-operation"
        check(store.startCall(call,ticket,"worker",epoch,1,WorkspaceActor.STAFF,"calculator","fingerprint","",operation,false)==CallDisposition.EXECUTE)
        val receipts=JSONArray().put(JSONObject().put("kind","fixture").put("ref","fixture-result").put("revision","sha-fixture"))
        val tool=trace.child("tool.audit",JSONObject().put("ticket",ticket).put("node","worker").put("epoch",epoch)
            .put("attempt",1).put("callId",call).put("executionCallId",call).put("operationId",operation).put("tool","calculator"))
        check(store.finishCall(call,"ok",null,receipts,true,tool,"result private-outbox-credential"))
        store.update(ticket) { it.getJSONArray("nodes").getJSONObject(0).put("status","done")
            it.put("status","done").put("phase","已交付").put("result","fixture completed") }
        store.executionReturned(ticket,epoch)
        val bindings=JSONArray().put(JSONObject().put("project","fixture").put("root",root.canonicalPath))
        val delivery=store.pendingNotifications("desktop",bindings).getJSONObject(0)
        check(store.acknowledgeNotification("desktop",delivery.getString("id"),bindings))
        val db=JdbcLedger(File(folder,"tickets.sqlite3"))
        val before=db.transaction { it.rows("SELECT body FROM ticket WHERE id=?",ticket).single().single() }
        check(JSONObject(before).getJSONObject("_diagnosticPending").length()>=5)
        check(!before.contains("private-outbox-credential"))
        check(log.readTrace(origin).length()==1) { "Diagnostic delivery must remain pending after the committed business operations" }
        check(store.calls(ticket).getJSONObject(0).getString("status")=="ok")
        check(!store.detail(ticket).has("_diagnosticPending"))
        val restarted=ChiefTickets(folder,diagnostics={log})
        check(!JSONObject(db.transaction { it.rows("SELECT body FROM ticket WHERE id=?",ticket).single().single() }).has("_diagnosticPending"))
        val events=log.readTrace(origin)
        val ids=(0 until events.length()).map { events.getJSONObject(it).getString("eventId") }
        check(ids.toSet().size==ids.size)
        check((0 until events.length()).count { events.getJSONObject(it).getString("eventType")=="notification.acknowledged" }==1)
        check((0 until events.length()).count { events.getJSONObject(it).getString("eventType")=="notification.published" }==1)
        check(restarted.existing(origin,"diagnostic-outbox",target)==ticket)
        check(restarted.acknowledgeNotification("desktop",delivery.getString("id"),bindings))
        check(log.readTrace(origin).length()==events.length()) { "Subscription or acknowledgement retries must not duplicate publication facts" }
        for(index in 0 until events.length()) {
            val event=events.getJSONObject(index)
            if(event.getString("eventType") !in setOf("task.state.persisted","tool.receipt.persisted","notification.subscription.bound","notification.published","notification.acknowledged")) continue
            val request=JSONObject().put("eventType",event.getString("eventType")).put("eventId",event.getString("eventId"))
                .put("businessRefs",event.getJSONObject("businessRefs"))
                .put("data",JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8)))
            check(restarted.diagnosticEvidence(request).getBoolean("verified")) { "Business readback failed: "+request }
            if(event.getString("eventType")=="tool.receipt.persisted") {
                check(!request.getJSONObject("data").getString("text").contains("private-outbox-credential"))
                request.getJSONObject("businessRefs").put("operationId","wrong-operation")
                check(!restarted.diagnosticEvidence(request).getBoolean("verified"))
            }
        }
        val failAfterAppend=ChiefTickets(folder,diagnostics={log},deliverDiagnostic={recorder,prepared ->
            recorder.publish(prepared)
            throw IOException("simulated exit after append and before outbox acknowledgement")
        })
        failAfterAppend.update(ticket) { it.put("phase","追加核验完成") }
        val published=log.readTrace(origin).length()
        check(JSONObject(db.transaction { it.rows("SELECT body FROM ticket WHERE id=?",ticket).single().single() })
            .getJSONObject("_diagnosticPending").length()>0)
        ChiefTickets(folder,diagnostics={log})
        check(log.readTrace(origin).length()==published) { "Restart must not duplicate a published but unacknowledged event" }
        check(db.transaction { it.rows("PRAGMA user_version").single().single() }=="1")
        val finalBody=db.transaction { it.rows("SELECT body FROM ticket WHERE id=?",ticket).single().single() }
        check(!JSONObject(finalBody).has("_diagnosticPending"))
        check(runCatching { restarted.update(ticket) { it.put("phase","uncommitted");throw IOException("rollback") } }.isFailure)
        check(db.transaction { it.rows("SELECT body FROM ticket WHERE id=?",ticket).single().single() }==finalBody)
        println("PASS Chief diagnostic outbox commit, restart delivery, identity deduplication, rollback and independent business readback")
    }
    verifyChiefDiagnosticProjection(temp)
    verifyChiefDiagnosticOwnership(temp)
}
