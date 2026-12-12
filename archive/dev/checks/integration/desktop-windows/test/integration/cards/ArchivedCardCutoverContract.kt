package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets

import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

internal fun verifyArchivedCardCutover(temp: File) {
    val folder = File(temp,"archive-cutover")
    val store = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder)
    val project = "fixture"
    val title = "历史/不能用当前维护稿替代"
    val id = store.submit(UUID.randomUUID().toString(),"archived",JSONObject().put("project",project)
        .put("root","fixture").put("goal","archive").put("sources",JSONArray()))
    val ticket = store.detail(id)
    val content = "字".repeat(3999)+"🌠<script>archived text only</script>"
    val sha = StaffDeliveries.digest(content.toByteArray())
    val work = File(folder,"work/"+StaffDeliveries.digest(project.toByteArray()).take(20)+"/"+id)
    val original = File(File(work,"cards").apply { mkdirs() },sha).apply { writeText(content) }
    val key = "archive-" + StaffDeliveries.digest((id + title + sha).toByteArray())
    val saved = JSONObject().put("id",key).put("archiveKey",title).put("archiveState","verified")
        .put("title",title).put("sha256",sha).put("href","#card=old-title").put("callId","historic-call")
    ticket.put("deliveredCards",JSONObject().put(title,saved))
    val stamp = ticket.getLong("updated")
    val db = JdbcLedger(File(folder,"tickets.sqlite3"))
    db.transaction { sql ->
        sql.execute("UPDATE ticket SET body=? WHERE id=?",ticket.toString(),id)
    }
    val migrated = com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder).detail(id)
    check(migrated.getLong("updated") == stamp)
    val listed = CardDeliveries.list(migrated).getJSONObject(0)
    check(listed.getString("archiveState") == "verified" && !listed.has("packageRevision"))
    check(listed.getString("callId") == "historic-call" && listed.getString("href") == "#card=old-title")
    check(listed.getString("id") == key)
    check(key.startsWith("archive-") && key != title && listed.getString("archiveKey") == title)
    check(CardDeliveries.listed(migrated, title) == null)
    val args = JSONObject().put("deliveryCard",key).put("revision",sha).put("cardPage",0)
    val first = CardDeliveries.page(work,migrated,args)
    val second = CardDeliveries.page(work,migrated,args.put("cardPage",first.getInt("nextPage")))
    check(first.getString("document")+second.getString("document") == content && !second.has("nextPage"))
    check(CardDeliveries.list(com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder).detail(id)).getJSONObject(0).getString("id") == key)
    original.writeText("later personal version")
    check(runCatching { CardDeliveries.page(work,migrated,args.put("cardPage",0)) }.isFailure)
    val before = db.transaction { it.rows("SELECT body FROM ticket WHERE id=?",id).single().single() }
    val unsupported = JSONObject(before)
    unsupported.getJSONObject("deliveredCards").getJSONObject(title).remove("id")
    db.transaction { it.execute("UPDATE ticket SET body=? WHERE id=?",unsupported.toString(),id) }
    check(runCatching { com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder) }.isFailure)
    check(db.transaction { it.rows("SELECT body FROM ticket WHERE id=?",id).single().single() } == unsupported.toString())
    db.transaction { it.execute("UPDATE ticket SET body=? WHERE id=?",before,id) }
    check(com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder).detail(id).toString() == before)
    println("PASS explicit archive identities, checksum verification and non-mutating rejection of old delivery records")
}
