package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.loading.tool.CardSnapshot
import com.mindtravel.reduction.runtime.tool.ToolCardSnapshot
import com.mindtravel.reduction.plugin.harness.shared.WorkspaceCardExchange


import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.runtime.api.model.ChatImage
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SessionInfo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.SessionToolIntent
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

class WorkspaceToolReceipts(
    private val binding: DesktopWorkspaceBinding, private val root: File, private val executionFile: (String) -> File
) {
    fun freeze(folder: File, id: String, snapshot: CardSnapshot): ToolCardSnapshot {
        val revision = WorkspaceCardExchange.freezeDelivery(folder, snapshot.toCard(), snapshot.openOriginal)
        return ToolCardSnapshot(id, snapshot.title, snapshot.hash, revision)
    }
    fun toolDirectory(runtime:WorkspaceRuntime,info:SessionInfo)=toolDirectory(runtime,info.id)
    fun inputDirectory(runtime:WorkspaceRuntime,sessionId:String)=File(toolDirectory(runtime,sessionId),"input")
    private fun receiptIdentity(info:SessionInfo,intent:SessionToolIntent)=JSONObject().put("libraryId",binding.libraryId)
        .put("workspaceId",binding.workspace.id).put("workspaceBinding",binding.workspace.bindingId).put("root",root.path)
        .put("sessionId",info.id).put("directory",executionFile(info.directory).path).put("role",info.role.name)
        .put("executionId",intent.executionId).put("requestId",intent.requestId).put("call",intent.call.toJson())
    fun persist(runtime:WorkspaceRuntime,info:SessionInfo,intent:SessionToolIntent,result:HarnessToolResult,
                               snapshots:JSONArray,proofs:JSONArray,folder:File=toolDirectory(runtime,info)) {
        // A late cancellation must not erase the completed side effect's independently committed receipt.
        val record=JSONObject().put("identity",receiptIdentity(info,intent)).put("snapshots",snapshots).put("proofs",proofs)
            .put("at",System.currentTimeMillis())
            .put("toolDirectory",folder.canonicalPath)
            .put("result",JSONObject().put("text",result.text).put("succeeded",result.succeeded).put("errorCode",result.errorCode)
                .put("notificationProject",result.notificationProject).put("completion",result.completion).put("correction",result.correction?.message)
                .put("pictures",JSONArray(result.pictures.map{JSONObject().put("name",it.name).put("mediaType",it.mediaType).put("base64",it.base64)})))
        runtime.store.atomic {
            val previous=runtime.store.get(RECEIPT+intent.executionId)
            check(previous==null || previous is JSONObject && previous.similar(record)) { "Conflicting durable tool receipt" }
            if(previous==null)runtime.store.set(RECEIPT+intent.executionId,record)
        }
    }
    fun recover(runtime: WorkspaceRuntime, info: SessionInfo, intent: SessionToolIntent): HarnessToolResult? {
        val value=runtime.store.get(RECEIPT+intent.executionId) as? JSONObject ?: return null
        require(value.getJSONObject("identity").similar(receiptIdentity(info,intent))) { "Tool receipt belongs to a different invocation" }
        val result=value.getJSONObject("result")
        val images=result.getJSONArray("pictures")
        return HarnessToolResult(result.getString("text"),result.getBoolean("succeeded"),result.nullable("errorCode"),
            (0 until images.length()).map { images.getJSONObject(it).let { image->ChatImage(image.getString("name"),image.getString("mediaType"),image.getString("base64")) } },
            result.nullable("notificationProject"),result.nullable("completion"),result.nullable("correction")?.let(::IllegalStateException))
    }
    fun stored(runtime: WorkspaceRuntime, executionId: String) = runtime.store.get(RECEIPT+executionId) != null
    companion object {
        fun toolDirectory(runtime:WorkspaceRuntime,sessionId:String)=File(runtime.config.stateDirectory,"tool-state/"+key(sessionId))
        private const val RECEIPT="native-tool-receipt:"
        private fun JSONObject.nullable(name:String)=if(!has(name)||isNull(name))null else getString(name)
    }
}
