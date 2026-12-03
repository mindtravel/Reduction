package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.runtime.api.text.TextPages

import com.mindtravel.reduction.runtime.api.storage.LedgerSql
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal data class ChiefDelivery(val summary:String,val report:String,val question:String,val reviewSubject:String) {
    companion object {
        fun storedSummary(text:String):String = firstLine(text)

        private fun firstLine(body:String) = body.lineSequence().map(String::trim)
            .firstOrNull { it.isNotEmpty() && !it.startsWith('#') } ?: body.trim()

        fun parse(raw:String):ChiefDelivery {
            val json = JSONObject(raw)
            val report = json.getString("report").trim()
            require(report.isNotEmpty())
            val summary=(json.opt("summary") as? String)?.trim()?.takeIf { it.isNotBlank() } ?: firstLine(report)
            return ChiefDelivery(summary.take(360),report,(json.opt("question") as? String).orEmpty().trim().take(500),
                (json.opt("reviewSubject") as? String).orEmpty().trim())
        }
    }
}

internal data class WorkspaceReportEntry(val ticket:String,val goal:String,val status:String,val phase:String,val revision:String,val summary:String)
internal data class PublishedChiefReport(val revision: String, val summary: String, val cardReferences: JSONArray)

/** A report is a persistent Markdown document. Its revision remains readable after a retry. */
internal object ChiefReports {
    const val INDEX_PAGE = 12

    fun href(project: String, ticket: String, revision: String): String =
        "#chief-report=" + java.net.URLEncoder.encode(ticket, Charsets.UTF_8) +
            "&project=" + java.net.URLEncoder.encode(project, Charsets.UTF_8) + "&revision=" + revision

    fun initialize(sql:LedgerSql) {
        sql.execute("CREATE TABLE IF NOT EXISTS chief_report(seq INTEGER PRIMARY KEY, ticket TEXT NOT NULL REFERENCES ticket(id), project TEXT NOT NULL, root TEXT NOT NULL, revision TEXT NOT NULL, published INTEGER NOT NULL, title TEXT NOT NULL, status TEXT NOT NULL, summary TEXT NOT NULL, markdown TEXT NOT NULL, received INTEGER NOT NULL DEFAULT 0, card_references TEXT NOT NULL DEFAULT '[]', UNIQUE(ticket,revision))")
        sql.execute("CREATE INDEX IF NOT EXISTS chief_report_scope ON chief_report(project,root,seq)")
        sql.execute("CREATE TABLE IF NOT EXISTS chief_report_page(ticket TEXT NOT NULL, revision TEXT NOT NULL, page INTEGER NOT NULL, PRIMARY KEY(ticket,revision,page), FOREIGN KEY(ticket,revision) REFERENCES chief_report(ticket,revision))")
        sql.execute("CREATE TABLE IF NOT EXISTS chief_report_artifact(ticket TEXT NOT NULL, revision TEXT NOT NULL, id TEXT NOT NULL, path TEXT NOT NULL, sha256 TEXT NOT NULL, size INTEGER NOT NULL, source TEXT NOT NULL, card_title TEXT NOT NULL, PRIMARY KEY(ticket,revision,id), FOREIGN KEY(ticket,revision) REFERENCES chief_report(ticket,revision))")

    }

    private fun citedReads(sql: LedgerSql, ticket: JSONObject): JSONArray {
        if (!ticket.optBoolean("usePersonalCards")) return JSONArray()
        val nodes = ticket.getJSONArray("nodes").objects().filter { it.optString("status")=="done" }
        val cited = (nodes.map { it.optString("output") } + ticket.optString("result"))
            .flatMapTo(linkedSetOf()) { com.mindtravel.reduction.runtime.chat.cards.CardLinkMarkdown.targets(it) }
        if (cited.isEmpty()) return JSONArray()
        val found = linkedMapOf<String,JSONObject>()
        sql.scan("SELECT receipts FROM workspace_call WHERE ticket=? AND name='card' AND status='ok' ORDER BY rowid",ticket.getString("id")) { row ->
            for (receipt in JSONArray(row[0]).objects().filter { it.optString("kind")=="card_reference" }) {
                val id = receipt.getString("ref")
                val href = com.mindtravel.reduction.runtime.api.card.CardLinks.href(id)
                if (href in cited) found[href] = JSONObject().put("id",id).put("href",href)
                    .put("title",receipt.getString("title")).put("sha256",receipt.getString("revision"))
            }
        }
        return JSONArray(found.values.toList())
    }

    fun publish(sql:LedgerSql,t:JSONObject): PublishedChiefReport? {
        val state=t.getString("status")
        if(state !in setOf("done","paused","cancelled"))return null
        val order=t.optJSONObject("workOrder")
        val handoff=t.optJSONObject("handoff")
        val title=order?.optString("title")?.takeIf { it.isNotBlank() } ?: t.getString("goal").lineSequence().first().take(160)
        val nodes=t.getJSONArray("nodes")
        val references = citedReads(sql,t)
        val artifacts = t.optJSONObject("deliveryProgress")?.optJSONArray("fulfilled")?.objects().orEmpty()
            .filter { it.optJSONObject("receipt")?.optString("kind") in setOf("file","zip") }.map { item ->
                val receipt = item.getJSONObject("receipt")
                val cardTitle = if (receipt.optString("source") == "card") CardDeliveries.list(t).objects()
                    .singleOrNull { it.optString("id") == receipt.optString("cardId") }?.getString("title") else null
                TaskOriginals.Ref("output-" + item.getString("node") + "-" + item.getString("id"),
                    receipt.getString("ref"),"output",receipt.getString("revision"),receipt.getLong("size"),
                    cardTitle,receipt.optString("source","workspace"))
            }
        val byId=(0 until nodes.length()).associate { i->nodes.getJSONObject(i).let { it.getString("id") to it.getString("title") } }
        val report=buildString {
            fun section(label:String,value:String?) {
                if(!value.isNullOrBlank())append("\n## ").appendLine(label).appendLine().appendLine(value.trim())
            }
            append("# ").appendLine(title)
            section("用户原意",handoff?.optString("intentQuote"))
            section("交付目标",t.getString("goal"))
            section("验收条件",handoff?.optString("acceptance")?.ifBlank { null } ?: order?.optString("acceptance"))
            section("约束",handoff?.optString("constraints"))
            section("当前状态",t.optString("phase"))
            t.optJSONObject("deliveryProgress")?.takeIf { it.getJSONArray("fulfilled").length()+it.getJSONArray("missing").length()>0 }?.let { section("交付核对",StaffDeliveries.summary(it)) }
            section("主管汇报",t.optString("result"))
            if (artifacts.isNotEmpty()) section("交付文件", artifacts.joinToString("\n") { item ->
                val name = item.path.replace("\\","\\\\").replace("[","\\[").replace("]","\\]")
                val link = TaskOriginals.href(t.getString("project"),t.getString("id"),item.id,item.sha256)
                "- [" + name + "](" + link + ")"
            })
            if (references.length()>0) section("查询引用",references.objects().joinToString("\n") {
                "- " + CardDeliveries.markdownLink(it) + " · SHA-256 " + it.getString("sha256")
            })
            section("需要回答",t.optString("userQuestion"))
            section("待解决",t.optString("error"))
            val sources=t.optJSONArray("sources") ?: JSONArray()
            if(sources.length()>0)section("依据",(0 until sources.length()).joinToString("\n") { i ->
                val f=sources.getJSONObject(i)
                "- "+f.getString("path").substringAfterLast('/')+" · SHA-256 "+f.getString("sha256")
            })
            val materials=t.optJSONArray("materials") ?: JSONArray()
            val cards=CardDeliveries.list(t)
            if(cards.length()>0)section("交付卡片",(0 until cards.length()).joinToString("\n") { i ->
                val card=cards.getJSONObject(i)
                "- " + CardDeliveries.markdownLink(card) + card.optString("sha256").let { if(it.isEmpty()) "" else " · SHA-256 $it" }
            })
            if(materials.length()>0)section("选用的应用资料",(0 until materials.length()).joinToString("\n") { i ->
                val m=materials.getJSONObject(i)
                "- "+m.getString("title")+" · SHA-256 "+m.getString("sha256")
            })
            val proposals=t.optJSONArray("proposals") ?: JSONArray()
            for(i in 0 until proposals.length()){
                val p=proposals.getJSONObject(i)
                val changes=p.getJSONArray("diff")
                section("卡片整理 · "+p.getString("title"),buildString {
                    appendLine(if(p.has("receipt"))"已确认" else "待确认")
                    for(j in 0 until changes.length()){
                        val change=changes.getJSONObject(j)
                        appendLine(change.getString("reason"))
                        appendLine(change.getString("beforeStyle")+" · "+change.getString("before"))
                        appendLine(change.getString("afterStyle")+" · "+change.getString("after"))
                    }
                })
            }
            val receipts=order?.optJSONArray("evidence") ?: JSONArray()
            if(receipts.length()>0)section("已登记回执",(0 until receipts.length()).joinToString("\n\n") { receipts.getJSONObject(it).getString("note") })
            for(i in 0 until nodes.length()){
                val n=nodes.getJSONObject(i)
                val dependencies=n.getJSONArray("deps")
                section(n.getString("title"),buildString {
                    appendLine(n.getString("task"))
                    if(dependencies.length()>0)appendLine("依赖工作："+(0 until dependencies.length()).joinToString("、") { byId.getValue(dependencies.getString(it)) })
                    val state=when(n.optString("status")) { "done"->"已交付"; "running"->"已启动"; "partial"->"待补齐"; else->"待执行" }
                    appendLine("执行状态："+state)
                    appendLine("尝试次数："+n.getInt("attempts"))
                    if(n.has("output"))appendLine().appendLine(n.getString("output"))
                })
            }
        }
        val revision=MessageDigest.getInstance("SHA-256").digest(report.toByteArray()).joinToString("") { "%02x".format(it) }
        val summary=t.optString("summary").ifBlank { ChiefDelivery.storedSummary(t.optString("result")) }.ifBlank { t.optString("error").ifBlank { t.getString("phase") } }.take(400)
        sql.execute("INSERT OR IGNORE INTO chief_report(ticket,project,root,revision,published,title,status,summary,markdown,card_references) VALUES(?,?,?,?,?,?,?,?,?,?)",
            t.getString("id"),t.getString("project"),t.getString("root"),revision,t.getLong("updated").toString(),title,state,summary,report,references.toString())
        for (artifact in artifacts) sql.execute("INSERT OR IGNORE INTO chief_report_artifact(ticket,revision,id,path,sha256,size,source,card_title) VALUES(?,?,?,?,?,?,?,?)",
            t.getString("id"),revision,artifact.id,artifact.path,artifact.sha256,artifact.size.toString(),artifact.source,artifact.cardTitle.orEmpty())
        return PublishedChiefReport(revision, summary, references)
    }

    private const val LATEST = " AND NOT EXISTS (SELECT 1 FROM chief_report newer WHERE newer.ticket=c.ticket AND newer.seq>c.seq)"
    fun pending(sql:LedgerSql,project:String,root:String):Int =
        sql.rows("SELECT count(*) FROM chief_report c WHERE project=? AND root=? AND received=0"+LATEST,project,root).single()[0].toInt()

    fun read(sql:LedgerSql,project:String,root:String,args:JSONObject,trackReading:Boolean=true):JSONObject {
        val ticket=args.optString("ticket")
        val revision=args.optString("revision")
        val page=args.opt("reportPage") ?: 0
        require(page is Int && page>=0) { "汇报页码无效" }
        if(ticket.isBlank()) {
            require(!args.has("received")) { "请选择工作区汇报" }
            val latest=sql.rows("SELECT coalesce(max(seq),0) FROM chief_report WHERE project=? AND root=?",project,root).single()[0].toLong()
            val through=if(revision.isBlank() && page==0)latest else revision.removePrefix("index/").toLongOrNull()
            require(through!=null && through in 0..latest) { "继续读取目录时请使用上次的目录版本" }
            val rows=sql.rows("SELECT ticket,revision,published,title,status,summary,received FROM chief_report c WHERE project=? AND root=? AND seq<=?"+
                " AND NOT EXISTS (SELECT 1 FROM chief_report newer WHERE newer.ticket=c.ticket AND newer.seq>c.seq AND newer.seq<=?)"+
                " ORDER BY seq DESC LIMIT ? OFFSET ?",project,root,through.toString(),through.toString(),(INDEX_PAGE+1).toString(),(page.toLong()*INDEX_PAGE).toString())
            return JSONObject().put("revision","index/$through").put("reports",JSONArray(rows.take(INDEX_PAGE).map { r->JSONObject().put("ticket",r[0]).put("revision",r[1])
                .put("at",r[2].toLong()).put("title",r[3]).put("status",r[4]).put("summary",r[5]).put("unread",r[6]=="0") }))
                .apply { if(rows.size>INDEX_PAGE)put("nextPage",page+1) }
        }
        val row=if(revision.isBlank())sql.rows("SELECT revision,markdown,card_references FROM chief_report WHERE project=? AND root=? AND ticket=? ORDER BY seq DESC LIMIT 1",project,root,ticket)
            else sql.rows("SELECT revision,markdown,card_references FROM chief_report WHERE project=? AND root=? AND ticket=? AND revision=?",project,root,ticket,revision)
        val (version,document,references)=row.singleOrNull() ?: error("当前工作区尚未发布这份汇报")
        val pages=TextPages(document)
        if(args.has("received")){
            require(trackReading) { "此入口只读" }
            val seen=sql.rows("SELECT count(*) FROM chief_report_page WHERE ticket=? AND revision=?",ticket,version).single()[0].toInt()
            require(seen==pages.count) { "请先读完该版本的汇报正文" }
            require(args.get("received")==true && revision==version && page==0) { "请按已读的汇报版本确认收件" }
            sql.execute("UPDATE chief_report SET received=1 WHERE ticket=? AND revision=? AND project=? AND root=?",ticket,version,project,root)
            return JSONObject().put("received",true)
        }
        require(page==0 || revision==version) { "继续读取时请带上汇报版本" }
        require(document.isNotEmpty()) { "汇报正文为空" }
        val markdown=pages.read(page)
        if(trackReading)sql.execute("INSERT OR IGNORE INTO chief_report_page(ticket,revision,page) VALUES(?,?,?)",ticket,version,page.toString())
        return JSONObject().put("revision",version).put("markdown",markdown).put("chars",document.length)
            .apply {
                if(page+1<pages.count)put("nextPage",page+1)
                if(references!="[]")put("cardReferences",JSONArray(references))
            }
    }
}
