package com.mindtravel.reduction.runtime.api.workflow

import org.json.JSONArray
import org.json.JSONObject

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
    fun answerSource(version: String): String?
    fun answerAuthorization(version: String): () -> Boolean
    fun deliverQueuedAnswers()

    fun pending(source: String): JSONArray
    fun acknowledge(source: String, id: String, receipt: JSONObject?): Boolean
    fun refresh()
    fun wake()
}
