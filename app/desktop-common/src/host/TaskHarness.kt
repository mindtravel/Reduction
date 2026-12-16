package com.mindtravel.reduction.app.desktopcommon.host

import com.mindtravel.reduction.plugin.standard.settings.AssistantWorkspaceAccess
import com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin
import com.mindtravel.reduction.runtime.api.workflow.WorkspaceAuthorization
import com.mindtravel.reduction.runtime.api.workflow.WorkspacePanelRequest
import com.mindtravel.reduction.runtime.chat.ChatEngine
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture

/** Operations shared by paired devices, workspace clients and delivery services. */
interface TaskHarness : AutoCloseable {
    fun scope(project: String): String
    fun workspaces(): JSONObject
    fun read(project: String, query: String? = null, offset: Long = 0): JSONObject
    fun change(
        project: String, id: String, action: String, expectedScope: String? = null,
        authority: WorkspaceAuthorization? = null,
    ): JSONObject
    fun panel(request: WorkspacePanelRequest, authority: WorkspaceAuthorization? = null): JSONObject
    fun openFolder(project: String)
    fun paperOriginal(project: String, id: String, sha256: String): ByteArray = error("当前 Harness 没有此论文原件")
    fun taskView(action: String, args: JSONObject, paired: Boolean): Any? = null
    fun questions(): JSONArray
    fun ask(project: String, turn: String, prompt: String, choices: List<String>, subjectContext: String = ""): JSONObject
    fun answer(args: JSONObject, origin: String, authority: WorkspaceAuthorization? = null): JSONObject
    fun deliverQueuedAnswers()

    fun pending(source: String): JSONArray
    fun acknowledge(source: String, id: String, receipt: JSONObject?): Boolean
    fun refresh()
    fun wake()

    /** The four counts on a folder row; the same object each [workspaces] row carries as `taskCounts`. */
    fun taskCounts(project: String): JSONObject

    /** Host capabilities used by conversation tools in addition to the paired task protocol. */
    fun bindAssistant(origin: DispatchOrigin?, turn: String, access: AssistantWorkspaceAccess, target: String,
                      notify: Boolean = true, authority: WorkspaceAuthorization? = null): AssistantToolsBinding
    fun updatePermissions(current: AppSettings, proposed: AppSettings, save: () -> Unit) = save()

    /** The engine that answers chat for this instance, or null to keep the host's normal engine. */
    fun conversation(): ChatEngine? = null
    /** Effective local selections for settings. Never expose paths, prompts or account data. */
    fun agentConfiguration(): JSONObject = JSONObject()
    /** Resolves after the local model catalog finished one bounded discovery. */
    fun refreshModelCatalog(): CompletableFuture<Unit> = CompletableFuture.completedFuture(Unit)
    /** Save the semantic role -> provider/model choices for this workspace and read them back. */
    fun saveRoleModels(request: JSONObject): JSONObject = error("当前工作区不支持保存角色模型")
    /** Work still running or waiting inside this harness, for the full-exit confirmation. */
    fun pendingWork(): JSONArray = JSONArray()
}
