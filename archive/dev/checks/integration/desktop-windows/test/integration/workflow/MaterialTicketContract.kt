package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.data.storage.JdbcLedger

import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

internal fun verifyMaterialTicketReuse(temp: File) {
    val folder = File(temp, "material-tickets").apply { mkdirs() }
    val store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    val ledger = JdbcLedger(File(folder, "tickets.sqlite3"))
    fun submit(intent: String, memo: String, file: String = "source"): String {
        val body = JSONObject().put("project","fixture")
            .put("sources",JSONArray().put(JSONObject().put("path","note.txt").put("sha256",file)))
            .put("materials",JSONArray().put(JSONObject().put("kind","memo").put("key","selected").put("sha256",memo)))
        return store.submit(UUID.randomUUID().toString(), intent, body)
    }
    fun submitFile(intent: String, hash: String, request: String = UUID.randomUUID().toString()): String {
        val source = JSONObject().put("path","note.txt").put("sha256",hash)
        return store.submit(request,intent,JSONObject().put("project","fixture").put("sources",JSONArray().put(source)))
    }
    val request = UUID.randomUUID().toString()
    val first = submitFile("files-only","v1",request)
    check(submitFile("files-only","v1") == first)
    val changedFile = submitFile("files-only","v2")
    check(changedFile != first) { "A new file snapshot was merged into unfinished work on old bytes" }
    check(submitFile("files-only","v2",request) == first) { "Replaying an existing request changed its receipt" }
    ledger.transaction { db ->
        db.execute("UPDATE ticket SET status='done',body=json_set(body,'$.status','done') WHERE id=?",first)
    }
    check(submitFile("files-only","v1") == first) { "Repeated submission dispatched a second worker for a delivered file snapshot" }
    check(submitFile("files-only","v2") == changedFile)

    val original = submit("selected-material","first")
    check(submit("selected-material","first") == original)
    val changedMaterial = submit("selected-material","second")
    check(changedMaterial != original && submit("selected-material","second") == changedMaterial)
    check(submit("selected-material","first","updated source") !in setOf(original,changedMaterial))
    ledger.transaction { db ->
        db.execute("UPDATE ticket SET status='done',body=json_set(body,'$.status','done') WHERE id=?",original)
    }
    check(submit("selected-material","first") == original)
}
