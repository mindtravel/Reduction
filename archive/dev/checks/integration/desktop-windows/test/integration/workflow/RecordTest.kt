package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.CallDisposition
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.WorkspaceActor
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID

/** 验证诊断记录与已提交业务一致，并覆盖中断补送、重复确认和事务回滚。 */
internal fun verifyRecords(temp: File) {
    val root=File(temp,"chief-diagnostic-outbox").apply { mkdirs() }
    val folder=File(root,"office")
    DiagnosticLog(File(root,"diagnostics"),"outbox-contract").use { log ->
        val origin=UUID.randomUUID().toString()
        val conversation=UUID.randomUUID().toString()
        val trace=log.span(origin,"conversation",JSONObject().put("conversationId",conversation).put("originMessageId",origin).put("notificationSource","desktop"))
        trace.registerSecrets("private-outbox-credential")
        trace.event("trace.started",JSONObject().put("profile","text_chat").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false).put("modelExpected",false)))
        val store=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder,diagnostics={log},deliverDiagnostic={_,_->null})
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
        fun readTicketBody(): String = db.transaction {
            it.rows("SELECT body FROM ticket WHERE id=?",ticket).single().single()
        }
        val before=readTicketBody()
        check(JSONObject(before).getJSONObject("_diagnosticPending").length()>=5)
        check(!before.contains("private-outbox-credential"))
        check(log.readTrace(origin).length()==1) { "Diagnostic delivery must remain pending after the committed business operations" }
        check(store.calls(ticket).getJSONObject(0).getString("status")=="ok")
        check(!store.detail(ticket).has("_diagnosticPending"))
        val restarted=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder,diagnostics={log})
        check(!JSONObject(readTicketBody()).has("_diagnosticPending"))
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
        fun readPublishedEvents(): List<JSONObject> = log.readTrace(origin).let { rows ->
            (0 until rows.length()).map { rows.getJSONObject(it) }
        }
        fun readPendingEvents(): List<JSONObject> = JSONObject(readTicketBody()).optJSONObject("_diagnosticPending")?.let { pending ->
            pending.keys().asSequence().map { pending.getJSONObject(it) }.toList()
        }.orEmpty()
        fun readDiagnosticFacts(event: JSONObject) = JSONObject().apply {
            for (key in listOf("schemaVersion","contractVersion","eventId","eventType","traceId","spanId",
                "parentSpanId","links","component","businessRefs","outcome","atUtc","dataRef"))
                put(key,event.get(key))
            put("data",JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8)))
        }
        // 先恢复并逐项核对身份与内容，再次重启确认日志不再变化。
        fun verifyRecovery(label: String) {
            val publishedBeforeRestart=readPublishedEvents()
            val pendingBeforeRestart=readPendingEvents()
            check(pendingBeforeRestart.isNotEmpty()) { "$label: the fault must leave a durable outbox" }
            val committedEvents=(publishedBeforeRestart+pendingBeforeRestart).groupBy { it.getString("eventId") }
            val expectedFacts=committedEvents.mapValues { (id,versions) ->
                val original=readDiagnosticFacts(versions.first())
                check(versions.all { readDiagnosticFacts(it).similar(original) }) { "$label: conflicting prepared facts for $id" }
                original
            }
            com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder,diagnostics={log})
            val recovered=readPublishedEvents()
            val recoveredById=recovered.groupBy { it.getString("eventId") }
            // Every committed identity is delivered once, with its original facts.
            check(recoveredById.keys==expectedFacts.keys) {
                "$label: recovery must publish exactly the committed facts; missing=${expectedFacts.keys-recoveredById.keys}, unexpected=${recoveredById.keys-expectedFacts.keys}"
            }
            for ((id,versions) in recoveredById) {
                check(versions.size==1) { "$label: restart duplicated event $id (${versions.size} copies)" }
                check(readDiagnosticFacts(versions.single()).similar(expectedFacts.getValue(id))) { "$label: recovery changed facts or business references for $id" }
            }
            // Existing log records stay intact, and successful delivery clears the outbox.
            for (event in publishedBeforeRestart) check(event.similar(recoveredById.getValue(event.getString("eventId")).single())) {
                "$label: recovery rewrote an already published event"
            }
            check(readPendingEvents().isEmpty()) { "$label: recovery did not acknowledge the durable outbox" }
            val recoveredTrace=log.readTrace(origin)
            com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder,diagnostics={log})
            check(log.readTrace(origin).similar(recoveredTrace)) { "$label: another restart changed the recovered trace" }
            check(readPendingEvents().isEmpty())
        }

        // One business update queues both a state fact and a new report notification. A crash
        // after the first append must replay that identity AND deliver the still-unpublished fact.
        var firstAppendedEventId: String? = null
        val failAfterFirstAppend=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder,diagnostics={log},deliverDiagnostic={recorder,prepared ->
            check(firstAppendedEventId==null) { "The simulated first-append crash must stop this drain" }
            check(recorder.publish(prepared)!=null)
            firstAppendedEventId=prepared.getString("eventId")
            throw IOException("simulated exit after first append and before outbox acknowledgement")
        })
        failAfterFirstAppend.update(ticket) { it.put("phase","首条写入后核验") }
        val firstPublishedIds=readPublishedEvents().map { it.getString("eventId") }.toSet()
        check(firstAppendedEventId!=null && readPendingEvents().any { it.getString("eventId")==firstAppendedEventId })
        check(readPublishedEvents().count { it.getString("eventId")==firstAppendedEventId }==1)
        check(readPendingEvents().any { it.getString("eventId") !in firstPublishedIds }) {
            "First-append fixture must also leave an event that has never been published"
        }
        verifyRecovery("first append / DL02-DL03")

        var lastAppendedEventId: String? = null
        var appendCount=0
        val failAfterLastAppend=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder,diagnostics={log},deliverDiagnostic={recorder,prepared ->
            val result=checkNotNull(recorder.publish(prepared))
            appendCount++
            if(readPendingEvents().size==1) {
                lastAppendedEventId=prepared.getString("eventId")
                throw IOException("simulated exit after last append and before outbox acknowledgement")
            }
            result
        })
        failAfterLastAppend.update(ticket) { it.put("phase","末条写入后核验") }
        check(appendCount>1 && lastAppendedEventId!=null)
        check(readPendingEvents().single().getString("eventId")==lastAppendedEventId)
        check(readPublishedEvents().count { it.getString("eventId")==lastAppendedEventId }==1)
        val fullyPublishedCount=readPublishedEvents().size
        verifyRecovery("last append / DL02-DL03")
        check(readPublishedEvents().size==fullyPublishedCount) { "A fully published batch must not grow during recovery" }

        // Superseding the user-facing notification does not erase its committed diagnostic fact.
        val deferred=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder,diagnostics={log},deliverDiagnostic={_,_->null})
        deferred.update(ticket) { it.put("phase","待投递版本一") }
        val olderNotice=deferred.pendingNotifications("desktop",bindings).getJSONObject(0)
        deferred.update(ticket) { it.put("phase","待投递版本二") }
        val latestNotices=deferred.pendingNotifications("desktop",bindings)
        check(latestNotices.length()==1)
        val latestNotice=latestNotices.getJSONObject(0)
        check(olderNotice.getString("id")!=latestNotice.getString("id"))
        check(olderNotice.getString("revision")!=latestNotice.getString("revision"))
        val pendingPublications=readPendingEvents().filter { it.getString("eventType")=="notification.published" }
        check(pendingPublications.map { it.getJSONObject("businessRefs").getString("deliveryId") }.toSet()==
            setOf(olderNotice.getString("id"),latestNotice.getString("id")))
        val publishedIdsBeforeDeferredRecovery=readPublishedEvents().map { it.getString("eventId") }.toSet()
        check(pendingPublications.all { it.getString("eventId") !in publishedIdsBeforeDeferredRecovery })
        verifyRecovery("superseded pending publication / DL02-DL03")
        check(db.transaction { it.rows("PRAGMA user_version").single().single() }=="1")
        val finalBody=readTicketBody()
        check(!JSONObject(finalBody).has("_diagnosticPending"))
        check(runCatching { restarted.update(ticket) { it.put("phase","uncommitted");throw IOException("rollback") } }.isFailure)
        check(readTicketBody()==finalBody)
        println("PASS diagnostic records: lossless recovery, deduplication, unchanged facts, rollback and independent business readback")
    }
    verifyChiefDiagnosticProjection(temp)
    verifyChiefDiagnosticOwnership(temp)
}
