package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.plugin.standard.cards.tools.workspace.WorkspaceCardTools


import com.mindtravel.reduction.plugin.harness.shared.WorkspaceCardExchange

import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.standard.cards.CardRepository
import com.mindtravel.reduction.data.storage.library.PersonalStore
import com.mindtravel.reduction.data.sync.PersonalWire
import org.json.JSONObject
import java.io.File

/** Exercises the same tool factory, receipt, publication and wire encoder used by the running desktop. */
internal fun verifyChiefCardExchange(temp: File) {
    val directory = File(temp, "exchange-personal")
    val localStore = PersonalStore(JdbcLedger(File(directory, "personal.sqlite3")))
    val personal = CardRepository(localStore, directory)
    val scope = File(temp, "project-for-exchange").apply { mkdirs() }
    val resultDir = File(temp, "saved-work-product")
    File(scope, "private-workspace-file").writeText("WORKSPACE_TEST_MARKER")
    val work = WorkspaceCardTools(DesktopRuntime.company, File(temp, "isolated-tickets"), CardSources(File(temp,"empty-mounts.json")))
    val staff = work.forWorkspace(AppSettings(), "demo", scope)
    val ticket = JSONObject().put("privateNote", "CHIEF_TICKET_TEST_MARKER")
    localStore.transaction { setMeta("pair:auth", "DEVICE_CREDENTIAL_TEST_MARKER") }
    personal.create("同名资料", "未交给工作区的个人资料")
    val result = staff.execute(JSONObject().put("card","同名资料").put("do",JSONObject().put("create","需要发布的内容")).toString()) { before, card ->
        CardDeliveries.record(resultDir, ticket, before, card)
    }
    val id = JSONObject(result).getString("id")
    val listed = JSONObject(staff.execute(JSONObject().put("card",id).put("do",JSONObject().put("source",true)).toString()))
    check("需要发布的内容" in listed.getString("source"))
    check("未交给" !in listed.getString("source"))
    val unpublished = PersonalWire.encode(localStore.snapshot()).toString()
    check("需要发布的内容" !in unpublished)
    check(localStore.cards().single().document == "未交给工作区的个人资料")
    val receipt = CardDeliveries.list(ticket).getJSONObject(0)
    check(!receipt.has("href"))
    val revision = receipt.getString("packageRevision")
    val saved = WorkspaceCardExchange.publish(resultDir,"CHIEF_TICKET_TEST_MARKER",revision,localStore)
    check(saved == WorkspaceCardExchange.publish(resultDir,"CHIEF_TICKET_TEST_MARKER",revision,localStore))
    val synced = PersonalWire.encode(localStore.snapshot())
    val decoded = PersonalWire.decode(synced)
    check(decoded == localStore.snapshot())
    check(decoded.cards.size == 2)
    val encoded = synced.toString()
    check("需要发布的内容" in encoded)
    for (forbidden in listOf("CHIEF_TICKET_TEST_MARKER", "WORKSPACE_TEST_MARKER", "DEVICE_CREDENTIAL_TEST_MARKER"))
        check(forbidden !in encoded)
    check(resultDir.renameTo(File(temp, "moved-work-product")))
    check("需要发布的内容" in checkNotNull(personal.read(saved.value)))
}
