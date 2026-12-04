package com.mindtravel.reduction.plugin.harness.legacy.host.chief

import com.mindtravel.reduction.plugin.harness.legacy.host.cards.CardDeliveries
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.LegacyOrderEvidence
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.json
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketContext
import com.mindtravel.reduction.runtime.workspace.TaskOriginals
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import org.json.JSONArray
import org.json.JSONObject

/** Build an independent read projection for each role without putting the workspace archive in every prompt. */
internal class ChiefContext(private val ticket:JSONObject,private val store:ChiefTickets,
                           private val orders:WorkOrders,private val materials:PersonalMaterials,
                           private val ledger:LegacyOrderEvidence,private val workspaceOrders:(String,String)->List<JSONObject>, private val overview:(Int)->JSONObject) {
    private val project=ticket.getString("project")
    private val root=ticket.getString("root")
    private val goal=ticket.getString("goal")
    private val members=ticket.optJSONArray("orderMembers") ?: JSONArray()
    private val legacy by lazy { ledger.inventory(project,root,members) }

    fun input(context:TicketContext):JSONObject {
        val sources=ticket.getJSONArray("sources")
        val files = context.files(sources)
        val ticketId = ticket.optString("id")
        if (ticketId.isNotEmpty()) {
            for (index in 0 until sources.length()) {
                val source = sources.getJSONObject(index)
                if (source.has("originalSize")) {
                    val file = files.getJSONObject(index)
                    file.put("originalHref",TaskOriginals.href(project,ticketId,"input-" + index,source.getString("sha256")))
                    file.put("size",source.getLong("originalSize"))
                }
            }
        }
        val prompt=JSONObject().put("workspace",project).put("goal",goal).put("files",files)
        ticket.optJSONObject("deliveryContract")?.takeIf { it.getJSONArray("requirements").length() > 0 }?.let {
            prompt.put("deliveryContract", it)
        }
        context.projectSource?.let { prompt.put("projectSource",it) }
        if((0 until sources.length()).any { sources.getJSONObject(it).has("reportProject") })
            prompt.put("requiredOutput",JSONObject().put("type","CARD").put("owner",project).put("tool","card"))
        ticket.optString("parentTicket").takeIf(String::isNotEmpty)?.let { id ->
            val prior = store.detail(id)
            check(prior.getString("project") == project && prior.getString("root") == root)
            prompt.put("previousRequest",JSONObject().put("goal",context.workspaceText("parent/goal",prior.getString("goal")))
                .put("reports",store.linkedReports(project,root,listOf(id),context))
                .put("cards",CardDeliveries.list(prior)))
        }
        ticket.optJSONObject("handoff")?.let { prompt.put("handoff",it) }
        val selected=ticket.optJSONArray("materials")
        if(selected!=null && selected.length()>0)prompt.put("materials",materials.project(project,root,selected,context))
        val cited=store.referencedDeliveries(project,root,goal,context)
        if(cited.length()>0)prompt.put("referencedDeliveries",cited)
        val order=ticket.optJSONObject("workOrder") ?: return prompt
        val notes=order.getJSONArray("evidence")
        val related=(0 until notes.length()).map { notes.getJSONObject(it).optString("target") }
            .filter { it.startsWith("chief/") }.map { it.removePrefix("chief/") }
        if(related.isNotEmpty())prompt.put("linkedReports",store.linkedReports(project,root,related,context))
        if(members.length()>0)prompt.put("priorAttempts",ledger.attach(legacy,project,root,context))
        return prompt.put("workOrder",context.workspaceText("order/context",order.toString()))
    }

    private val history by lazy { store.reportIndex(project,root).filter { it.ticket != ticket.getString("id") } }

    fun plan(context:TicketContext):JSONObject = workspaceInput(context).put("role","chief").put("sender","assistant")

    fun workspaceInput(context: TicketContext): JSONObject {
        val prompt = input(context)
        val first = overview(0)
        val rows = JSONArray()
        val recentReports = history.associateBy { it.ticket }
        val pending = JSONArray()
        var page = first
        var offset = 0
        while (true) {
            val items = page.getJSONArray("items")
            for (i in 0 until items.length()) {
                val row = items.getJSONObject(i)
                val item = JSONObject()
                for (key in listOf("kind","target","title","status","id","attemptCount")) if (row.has(key)) item.put(key,row.get(key))
                val report = recentReports[row.optString("id")]
                if (report != null && report.revision.isNotBlank())
                    item.put("reportRef","workspace/report/${report.ticket}/${report.revision}")
                rows.put(item)
                if (row.optString("kind") == "chief" && row.optString("status") in setOf("paused","queued","running") &&
                    row.optString("id") != ticket.getString("id")) {
                    pending.put(JSONObject(item.toString()).apply {
                        if (report != null) put("summary",report.summary.take(240))
                    })
                }
            }
            offset += items.length()
            if (items.length() == 0 || offset >= first.getInt("total")) break
            page = overview(offset)
        }
        context.register("workspace/overview") { rows.toString() }
        prompt.put("workspaceOverview",JSONObject().put("ref","workspace/overview").put("entries",rows.length()))
        context.register("workspace/pending") { pending.toString() }
        prompt.put("pendingTickets",JSONObject().put("ref","workspace/pending").put("entries",pending.length())
            .put("items",JSONArray(pending.objects().take(12))))
        val backlog=workspaceOrders(project,root)
        if(backlog.isNotEmpty()){
            val catalog=JSONArray()
            for(order in backlog){
                val id=order.getString("id")
                val ref="workspace/order/$id"
                catalog.put(JSONObject().put("title",order.getString("title")).put("status",order.getString("status")).put("ref",ref))
                context.register(ref) {
                    val record=orders.detail(project,id)
                    JSONObject().put("title",record.getString("title")).put("deliverable",record.getString("deliverable"))
                        .put("acceptance",record.getString("acceptance")).put("evidence",orders.evidence(id,root)).toString()
                }
            }
            context.register("workspace/orders") { catalog.toString() }
            prompt.put("backlog",JSONObject().put("ref","workspace/orders").put("entries",backlog.size))
        }
        if(history.isNotEmpty()){
            val directory=JSONArray()
            val cited=JSONArray()
            for(row in history){
                val entry=JSONObject().put("title",row.goal.take(160)).put("status",row.status).put("phase",row.phase)
                if(row.revision.isNotBlank()){
                    val ref="workspace/report/${row.ticket}/${row.revision}"
                    context.register(ref) { store.reportText(project,root,row.ticket,row.revision) }
                    if (row.ticket == ticket.optString("parentTicket") || goal.contains(row.ticket,ignoreCase=true)) {
                        cited.put(JSONObject().put("ticket",row.ticket).put("revision",row.revision)
                            .put("ref",context.citeWorkspaceReport(row.ticket,row.revision)).put("versionRef",ref))
                    }
                    entry.put("ref",ref).put("ticket",row.ticket).put("summary",row.summary)
                }
                directory.put(entry)
            }
            if (cited.length()>0) prompt.put("citedReports",cited)
            context.register("workspace/index") { directory.toString() }
            prompt.put("workspaceDocument",JSONObject().put("ref","workspace/index").put("entries",history.size))
        }
        return prompt
    }
}
