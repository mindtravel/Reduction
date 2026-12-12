package com.mindtravel.reduction.checks.desktopwindows.integration.cards

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotificationTarget
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefNotifications
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefReports

import com.mindtravel.reduction.data.storage.JdbcLedger
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyCardReadReferences(temp: File) {
    val db = JdbcLedger(File(temp,"read-references.sqlite3"))
    db.transaction { sql ->
        sql.execute("CREATE TABLE ticket(id TEXT PRIMARY KEY, body TEXT, status TEXT)")
        sql.execute("CREATE TABLE workspace_call(ticket TEXT,name TEXT,status TEXT,receipts TEXT)")
        // Current schema may retain an archived report whose card identities were never proved.
        sql.execute("CREATE TABLE chief_report(seq INTEGER PRIMARY KEY,ticket TEXT,project TEXT,root TEXT,revision TEXT,published INTEGER,title TEXT,status TEXT,summary TEXT,markdown TEXT,received INTEGER DEFAULT 0,card_references TEXT NOT NULL DEFAULT '[]',UNIQUE(ticket,revision))")
        sql.execute("INSERT INTO ticket VALUES('query','{}','done')")
        sql.execute("INSERT INTO chief_report VALUES(1,'query','desk','root','historical',1,'Archived','done','summary','[one](#card=one)',0,'[]')")
        ChiefReports.initialize(sql)
        fun read(revision:String) = ChiefReports.read(sql,"desk","root",JSONObject()
            .put("ticket","query").put("revision",revision).put("reportPage",0),trackReading=false)
        check(!read("historical").has("cardReferences"))
        val ticket = JSONObject().put("id","query").put("project","desk").put("root","root")
            .put("goal","Fixture").put("phase","Done").put("status","done").put("updated",2)
            .put("usePersonalCards",true).put("nodes",JSONArray()).put("result","[one](#card=one) [two](#card=two)")
        fun call(id:String,status:String) {
            val proof = JSONObject().put("kind","card_reference").put("ref",id).put("title","Fixture/"+id)
                .put("revision",StaffDeliveries.digest(id.toByteArray()))
            sql.execute("INSERT INTO workspace_call VALUES('query','card',?,?)",status,JSONArray().put(proof).toString())
        }
        call("one","ok")
        call("two","withheld_ok")
        val first = requireNotNull(ChiefReports.publish(sql,ticket))
        check(read(first.revision).getJSONArray("cardReferences").objects().map { it.getString("id") }==listOf("one"))
        ChiefNotifications.initialize(sql)
        check(ChiefNotifications.subscribe(sql,ticket,ChiefNotificationTarget("desktop","turn","message",1)))
        fun notified(): Set<String> {
            val bindings = JSONArray().put(JSONObject().put("project","desk").put("root","root"))
            return com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown.targets(
                ChiefNotifications.pending(sql,"desktop",bindings).getJSONObject(0).getString("summary"))
        }
        check(notified()==setOf("#card=one"))
        call("two","ok")
        val second = requireNotNull(ChiefReports.publish(sql,ticket))
        check(second.revision!=first.revision)
        check(ChiefNotifications.publish(sql,ticket,second))
        check(notified()==setOf("#card=one","#card=two"))
        check(read(second.revision).getJSONArray("cardReferences").length()==2)
        check(read(first.revision).getJSONArray("cardReferences").length()==1)
        check(read("historical").getString("markdown")=="[one](#card=one)" && !read("historical").has("cardReferences"))
        val workspace = requireNotNull(ChiefReports.publish(sql,ticket.put("usePersonalCards",false)))
        check(!read(workspace.revision).has("cardReferences"))
    }
}
