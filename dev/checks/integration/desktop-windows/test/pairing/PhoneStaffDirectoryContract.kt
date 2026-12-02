package com.mindtravel.reduction.checks.desktopwindows.pairing

import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyScopedPlanGraph
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyTaskPagePriority
import com.mindtravel.reduction.checks.desktopwindows.integration.workflow.verifyWorkspaceQuestions
import com.mindtravel.reduction.checks.desktopwindows.support.testAgentRuns
import com.mindtravel.reduction.app.desktophost.host.DesktopRuntime

import com.mindtravel.reduction.app.desktophost.host.DesktopCardLibrary
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.standard.cards.tools.CardSources

import com.mindtravel.reduction.plugin.harness.legacy.host.staff.LegacyOrderEvidence
import com.mindtravel.reduction.plugin.harness.legacy.host.workspace.PersonalMaterials
import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory
import com.mindtravel.reduction.plugin.harness.legacy.host.chief.ChiefTickets
import com.mindtravel.reduction.app.desktophost.host.openChiefOffice

import com.mindtravel.reduction.plugin.harness.legacy.node.tasks.WorkOrders

import com.mindtravel.reduction.plugin.harness.shared.SelectedPersonalCards
import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.logging.audit.PersonalLog
import com.mindtravel.reduction.runtime.permissions.AgentDirectory
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentActivity
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import com.mindtravel.reduction.plugin.standard.tasks.storage.MemoStore
import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.SearchGateway
import com.mindtravel.reduction.runtime.api.model.SearchResult
import org.json.JSONObject
import java.io.File
import java.nio.file.Files

object PhoneStaffDirectoryContract {
    @JvmStatic fun main(args: Array<String>) {
        val temp = Files.createTempDirectory("phone-staff-scope-").toFile()
        fun folder(name: String) = File(temp, name).apply { mkdirs() }.canonicalFile
        val current = folder("alpha")
        val previous = folder("previous-alpha")
        val nested = folder("alpha/beta")
        val runs = testAgentRuns()
        val workflow = AgentWorkflow()
        fun run(name: String, path: File, project: String, previousRun: AgentRuns.Run? = null) =
            runs.add(name, path.name, path.path, "$name input", projectId = project, previous = previousRun)
        val ours = run("current", current, "alpha").apply { result = "current result" }
        val old = run("previous binding", previous, "alpha", ours).apply { result = "old root result" }
        val foreign = run("different project", nested, "beta", ours).apply { result = "other project result" }
        val mislabelled = run("nested folder", nested, "alpha")
        val orderFile = File(temp, "orders.sqlite3")
        val orders = com.mindtravel.reduction.app.desktophost.host.WorkOrders(orderFile)
        JdbcLedger(orderFile).transaction { sql ->
            for ((id, project) in listOf("current-order" to "alpha", "old-order" to "alpha", "other-order" to "beta")) {
                sql.execute("INSERT INTO delivery_order VALUES(?,?,?,?,?,?,?,?)", id, project, id, "delivery", "check", "unknown", "open", "1")
            }
            sql.execute("INSERT INTO member VALUES(?,?,?)", "task/${foreign.number}", "beta", "current-order")
        }
        orders.addEvidence("alpha", "current-order", current.path, "evidence-current", "test", "current evidence", "")
        orders.addEvidence("alpha", "old-order", previous.path, "evidence-old", "test", "old evidence", "task/${old.number}")
        var settings = AppSettings(agentDirectories = listOf(AgentDirectory(current.path, false, projectId="alpha"),
            AgentDirectory(nested.path, false, projectId="beta")))
        val store = DesktopCardLibrary.openStore(folder("cards"))
        val materials = PersonalMaterials(folder("materials"), SelectedPersonalCards(store), PersonalLog(folder("log")),
            folder("replays"), MemoStore(store), com.mindtravel.reduction.plugin.standard.cards.CardRepository(store,folder("card-cache"))::cardWriteScope)
        val office = openChiefOffice(folder("chief"), { settings }, object : ChatGateway {
            override fun stream(request: ChatRequest, onEvent: (ChatStreamEvent) -> Unit) = error("Unexpected model call")
        }, orders, materials, com.mindtravel.reduction.app.desktophost.host.LegacyOrderEvidence(runs, workflow, DesktopRuntime.company), { _, _, _ -> null }, CardSources(File(temp,"card-sources.json")), ToolPlugins(temp), listOf(temp), { chief ->
            StaffDirectory(chief, runs, workflow, orders) { settings.agentDirectories }
        }, { _, _, _, _ -> error("Unexpected card access") }, platform = com.mindtravel.reduction.app.desktophost.host.DesktopRuntime.company, alphaXivKey = { "" })
        val directory = office.directory
        val alpha = directory.phoneDirectory().objects().single { it.getString("id") == "alpha" }
        val scope = alpha.getString("scope")
        check(scope.isNotBlank() && !alpha.has("path"))
        fun query(project: String = "alpha", token: String = scope) = JSONObject().put("project", project).put("scope", token)
        fun readRun(number: Int) = directory.phoneRecord(query().put("kind", "task").put("number", number))
        fun rejected(read: () -> Any) = check(runCatching(read).isFailure)

        val all = directory.phoneTasks(query()).getJSONArray("items").objects()
        check(all.map { it.getInt("number") } == listOf(ours.number))
        check(readRun(ours.number).getString("result") == "current result")
        for (excluded in listOf(old, foreign, mislabelled)) rejected { readRun(excluded.number) }
        val overview = directory.phoneTasks(query().put("overview", true)).getJSONArray("items").objects()
        check(overview.filter { it.getString("kind") == "order" }.map { it.getString("id") } == listOf("current-order"))
        check(directory.phoneOrder(query().put("id", "current-order")).getJSONArray("members").length() == 0)
        rejected { directory.phoneOrder(query().put("id", "old-order")) }
        rejected { directory.phoneTasks(query("beta")) }
        rejected { directory.phoneTasks(query("unbound")) }
        rejected { directory.phoneRead(query()) {
            settings = settings.copy(agentDirectories = settings.agentDirectories.map { grant ->
                if (grant.projectId == "alpha") grant.copy(path = previous.path) else grant
            })
            "stale response"
        } }
        rejected { readRun(ours.number) }
        val moved = directory.phoneDirectory().objects().single { it.getString("id") == "alpha" }.getString("scope")
        check(moved != scope)
        check(directory.phoneTasks(query(token=moved)).getJSONArray("items").objects().map { it.getInt("number") } == listOf(old.number))
        check(directory.phoneOrder(query(token=moved).put("id", "old-order")).getString("title") == "old-order")
        rejected { directory.phoneOrder(query(token=moved).put("id", "current-order")) }
        verifyWorkspaceQuestions(office,com.mindtravel.reduction.app.desktophost.host.ChiefTickets(folder("chief")),orders,previous,current)
        verifyDependencyQueue(directory,runs,workflow,current)
        val priorityRoot = folder("priority")
        settings = settings.copy(agentDirectories = settings.agentDirectories + AgentDirectory(priorityRoot.path, false, projectId = "priority"))
        verifyTaskPagePriority(directory, runs, priorityRoot, orderFile)
        verifyScopedPlanGraph(directory, runs, workflow, current, previous, nested) { root ->
            settings = settings.copy(agentDirectories = settings.agentDirectories.map {
                if (it.projectId == "alpha") it.copy(path = root.path) else it
            })
        }
        println("PASS phone workspace queries isolate roots, nested directories, retries and linked orders; rebind rejects stale reads")
    }
}

private fun verifyDependencyQueue(directory:StaffDirectory,runs:AgentRuns,workflow:AgentWorkflow,folder:File) {
    val plan = "queue-fixture"
    check(workflow.define(plan,"Fixture","""[{"id":"report","task":"Report"},{"id":"audit","task":"Audit","deps":["report"]},{"id":"independent","task":"Independent"}]""").ok)
    fun queued(project:String) = directory.tasks(project,"queued",0).getJSONArray("items").objects().map { it.getString("target") }
    val child = "node/$plan/audit"
    val other = "node/$plan/independent"
    fun open(group:String) = JSONObject(AgentActivity.json(runs.all(),workflow,Int.MAX_VALUE))
        .getJSONObject("backlog").getJSONObject("open").getJSONArray(group).objects()
    fun nodeIn(group:String,id:String) = open(group).any { it.optString("planId")==plan && it.optString("nodeId")==id }

    val parent=runs.add("report-run","alpha",folder.path,"Report",workflowId=plan,nodeId="report",projectId="alpha")
    check(workflow.start(plan,"report",parent.number).ok)
    runs.end(parent,AgentRuns.REVIEW,"Synthetic evidence")
    check(workflow.finish(plan,"report",parent.number,true,"Synthetic evidence").ok)
    check(workflow.ready(plan).map { it.id }==listOf("independent"))
    check(!nodeIn("待执行","audit")) { "Unaccepted dependency leaked into executable backlog" }
    check(nodeIn("受阻","audit") && nodeIn("待执行","independent"))
    check(child !in queued("") && other in queued(""))
    check(directory.tasks("beta","queued",0,overview=true).getJSONArray("items").objects().any { it.optString("id")=="other-order" })
    check(directory.tasks("","attention",0).getJSONArray("items").objects().single { it.getString("target")==child }.getString("status")=="等待上游验收")
    val audit = workflow.plan(plan)!!.nodes.getValue("audit")
    check(audit.status==AgentWorkflow.PENDING && audit.attempts==0 && audit.runNumber==0)
    check(workflow.plan(plan)!!.nodes.getValue("report").status==AgentWorkflow.REVIEW)

    check(workflow.accept(plan,"report","Synthetic approval").ok)
    check(workflow.ready(plan).map { it.id }.toSet()==setOf("audit","independent"))
    check(nodeIn("待执行","audit") && !nodeIn("受阻","audit") && child in queued(""))
    val selected=runs.add("audit-run","alpha",folder.path,"Audit",workflowId=plan,nodeId="audit",projectId="alpha")
    check(workflow.start(plan,"audit",selected.number).ok)
    check(workflow.ready(plan).map { it.id }==listOf("independent"))
    check(open("执行中").any { it.optInt("number")==selected.number })
    check(directory.tasks("alpha","running",0).getJSONArray("items").objects().single { it.getString("target")==child }.getInt("number")==selected.number)
    check(child !in queued("alpha") && other in queued(""))
    println("PASS dependency waits for parent acceptance, becomes dispatchable, then retains its selected run")
}
