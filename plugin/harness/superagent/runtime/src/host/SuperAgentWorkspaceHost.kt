package com.mindtravel.reduction.plugin.harness.superagent.runtime.host

import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import org.json.JSONObject

interface SuperAgentWorkspaceHost : AutoCloseable {
    fun scope(project: String): String
    fun workspaces(): JSONObject
    fun read(project: String, query: String? = null, offset: Long = 0): JSONObject
    fun change(project: String, id: String, action: String, expectedScope: String? = null,
               authority: WorkspaceAuthorization? = null): JSONObject
    fun panel(request: WorkspacePanelRequest, phone: WorkspaceAuthorization? = null): JSONObject
    fun openFolder(project: String)
    fun refresh()
    fun wake()
}
