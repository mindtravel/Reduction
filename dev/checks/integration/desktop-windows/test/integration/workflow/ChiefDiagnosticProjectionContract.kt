package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.app.desktop.DesktopRuntime


import com.mindtravel.reduction.legacy.host.LegacyOrderEvidence
import com.mindtravel.reduction.legacy.host.PersonalMaterials
import com.mindtravel.reduction.legacy.host.TicketContext
import com.mindtravel.reduction.legacy.host.ChiefTickets
import com.mindtravel.reduction.legacy.host.ChiefContext

import com.mindtravel.reduction.legacy.node.orders.WorkOrders

import com.mindtravel.reduction.harness.materials.SelectedPersonalCards
import com.mindtravel.reduction.core.journal.JdbcLedger
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.legacy.core.tools.AgentWorkflow
import com.mindtravel.reduction.standard.tasks.MemoStore
import com.mindtravel.reduction.personal.PersonalStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** Private receipt storage survives, while public ticket and real model-input projections omit it. */
internal fun verifyChiefDiagnosticProjection(temp: File) {
    val root=File(temp,"chief-diagnostic-projection").apply { mkdirs() }
    val folder=File(root,"office")
    val store=com.mindtravel.reduction.app.desktop.ChiefTickets(folder,diagnostics={null})
    val id=store.submit(UUID.randomUUID().toString(),"projection",JSONObject().put("project","projection")
        .put("root",root.canonicalPath).put("goal","Public work remains readable").put("sources",JSONArray()))
    val names=listOf("_diagnosticPending","_diagnosticSequence","_diagnosticExecutionReturns","_notificationClosures",
        "_notificationMirrorBindings","_notificationMirrorClosures","_taskReuseReceipts")
    val marker="INTERNAL_RECEIPT_ONLY"
    val privateValues=JSONObject()
    for(name in names) privateValues.put(name,if(name=="_diagnosticSequence") 7 else JSONObject().put("fixture",marker))
    fun projected(value:JSONObject,where:String) {
        check(names.none(value::has)) { "$where exposed private receipt keys" }
        check(!value.toString().contains(marker)) { "$where exposed a private receipt through another field" }
        check(value.getString("goal")=="Public work remains readable")
    }
    // Opaque/private payloads need not be decoded to apply the boundary. Delivery is disabled only in this fixture.
    val updated=store.update(id) { ticket -> for(name in names) ticket.put(name,privateValues.get(name)) }
    projected(updated,"update")
    projected(store.detail(id),"detail")
    projected(store.detail(id,includeCardReferences=true),"detail with card references")
    val claimed=requireNotNull(store.claim("projection"))
    projected(claimed,"claim")
    val sql=JdbcLedger(File(folder,"tickets.sqlite3"))
    val raw=JSONObject(sql.transaction { it.rows("SELECT body FROM ticket WHERE id=?",id).single().single() })
    for(name in names) check(raw.get(name).toString()==privateValues.get(name).toString()) { "Projection deleted private storage: $name" }

    val personal=PersonalStore(JdbcLedger(File(root,"personal.sqlite3")))
    val materials=PersonalMaterials(File(root,"materials"),SelectedPersonalCards(personal),PersonalLog(File(root,"personal-log")),
        File(root,"replays"),MemoStore(personal)) { root.canonicalPath }
    val documents=ChiefContext(claimed,store,com.mindtravel.reduction.app.desktop.WorkOrders(File(root,"orders.sqlite3")),materials,
        com.mindtravel.reduction.app.desktop.LegacyOrderEvidence(testAgentRuns(File(root,"runs.sqlite3")),AgentWorkflow(), DesktopRuntime.company),
        { _,_->emptyList() },{ JSONObject().put("items",JSONArray()).put("total",0) })
    val prompt=documents.plan(com.mindtravel.reduction.app.desktop.TicketContext(1000))
    check(prompt.getString("goal")=="Public work remains readable")
    check(names.none { prompt.toString().contains(it) } && !prompt.toString().contains(marker)) {
        "The production Chief model projection exposed private diagnostic receipts"
    }
    val after=JSONObject(sql.transaction { it.rows("SELECT body FROM ticket WHERE id=?",id).single().single() })
    for(name in names) check(after.get(name).toString()==privateValues.get(name).toString())
    println("PASS private Chief receipts remain in SQL and are absent from detail/update/claim and model input projections")
}
