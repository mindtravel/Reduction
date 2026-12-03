package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.diagnostics.DiagnosticVerifier
import com.mindtravel.reduction.plugin.standard.chat.history.HistoryRepository
import com.mindtravel.reduction.data.storage.library.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.security.MessageDigest

/** Real business stores prove publication-set coverage and legitimate supersession without fake ACKs. */
internal fun verifyChiefNotificationDiagnosticSet(temp: File) {
    val root=File(temp,"chief-notification-diagnostic-set").apply { mkdirs() }
    DiagnosticLog(File(root,"diagnostics"),"notification-set-contract").use { log ->
        val history=HistoryRepository(PersonalStore(JdbcLedger(File(root,"personal.sqlite3"))),File(root,"checkpoint")) { log }
        val writer=history.load { }
        val entries=mutableListOf<HistoryRepository.Entry>()
        val receipts=linkedSetOf<String>()
        val office=File(root,"office")
        val store=com.mindtravel.reduction.app.desktophost.host.ChiefTickets(office,diagnostics={log})
        val business=JdbcLedger(File(office,"tickets.sqlite3"))
        val bindings=JSONArray().put(JSONObject().put("project","fixture").put("root",root.canonicalPath))
        var time=System.currentTimeMillis()
        data class Origin(val id:String,val at:Long,val source:String,val context:DiagnosticSpan)
        fun observe(label:String,source:String="desktop"):Origin {
            val id=UUID.randomUUID().toString()
            val at=++time
            val context=log.span(id,"conversation",JSONObject().put("conversationId",history.diagnosticConversationId())
                .put("originMessageId",id).put("messageId",id).put("notificationSource",source))
            context.event("trace.started",JSONObject().put("profile","text_chat").put("profileVersion",2)
                .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)
                    .put("modelExpected",false).put("speechExpected",false)))
            val input=context.child("conversation.input",JSONObject().put("inputAttemptId",UUID.randomUUID().toString()).put("messageId",id))
            input.event("conversation.input.submitted",JSONObject().put("raw",label).put("shown",label).put("attachments",JSONArray()))
            entries+=HistoryRepository.Entry(id,"user",label,at)
            val fact=input.prepare("conversation.input.persisted",JSONObject().put("text",label).put("messageId",id).put("attachments",JSONArray()),"ok")
            check(writer.save(HistoryRepository.Snapshot(entries.toList(),0,receipts.toSet()),false,listOf(fact))==HistoryRepository.SaveResult.SAVED)
            return Origin(id,at,source,context)
        }
        fun submit(origin:Origin,label:String)=store.submit(UUID.randomUUID().toString(),label,
            JSONObject().put("project","fixture").put("root",root.canonicalPath).put("goal",label).put("sources",JSONArray())
                .put("inputRevision",StaffDeliveries.digest(label.toByteArray())),
            ChiefNotificationTarget(origin.source,"turn-"+origin.id,origin.id,origin.at))
        fun run(ticket:String,state:String,result:String,beforeCommit:(JSONObject)->Unit={}):Int {
            val claimed=requireNotNull(store.claim("fixture"));check(claimed.getString("id")==ticket)
            val epoch=claimed.getInt("epoch")
            store.update(ticket) {
                beforeCommit(it)
                it.put("status",state).put("phase",if(state=="done") "已交付" else "等待补充").put("result",result)
                if(state=="paused")it.put("error","fixture waiting")
            }
            store.executionReturned(ticket,epoch)
            return epoch
        }
        fun pending(source:String="desktop")=store.pendingNotifications(source,bindings).objects()
        fun receive(origin:Origin,notification:JSONObject,ackRecipient:String=origin.source,counterpart:String?=null) {
            check(notification.getString("originMessageId")==origin.id)
            check(notification.getString("recipientSource")==origin.source)
            val delivery=notification.getString("id")
            val refs=JSONObject().put("deliveryId",delivery).put("targetSource",notification.getString("targetSource"))
                .put("recipientSource",notification.getString("recipientSource")).put("source",notification.getString("recipientSource"))
                .put("subscriptionId",notification.getString("subscriptionId")).put("ticket",notification.getString("ticket"))
                .put("revision",notification.getString("revision"))
            val received=origin.context.child("notification",refs)
            received.event("notification.received",notification)
            val message="chief-result-"+delivery
            val at=++time
            val content=notification.getString("summary")
            val commit=received.child("conversation.commit",JSONObject().put("messageId",message))
            val prepared=commit.prepare("conversation.delivery.persisted",JSONObject().put("messageId",message).put("content",content).put("at",at),"ok")
            entries+=HistoryRepository.Entry(message,"assistant",content,at)
            receipts+=message
            check(writer.save(HistoryRepository.Snapshot(entries.toList(),0,receipts.toSet()),false,listOf(prepared))==HistoryRepository.SaveResult.SAVED)
            check(store.acknowledgeNotification(ackRecipient,delivery,bindings,counterpart))
        }
        fun readback(request:JSONObject):JSONObject {
            val personal=history.diagnosticEvidence(request)
            return if(personal.optBoolean("verified"))personal else store.diagnosticEvidence(request)
        }
        fun report(origin:Origin)=log.verifyTrace(origin.id,::readback)
        fun rows(origin:Origin)=log.readTrace(origin.id).objects()
        fun payload(event:JSONObject)=JSONObject(log.readEvidence(event.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        fun request(event:JSONObject)=JSONObject().put("eventType",event.getString("eventType")).put("eventId",event.getString("eventId"))
            .put("businessRefs",JSONObject(event.getJSONObject("businessRefs").toString())).put("data",payload(event))
            .put("dataRef",event.getJSONObject("dataRef"))

        val multiple=observe("two independent publications from one action")
        val a=submit(multiple,"publication A");run(a,"done","result A")
        val b=submit(multiple,"publication B");run(b,"done","result B")
        val publications=pending().filter { it.getString("originMessageId")==multiple.id }.associateBy { it.getString("ticket") }
        check(publications.size==2)
        receive(multiple,publications.getValue(a))
        val missingB=report(multiple)
        check(!missingB.getBoolean("complete")) { "Unreceived publication B must remain an obligation" }
        check(missingB.getJSONArray("gaps").toString().contains(publications.getValue(b).getString("id"))) { missingB.toString(2) }
        receive(multiple,publications.getValue(b))
        val both=report(multiple)
        check(both.getBoolean("complete")) { both.toString(2) }

        val replaced=observe("a newer authoritative notification supersedes its earlier version")
        val ticket=submit(replaced,"supersede old pending notice")
        run(ticket,"paused","first pending result")
        val old=pending().single { it.getString("originMessageId")==replaced.id }
        store.update(ticket) { it.put("status","queued").put("phase","继续执行").remove("error") }
        run(ticket,"done","final replacement result")
        val newer=pending().single { it.getString("originMessageId")==replaced.id }
        check(old.getString("id")!=newer.getString("id"))
        check(business.transaction { it.rows("SELECT acknowledged FROM chief_notification_delivery WHERE id=?",old.getString("id")).single().single() }=="0")
        val closed=rows(replaced).single { it.getString("eventType")=="notification.closed" }
        check(payload(closed).getString("successorDeliveryId")==newer.getString("id"))
        check(store.diagnosticEvidence(request(closed)).getBoolean("verified"))
        val forged=request(closed)
        forged.getJSONObject("data").put("successorDeliveryId",publications.getValue(a).getString("id"))
        check(!store.diagnosticEvidence(forged).getBoolean("verified")) { "Another subscription cannot close this delivery" }
        receive(replaced,newer)
        val superseded=report(replaced)
        check(superseded.getBoolean("complete")) { superseded.toString(2) }
        val snapshot=log.readTraceReport(replaced.id)
        snapshot.put("events",JSONArray(snapshot.getJSONArray("events").objects().filter { it.getString("eventType")!="notification.closed" }))
        check(!DiagnosticVerifier(log).verifySnapshot(snapshot,::readback).getBoolean("complete")) { "Business suppression alone cannot silently erase a missing closure event" }

        val phone=observe("a counterpart seen receipt is not the owner's ACK","phone/fixture")
        val phoneTicket=submit(phone,"phone target")
        run(phoneTicket,"done","phone result")
        val phoneNotice=pending(phone.source).single { it.getString("originMessageId")==phone.id }
        receive(phone,phoneNotice,ackRecipient="desktop",counterpart=phone.source)
        check(business.transaction { it.rows("SELECT acknowledged FROM chief_notification_delivery WHERE id=?",phoneNotice.getString("id")).single().single() }=="0")
        val mirror=rows(phone).single { it.getString("eventType")=="notification.mirror.acknowledged" }
        check(store.diagnosticEvidence(request(mirror)).getBoolean("verified"))
        val forgedOwner=request(mirror).put("eventType","notification.acknowledged")
        check(!store.diagnosticEvidence(forgedOwner).getBoolean("verified"))
        check(!report(phone).getBoolean("complete")) { "Counterpart seen must not satisfy the phone owner's delivery" }
        check(store.acknowledgeNotification(phone.source,phoneNotice.getString("id"),bindings))
        val owner=report(phone)
        check(owner.getBoolean("complete")) { owner.toString(2) }
        val oldOrigin=observe("an earlier delivery intentionally remains unseen")
        val oldLabel="reuse one frozen report and card"
        val oldTicket=submit(oldOrigin,oldLabel)
        val work=File(office,"work/"+StaffDeliveries.digest("fixture".toByteArray()).take(20)+"/"+oldTicket)
        val cardId=UUID.randomUUID().toString()
        run(oldTicket,"done","frozen original result") { ticket ->
            CardDeliveries.record(work,ticket,cardId,CardSnapshot("fixture/reused","<p>Immutable reused output</p>",cardId,"",emptyList()) {
                error("No attachment was declared")
            })
        }
        val oldNotice=pending().single { it.getString("originMessageId")==oldOrigin.id }
        check(!report(oldOrigin).getBoolean("complete"))
        fun hashes(folder:File)=folder.walkTopDown().filter(File::isFile).associate { it.relativeTo(folder).path to
            MessageDigest.getInstance("SHA-256").digest(it.readBytes()).joinToString("") { byte -> "%02x".format(byte) } }
        val oldTraceFolder=File(log.storageDirectory,"traces/"+oldOrigin.id)
        val oldTraceBytes=hashes(oldTraceFolder)
        val oldArtifactBytes=hashes(work)
        val businessCounts=business.transaction { sql -> listOf("ticket","workspace_call","chief_report").map { table ->
            sql.rows("SELECT count(*) FROM "+table).single().single()
        } }
        val current=observe("read the already completed report without another execution")
        val reused=submit(current,oldLabel)
        check(reused==oldTicket)
        check(store.claim("fixture")==null)
        val currentNotice=pending().single { it.getString("originMessageId")==current.id }
        receive(current,currentNotice)
        val reusedRows=rows(current)
        check(reusedRows.none { it.getString("eventType") in setOf("task.accepted","task.started","model.request") })
        val reuse=reusedRows.single { it.getString("eventType")=="task.reused" }
        check(payload(reuse).getString("originalTraceId")==oldOrigin.id)
        check(payload(reuse).getString("sourceExecution")=="referenced")
        check(payload(reuse).getJSONArray("artifacts").length()==1)
        check(store.diagnosticEvidence(request(reuse)).getBoolean("verified"))
        val currentReport=report(current)
        check(currentReport.getBoolean("complete")) { currentReport.toString(2) }
        check(hashes(oldTraceFolder)==oldTraceBytes)
        check(hashes(work)==oldArtifactBytes)
        check(business.transaction { sql -> listOf("ticket","workspace_call","chief_report").map { table ->
            sql.rows("SELECT count(*) FROM "+table).single().single()
        } }==businessCounts)
        check(business.transaction { it.rows("SELECT acknowledged FROM chief_notification_delivery WHERE id=?",oldNotice.getString("id")).single().single() }=="0")

        val mirrorOrigin=observe("replace a received mirror with an explicitly bound local subscription")
        val mirrorPhone="phone/mirror-source"
        val mirrorRequest=UUID.randomUUID().toString()
        val mirrorIntent="mirror replacement"
        val mirrorTicket=store.submit(mirrorRequest,mirrorIntent,JSONObject().put("project","fixture").put("root",root.canonicalPath)
            .put("goal",mirrorIntent).put("sources",JSONArray()),ChiefNotificationTarget(mirrorPhone,"phone-turn",mirrorOrigin.id,mirrorOrigin.at))
        run(mirrorTicket,"done","one report delivered by a new owner subscription")
        val mirrorNotice=store.pendingNotifications("desktop",bindings,mirrorPhone).objects().single { it.getString("originMessageId")==mirrorOrigin.id }
        check(mirrorNotice.getString("targetSource")==mirrorPhone && mirrorNotice.getString("recipientSource")=="desktop")
        val mirrorRefs=JSONObject().put("deliveryId",mirrorNotice.getString("id")).put("targetSource",mirrorPhone)
            .put("recipientSource","desktop").put("source","desktop").put("subscriptionId",mirrorNotice.getString("subscriptionId"))
            .put("ticket",mirrorTicket).put("revision",mirrorNotice.getString("revision"))
        mirrorOrigin.context.child("notification.mirror",mirrorRefs).event("notification.received",mirrorNotice)
        check(!report(mirrorOrigin).getBoolean("complete"))
        check(store.existing(mirrorRequest,mirrorIntent,ChiefNotificationTarget("desktop","desktop-turn",mirrorOrigin.id,mirrorOrigin.at))==mirrorTicket)
        val localNotice=pending().single { it.getString("originMessageId")==mirrorOrigin.id }
        check(localNotice.getString("id")!=mirrorNotice.getString("id"))
        receive(mirrorOrigin,localNotice)
        val mirrorClosure=rows(mirrorOrigin).single { it.getString("eventType")=="notification.mirror.closed" }
        check(payload(mirrorClosure).getString("successorDeliveryId")==localNotice.getString("id"))
        check(store.diagnosticEvidence(request(mirrorClosure)).getBoolean("verified"))
        check(!store.diagnosticEvidence(request(mirrorClosure).put("eventType","notification.closed")).getBoolean("verified"))
        check(business.transaction { it.rows("SELECT acknowledged FROM chief_notification_delivery WHERE id=?",mirrorNotice.getString("id")).single().single() }=="0")
        val localReport=report(mirrorOrigin)
        check(localReport.getBoolean("complete")) { localReport.toString(2) }
        val ownerScope=JSONObject(log.readTraceReport(mirrorOrigin.id).toString())
        ownerScope.getJSONArray("events").getJSONObject(0).getJSONObject("businessRefs").put("notificationSource",mirrorPhone)
        val ownerStillPending=DiagnosticVerifier(log).verifySnapshot(ownerScope,::readback)
        check(!ownerStillPending.getBoolean("complete"))
        check(ownerStillPending.getJSONArray("gaps").toString().contains(mirrorNotice.getString("id"))) { ownerStillPending.toString(2) }
        println("PASS published delivery set, durable History receipts, authoritative supersession, referenced task reuse, mirror replacement and owner ACK isolation")
    }
}
