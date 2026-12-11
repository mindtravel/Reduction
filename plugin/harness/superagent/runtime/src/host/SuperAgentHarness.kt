package com.mindtravel.reduction.plugin.harness.superagent.runtime.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.api.workflow.TaskHarness
import org.json.JSONArray
import org.json.JSONObject

/** The neutral task harness over one native workspace host. */
class SuperAgentHarness<R : SuperAgentWorkspaceHost>(createRuntime: () -> R) : TaskHarness {
    val runtime: R = createRuntime()

    override fun scope(project: String) = runtime.scope(project)
    override fun workspaces() = runtime.workspaces()
    override fun read(project: String, query: String?, offset: Long) = runtime.read(project, query, offset)
    override fun change(project: String, id: String, action: String, expectedScope: String?, authority: WorkspaceAuthorization?) =
        runtime.change(project, id, action, expectedScope, authority)
    override fun panel(request: WorkspacePanelRequest, authority: WorkspaceAuthorization?) = runtime.panel(request, authority)
    override fun openFolder(project: String) = runtime.openFolder(project)

    override fun questions(): JSONArray = JSONArray()
    override fun ask(project: String, turn: String, prompt: String, choices: List<String>, subjectContext: String): JSONObject =
        error("这个 Harness 不接收助手提问")
    override fun answer(args: JSONObject, origin: String, authority: WorkspaceAuthorization?): JSONObject =
        error("这个 Harness 没有待答问题")
    override fun answerSource(version: String): String? = null
    override fun answerAuthorization(version: String): () -> Boolean = { true }
    override fun deliverQueuedAnswers() = Unit

    override fun pending(source: String) = JSONArray()
    override fun acknowledge(source: String, id: String, receipt: JSONObject?) = false
    override fun refresh() = runtime.refresh()
    override fun wake() = runtime.wake()
    override fun close() = runtime.close()
}
