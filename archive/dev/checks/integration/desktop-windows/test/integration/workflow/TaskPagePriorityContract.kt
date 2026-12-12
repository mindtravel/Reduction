package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory

import com.mindtravel.reduction.data.storage.JdbcLedger
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import org.json.JSONObject
import java.io.File

internal fun verifyTaskPagePriority(directory: StaffDirectory, runs: AgentRuns, root: File, orderFile: File) {
    val project = "priority"
    fun run(title: String) = runs.add(title, root.name, root.path, title, projectId = project, taskTitle = title)
    run("live")
    runs.end(run("failed"), AgentRuns.FAILED)
    val linked = run("queue scope")
    runs.end(linked, AgentRuns.DONE)
    val completed = (1..31).map { "closed-" + it.toString().padStart(2, '0') }
    JdbcLedger(orderFile).transaction { sql ->
        fun order(id: String, stage: String, updated: Int) {
            sql.execute("INSERT INTO delivery_order(id,project,title,deliverable,acceptance,topic,stage,updated) VALUES(?,?,?,?,?,?,?,?)",
                id, project, id, "deliverable", "check", "unknown", stage, updated.toString())
            if (id == "queued") {
                sql.execute("INSERT INTO member(target,source_project,order_id) VALUES(?,?,?)", "task/${linked.number}", project, id)
            } else {
                sql.execute("INSERT INTO order_evidence(request,order_id,root,source,note,target,at) VALUES(?,?,?,?,?,?,?)",
                    id, id, root.path, "test", "scoped", "", "1")
            }
        }
        order("review-b", "review", 1)
        order("review-a", "review", 1)
        order("review-newer", "review", 2)
        order("queued", "open", 3)
        completed.forEachIndexed { index, id -> order(id, "done", 100 + index) }
    }
    val reviews = listOf("review-newer", "review-a", "review-b")
    val expected = listOf("live", "failed") + reviews + "queued" + completed.reversed()
    val scope = directory.phoneDirectory().objects().single { it.getString("id") == project }.getString("scope")
    val desktop = { filter: String, offset: Int -> directory.tasks(project, filter, offset, overview = true) }
    val phone = { filter: String, offset: Int -> directory.phoneTasks(JSONObject().put("project", project)
        .put("scope", scope).put("filter", filter).put("offset", offset).put("overview", true)) }
    for (query in listOf(desktop, phone)) {
        fun titles(filter: String, offset: Int = 0) = query(filter, offset).getJSONArray("items").objects().map { it.getString("title") }
        check(titles("all") == expected.take(30)) { "Older actionable tasks must appear on page one" }
        check(titles("all", 30) == expected.drop(30))
        check(titles("attention") == listOf("failed") + reviews)
        check(titles("running") == listOf("live") && titles("queued") == listOf("queued"))
        check(titles("done") + titles("done", 30) == completed.reversed())
    }
    println("PASS desktop and scoped phone directories rank running, attention, review and queued work before completed history across pages")
}
