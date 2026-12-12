package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.runtime.workspace.objects



import com.mindtravel.reduction.plugin.harness.legacy.host.staff.StaffDirectory

import com.mindtravel.reduction.plugin.harness.legacy.core.AgentRuns
import com.mindtravel.reduction.plugin.harness.legacy.core.AgentWorkflow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyScopedPlanGraph(
    directory: StaffDirectory, runs: AgentRuns, workflow: AgentWorkflow, current: File, previous: File,
    nested: File, bindAlpha: (File) -> Unit
) {
    val plan = "shared-plan"
    val hidden = listOf("foreign", "old", "moved", "nested", "mislabelled")
    val ids = listOf("first") + hidden + listOf("last", "unassigned")
    val definition = JSONArray(ids.map { id ->
        JSONObject().put("id", id).put("title", "Title-" + id).put("task", "PRIVATE-TASK-" + id)
            .put("deps", JSONArray(if (id == "last") listOf("first") + hidden else emptyList()))
    })
    check(workflow.define(plan, "PRIVATE-PLAN-TITLE", definition.toString()).ok)
    fun run(id: String, project: String, dir: File) =
        runs.add("fixture-" + id, dir.name, dir.path, "PRIVATE-INPUT-" + id, projectId = project,
            workflowId = plan, nodeId = id)
    fun complete(id: String, project: String, dir: File) {
        val attempt = run(id, project, dir)
        check(workflow.start(plan, id, attempt.number).ok)
        runs.end(attempt, AgentRuns.DONE, "PRIVATE-RESULT-" + id)
        check(workflow.finish(plan, id, attempt.number, true, "PRIVATE-RESULT-" + id).ok)
        check(workflow.accept(plan, id, "PRIVATE-EVIDENCE-" + id).ok)
    }
    complete("first", "", current) // Historical record with an unambiguous owner by path.
    complete("foreign", "beta", nested)
    complete("old", "alpha", previous)
    runs.end(run("moved", "alpha", current), AgentRuns.FAILED)
    complete("moved", "beta", nested)
    complete("nested", "alpha", nested)
    complete("mislabelled", "beta", current)
    complete("last", "alpha", current)

    fun scope(list: JSONArray) = list.objects().single { it.getString("id") == "alpha" }.getString("scope")
    fun read(token: String, anchor: String) = directory.dependencyRecord(JSONObject()
        .put("project", "alpha").put("scope", token).put("kind", "node").put("planId", plan)
        .put("nodeId", anchor).put("view", "dependencies")).getJSONArray("nodes").objects()

    bindAlpha(current)
    val token = scope(directory.phoneDirectory())
    check(scope(directory.directory()) == token)
    val visible = read(token, "last")
    check(visible.map { it.getString("id") } == listOf("first", "last"))
    check(visible.all { it.keySet() == setOf("id", "title", "label", "status", "deps") })
    check(visible.all { it.getString("status") == AgentWorkflow.DONE && it.getString("label").isNotBlank() })
    check(visible.first().getJSONArray("deps").length() == 0)
    val deps = visible.last().getJSONArray("deps")
    check(deps.length() == 1 && deps.getString(0) == "first")
    check("PRIVATE-" !in visible.toString())
    for (anchor in hidden + listOf("unassigned", "unknown")) check(read(token, anchor).isEmpty())

    bindAlpha(previous)
    check(runCatching { read(token, "last") }.isFailure)
    val rebound = scope(directory.directory())
    check(rebound != token && read(rebound, "last").isEmpty())
    check(read(rebound, "old").single().getString("id") == "old")
    println("PASS scoped workflow graph retains visible edges, hides foreign and stale current runs, and rejects a stale binding")
}
