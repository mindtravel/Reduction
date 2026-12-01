package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.workflow.ChiefDispatchOrigin
import com.mindtravel.reduction.core.settings.AppSettings
import com.mindtravel.reduction.feature.chat.model.tools.ActivityTarget
import com.mindtravel.reduction.feature.chat.model.tools.AgentActivity
import com.mindtravel.reduction.superagent.assistant.AssistantToolsBinding
import org.json.JSONArray
import org.json.JSONObject

/** Task and question operations shared by the desktop, paired phone and Assistant. */
internal interface TaskHarness : AutoCloseable {
    fun bindAssistant(
        origin: ChiefDispatchOrigin?, turn: String, access: AssistantWorkspaceAccess,
        target: String, notify: Boolean = true, authority: PhoneWorkspaceAuthorization? = null,
    ): AssistantToolsBinding

    fun scope(project: String): String
    fun workspaces(): JSONObject
    fun read(project: String, query: String? = null, offset: Long = 0): JSONObject
    fun change(
        project: String, id: String, action: String, expectedScope: String? = null,
        authority: PhoneWorkspaceAuthorization? = null,
    ): JSONObject
    fun panel(request: WorkspacePanelRequest, authority: PhoneWorkspaceAuthorization? = null): JSONObject
    fun openFolder(project: String)
    fun paperOriginal(project: String, id: String, sha256: String): ByteArray = error("当前 Harness 没有此论文原件")
    fun taskView(action: String, args: JSONObject, paired: Boolean): Any? = null
    fun activity(limit: Int): String = AgentActivity.json(emptyList(), finishedLimit = limit)
    fun activityDetail(target: ActivityTarget): String = error("当前 Harness 没有此执行记录")
    fun updatePermissions(current: AppSettings, proposed: AppSettings, save: () -> Unit) = save()

    fun questions(): JSONArray
    fun ask(project: String, turn: String, prompt: String, choices: List<String>, subjectContext: String = ""): JSONObject
    fun answer(args: JSONObject, origin: String, authority: PhoneWorkspaceAuthorization? = null): JSONObject
    fun answerSource(version: String): String?
    fun answerAuthorization(version: String): () -> Boolean
    fun deliverQueuedAnswers()

    fun pending(source: String): JSONArray
    fun acknowledge(source: String, id: String, receipt: JSONObject?): Boolean
    fun refresh()
    fun wake()
}
