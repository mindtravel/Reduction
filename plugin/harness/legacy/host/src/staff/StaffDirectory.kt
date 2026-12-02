package com.mindtravel.reduction.plugin.harness.legacy.host.staff

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefOffice
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.TicketTopics
import com.mindtravel.reduction.runtime.workspace.objects


import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.chat.diagnostics.TurnReplay
import com.mindtravel.reduction.plugin.harness.legacy.core.ActivityTarget
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.harness.legacy.core.TaskList
import com.mindtravel.reduction.runtime.api.tasks.WorkflowEvent
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.Path

/** A directory row represents a user task. Retries and workflow bindings belong inside that row. */
class StaffDirectory(private val chief: ChiefOffice, private val runs: AgentRuns,
    private val workflow: AgentWorkflow, private val orders: WorkOrders, private val bindings: ()->List<AgentDirectory>) {
    private var cacheKey: Triple<Long,Long,List<AgentDirectory>>? = null
    private var cached = emptyList<JSONObject>()

    @Synchronized private fun legacy(bound: List<AgentDirectory>): List<JSONObject> {
        val key=Triple(runs.changeVersion,workflow.changeVersion,bound)
        if(key==cacheKey) return cached
        val roots=bound.mapNotNull { d -> runCatching {
            val path=chief.localPath(d.path).toPath()
            require(path.isAbsolute)
            d.projectId to path.normalize()
        }.getOrNull() }.sortedByDescending { it.second.nameCount }
        val list=TaskList(runs.all(),workflow.json())
        fun owner(t: TaskList.Task?): String {
            if(t==null) return ""
            if(t.root.projectId.isNotBlank()) return t.root.projectId
            val recorded=t.attempts.map { it.projectId }.filter { it.isNotBlank() }.distinct()
            if(recorded.size==1) return recorded.single()
            if(recorded.size>1) return ""
            val path=runCatching { chief.localPath(t.root.folder).toPath().normalize() }.getOrNull() ?: return ""
            return roots.firstOrNull { path.isAbsolute && path.startsWith(it.second) }?.first.orEmpty()
        }
        val rows=mutableListOf<JSONObject>()
        for(t in list.rows().filterNot { it.bound }) {
            rows += taskRow(owner(t), t).put("kind", "task")
        }
        for(i in 0 until list.plans.length()) {
            val plan=list.plans.getJSONObject(i)
            val nodes=plan.getJSONArray("nodes")
            for(j in 0 until nodes.length()) {
                val n=nodes.getJSONObject(j)
                val t=list.forNode(plan.getString("id"),n.getString("id"))
                rows += attemptRow(owner(t), t).put("kind","node").put("planId",plan.getString("id"))
                    .put("nodeId",n.getString("id"))
                    .put("title",n.getString("title")).put("status",n.getString("status"))
                    .put("updated",n.getLong("updatedAt"))
            }
        }
        cacheKey=key;cached=rows
        return rows
    }
    private fun category(status: String) = when(status) {
        "running","进行中","启动中" -> "running"
        "queued","可派发","待开始","待执行" -> "queued"
        "done","cancelled","完成","已验收","已停止","已接续" -> "done"
        else -> "attention"
    }

    private fun priority(status: String) = when (category(status)) {
        "running" -> 0
        "attention" -> if (status == "待验收") 2 else 1
        "queued" -> 3
        else -> 4
    }
    private fun rows(bound:List<AgentDirectory>,project:String?): List<JSONObject> {
        val archived=legacy(bound).filter { project==null || it.getString("project")==project }
        return archived + chiefRows(project)
    }

    private fun chiefRows(project: String?) = chief.summaries(project, forDirectory = true).objects().onEach { ticket ->
        ticket.put("kind", "chief").put("title", ticket.getString("goal"))
    }

    private fun boundDirectories(): Map<String, Path> = bindings().filter { it.projectId.isNotBlank() }
        .groupBy { it.projectId }.mapNotNull { (project, matches) ->
            matches.singleOrNull()?.let { realDirectory(it.path) }?.let { project to it }
        }.toMap()

    private fun realDirectory(path: String): Path? = runCatching {
        chief.localPath(path).toPath().takeIf { it.isAbsolute }?.toRealPath()?.takeIf { Files.isDirectory(it) }
    }.getOrNull()

    fun phoneDirectory(): JSONArray = JSONArray(boundDirectories().keys.mapNotNull { project ->
        chief.questionScope(project).takeIf { it.isNotBlank() }?.let { scope ->
            JSONObject().put("id", project).put("bound", true).put("scope", scope)
        }
    })

    /** Check the binding at both ends of a scoped read. */
    fun <T> phoneRead(args: JSONObject, read: () -> T): T = withPhoneScope(args) { _, _, _ -> read() }

    private fun <T> withPhoneScope(args: JSONObject, read: (String, Path, Map<String, Path>) -> T): T {
        val project = args.getString("project")
        val scope = args.getString("scope")
        val roots = boundDirectories()
        val root = roots[project]
        require(root != null && scope.isNotBlank() && chief.questionScope(project) == scope) { "工作区绑定已变化，请重新打开工作区列表" }
        val result = read(project, root, roots)
        require(boundDirectories() == roots && chief.questionScope(project) == scope) { "工作区绑定已变化，请重新打开工作区列表" }
        return result
    }

    private fun phoneLedger(project: String, roots: Map<String, Path>): TaskList {
        val allowed = runs.all().filter { run ->
            val folder = realDirectory(run.folder)
            folder != null && (run.projectId.isBlank() || run.projectId == project) && scopedFolderOwner(folder, roots) == project
        }
        return TaskList(allowed, workflow.json())
    }

    private fun attemptRow(project: String, task: TaskList.Task?) = JSONObject().put("project", project)
        .put("number", task?.root?.number ?: 0).put("count", task?.historySize ?: 0)
        .put("attemptCount", task?.attempts?.size ?: 0)

    private fun taskRow(project: String, task: TaskList.Task) = attemptRow(project, task)
        .put("title", task.title).put("status", task.status)
        .put("updated", task.attempts.maxOf { maxOf(it.startedAt, it.endedAt) })

    private fun phoneLedgerRows(project: String, ledger: TaskList) = ledger.rows().map { task ->
        val row = taskRow(project, task)
        val node = task.nodeKey
        if (task.bound && node != null) row.put("kind", "node").put("planId", node.first).put("nodeId", node.second)
        else row.put("kind", "task")
    }

    private fun hasPhoneOrderProof(project: String, id: String, root: Path, records: List<JSONObject>, members: List<String>): Boolean {
        if (records.any { it.optString("orderId") == id } ||
            orders.reviewEvidence(id, root.toString(), null).getJSONArray("items").length() > 0) return true
        val targets = records.mapTo(mutableSetOf(), TicketTopics.Companion::key)
        if (members.none { it in targets }) return false
        return orders.detail(project, id).getJSONArray("members").objects().any {
            it.getString("sourceProject") == project && it.getString("target") in targets
        }
    }

    fun phoneTasks(args: JSONObject): JSONObject = phoneTaskPage(args, 30)

    /** Build one complete pending projection before an Assistant paginates or matches questions. */
    fun phonePendingTasks(args: JSONObject): List<JSONObject> = phoneTaskPage(JSONObject(args.toString())
        .put("overview", true).put("filter", "pending").put("topic", "all").put("offset", 0), Int.MAX_VALUE)
        .getJSONArray("items").objects()

    private fun phoneTaskPage(args: JSONObject, pageSize: Int): JSONObject = withPhoneScope(args) { project, root, roots ->
        val records = phoneLedgerRows(project, phoneLedger(project, roots)) + chiefRows(project)
        val overview = args.optBoolean("overview")
        val members = if (overview) orders.membersByOrder() else emptyMap()
        val orderRows = if (overview) orders.rows(project).filter { order ->
            val id = order.getString("id")
            hasPhoneOrderProof(project, id, root, records, members[id].orEmpty())
        } else emptyList()
        val orderIds = orderRows.map { it.getString("id") }.toSet()
        val items = if (overview) orderOverview(project, records, orderRows, members.filterKeys { it in orderIds }) else records
        taskPage(items, args.optString("filter", "all"), args.optInt("offset", 0),
            args.optString("topic", "all"), orderIds.toList(), pageSize)
    }

    fun phoneOrder(args: JSONObject): JSONObject = withPhoneScope(args) { project, root, roots ->
        val id = args.getString("id")
        val records = phoneLedgerRows(project, phoneLedger(project, roots)) + chiefRows(project)
        require(hasPhoneOrderProof(project, id, root, records, orders.membersByOrder()[id].orEmpty())) { "当前绑定没有这张工单" }
        orderView(project, id, records, sameBindingOnly = true)
    }

    fun phoneRecord(args: JSONObject): JSONObject = withPhoneScope(args) { project, _, roots ->
        val key = JSONObject(args.toString()).apply { remove("project"); remove("scope") }
        val ledger = phoneLedger(project, roots)
        val task = when (val target = ActivityTarget.decode(key.toString())) {
            is ActivityTarget.Task -> ledger.forAttempt(target.number)?.takeIf { !it.bound && it.root.number == target.number }
            is ActivityTarget.Node -> ledger.forNode(target.planId, target.nodeId)?.takeIf { it.bound }
            is ActivityTarget.Attempt -> null
        } ?: error("当前绑定没有这条执行记录")
        val run = task.confirmation ?: task.current
        val result = JSONObject().put("task", task.root.task)
            .put("result", if (run.phase == "not_sent") "" else run.result)
            .put("dispatchError", if (run.phase == "not_sent") run.dispatchError.ifBlank { run.result } else "")
        TurnReplay.Redactor("").safe(result) as JSONObject
    }

    fun dependencyRecord(args: JSONObject): JSONObject = withPhoneScope(args) { project, _, roots ->
        require(args.keySet() == setOf("project", "scope", "kind", "planId", "nodeId", "view") &&
            args.getString("view") == "dependencies" && args.getString("kind") == "node") { "请选择工作流节点" }
        val planId = args.getString("planId")
        val anchor = args.getString("nodeId")
        val ledger = phoneLedger(project, roots)
        val plan = ledger.plans.objects().singleOrNull { it.getString("id") == planId }
        val visible = plan?.getJSONArray("nodes")?.objects().orEmpty().filter { node ->
            // An old attempt may be local while the node's current run belongs to another binding.
            val current = node.optInt("runNumber")
            ledger.forNode(planId, node.getString("id"))?.attempts?.any { it.number == current } == true
        }
        val ids = visible.mapTo(mutableSetOf()) { it.getString("id") }
        val nodes = JSONArray()
        if (anchor in ids) for (node in visible) {
            val deps = node.getJSONArray("deps")
            val edges = (0 until deps.length()).map(deps::getString).filter(ids::contains)
            nodes.put(JSONObject().put("id", node.getString("id")).put("title", node.getString("title"))
                .put("label", node.optString("label")).put("status", node.getString("status")).put("deps", JSONArray(edges)))
        }
        JSONObject().put("nodes", nodes)
    }
    private fun displayStatus(row: JSONObject): String = when {
        row.has("supersededBy") -> "已接续"
        row.optBoolean("awaitingApproval") -> "待验收"
        row.getString("kind") == "node" && row.getString("status") == AgentWorkflow.PENDING ->
            WorkflowEvent.DependenciesPending.label
        row.getString("status") == "done" && row.optBoolean("needsInput") -> "待处理"
        else -> row.getString("status")
    }
    fun directory(): JSONArray {
        val bound=bindings().filter { it.projectId.isNotBlank() }
        val totals=orders.rows(null).groupingBy { it.getString("project") }.eachCount()
        val groups=rows(bound,null).groupBy { it.getString("project") }
        val roots=bound.associateBy { it.projectId }
        val ids=roots.keys + groups.keys.sortedWith(compareBy<String> { it.isEmpty() }.thenBy { it })
        return JSONArray(ids.map { id ->
            val items=groups[id].orEmpty()
            JSONObject().put("id",id).put("path",roots[id]?.path.orEmpty()).put("bound",roots.containsKey(id))
                .apply { if (id in roots) chief.questionScope(id).takeIf { it.isNotBlank() }?.let { put("scope", it) } }
                .put("organize",roots.containsKey(id) && chief.organizeEnabled(id)).put("materials",roots.containsKey(id) && chief.materialsEnabled(id)).put("alphaXiv",roots.containsKey(id) && chief.discoveryEnabled(id)).put("arxivPdf",roots.containsKey(id) && chief.paperEnabled(id)).put("savePaper",roots.containsKey(id) && chief.canSavePaper(id)).put("orders",totals[id] ?: 0).put("total",items.size).put("counts",JSONObject(items.groupingBy { category(displayStatus(it)) }.eachCount()))
        })
    }
    private fun attemptsFor(targets:List<String>, index:Map<String,JSONObject>) =
        targets.mapNotNull(index::get).distinctBy { row ->
            if(row.optInt("number")>0) "run/"+row.getInt("number") else TicketTopics.key(row)
        }

    fun order(project:String,id:String):JSONObject =
        orderView(project, id, rows(bindings().filter { it.projectId.isNotBlank() }, null))

    private fun orderView(project:String,id:String,records:List<JSONObject>,sameBindingOnly:Boolean=false):JSONObject {
        val result=orders.detail(project,id).put("reviewMaterials",true)
        val index=records.associateBy(TicketTopics.Companion::key)
        val members=if (sameBindingOnly) JSONArray(result.getJSONArray("members").objects().filter {
            it.getString("sourceProject")==project && it.getString("target") in index
        }).also { result.put("members", it) } else result.getJSONArray("members")
        val linked=(0 until members.length()).map(members::getJSONObject).filter { it.optString("sourceProject")==project }
            .map { it.getString("target") }.filter { it.startsWith("chief/") }.map { it.removePrefix("chief/") }
        val papers=chief.orderPapers(project,id,linked)
        if (papers.length()>0) result.put("papers",papers)
        chief.orderDelivery(project,id,result.getString("title"))?.let { delivery ->
            result.put("summary",delivery.getString("summary")).put("delivery",delivery)
            if (result.getString("stage")=="done") delivery.put("canReview",false)
            if (delivery.optJSONObject("review")?.optString("decision")=="accepted") result.put("stage","done")
        }
        val targets=(0 until members.length()).mapTo(mutableSetOf()) { members.getJSONObject(it).getString("target") }
        for((target,row) in index) {
            if(row.optString("orderId")==id && row.getString("project")==project && targets.add(target))
                members.put(JSONObject().put("target",target).put("sourceProject",project))
        }
        val groups=attemptsFor(targets.toList(),index)
        return result.put("attemptCount",groups.sumOf { it.getInt("attemptCount") }).put("attemptGroups",JSONArray(groups.map {
            JSONObject().put("title",it.getString("title")).put("attemptCount",it.getInt("attemptCount"))
        }))
    }

    fun setTopic(project:String,target:String,topic:String) {
        val items=rows(bindings().filter { it.projectId.isNotBlank() },project)
        require(items.any { TicketTopics.key(it)==target }) { "当前工作区没有这张工单" }
        chief.setTopic(target,topic)
    }
    fun tasks(project:String,filter:String,offset:Int,topic:String="all",overview:Boolean=false): JSONObject {
        val records=rows(bindings().filter { it.projectId.isNotBlank() },if(overview) null else project)
        val items=if (overview) orderOverview(project, records, orders.rows(project), orders.membersByOrder()) else records
        return taskPage(items,filter,offset,topic,orders.labels(project))
    }

    private fun orderOverview(project:String,records:List<JSONObject>,orderRows:List<JSONObject>,members:Map<String,List<String>>): List<JSONObject> {
        val index=records.associateBy(TicketTopics.Companion::key)
        val covered=members.values.flatten().toMutableSet()
        val newAttempts=records.filter { it.getString("project")==project && it.has("orderId") }.groupBy { it.getString("orderId") }
        return orderRows.onEach { order ->
            val id=order.getString("id")
            val linked=newAttempts[id].orEmpty().map(TicketTopics.Companion::key)
            covered.addAll(linked)
            val groups=attemptsFor(members[id].orEmpty()+linked,index)
            order.put("attemptCount",groups.sumOf { it.getInt("attemptCount") })
            orders.applyProgress(order,groups.filter { it.optString("orderId")==id })
        } + records.filter { it.getString("project")==project && category(displayStatus(it))!="done" && TicketTopics.key(it) !in covered }
    }

    private fun taskPage(items:List<JSONObject>,filter:String,offset:Int,topic:String,internalLabels:List<String>,pageSize:Int=30): JSONObject {
        require(topic=="all" || topic in chief.topicCatalog.labels)
        val topics=chief.topics()
        fun topicOf(row:JSONObject)=if(row.getString("kind")=="order") row.getString("topic") else topics[TicketTopics.key(row)] ?: "unknown"
        val filtered=items.filter { (filter=="all" || (filter=="pending" && category(displayStatus(it))!="done") || category(displayStatus(it))==filter) && (topic=="all" || topicOf(it)==topic) }
            .sortedWith(compareBy<JSONObject> { priority(displayStatus(it)) }
                .thenByDescending { it.getLong("updated") }.thenBy { it.optString("id")+it.optString("number")+it.optString("nodeId") })
        val start=offset.coerceIn(0, maxOf(0,(filtered.size-1)/pageSize*pageSize))
        return JSONObject().put("total",filtered.size).put("offset",start).put("items",JSONArray(filtered.drop(start).take(pageSize).map { row ->
                JSONObject(row.toString()).apply { put("status",displayStatus(row)); remove("needsInput") }.put("target",TicketTopics.key(row)).put("topic",topicOf(row))
            })).put("internalLabels",JSONArray(internalLabels)).put("topicCounts",JSONObject(items.groupingBy(::topicOf).eachCount()))
    }
}

/** A nested binding owns its runs. Equal-depth aliases don't establish ownership. */
internal fun scopedFolderOwner(folder: Path, roots: Map<String, Path>): String? {
    val matches = roots.entries.filter { folder.startsWith(it.value) }
    val depth = matches.maxOfOrNull { it.value.nameCount } ?: return null
    return matches.singleOrNull { it.value.nameCount == depth }?.key
}
