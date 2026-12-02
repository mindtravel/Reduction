package com.mindtravel.reduction.superagent.host

import com.mindtravel.reduction.core.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.core.workflow.WorkspacePanelRequest
import org.json.JSONArray
import org.json.JSONObject

interface SuperAgentWorkspaceHost : AutoCloseable {
    fun scope(project: String): String
    fun workspaces(): JSONObject
    fun read(project: String, query: String? = null, offset: Long = 0): JSONObject
    fun change(project: String, id: String, action: String, expectedScope: String? = null,
               authority: WorkspaceAuthorization? = null): JSONObject
    fun panel(request: WorkspacePanelRequest, phone: WorkspaceAuthorization? = null): JSONObject
    fun openFolder(project: String)
    fun attentionQuestions(): List<JSONObject>
    fun answerAttention(args: JSONObject, origin: String, authority: WorkspaceAuthorization?): JSONObject
    fun pending(source: String): JSONArray
    fun acknowledge(source: String, id: String, receipt: JSONObject?): Boolean
    fun refresh()
    fun wake()
}
