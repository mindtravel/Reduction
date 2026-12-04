package com.mindtravel.reduction.runtime.loading.settings

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import org.json.JSONObject
import org.json.JSONArray
import java.util.UUID

/** Configuration commits and actual invocation results are different observations. */
class PluginDiagnostics private constructor(val context: DiagnosticSpan?, private val identity: String, private val generation: String,
    private val runtimeScope: String = "synchronous_tool_invocation") {
    val operationId get()=generation
    var pendingRegistered=false
        internal set
    private var requests=JSONArray()
    fun metadata(action: String, state: JSONObject): JSONObject = JSONObject().put("operationId",generation)
        .put("identity",identity).put("action",action).put("traceId",context?.traceId ?: "plugin-config-$generation")
        .put("spanId",context?.spanId ?: UUID.nameUUIDFromBytes((generation+".span").toByteArray()).toString())
        .put("requests",JSONArray(requests.toString())).putOpt("stateRef",context?.json(state,"plugin-configuration-proposed"))
    fun savedEvent(action: String, state: JSONObject, receipt: JSONObject, reference: JSONObject): JSONObject? = context?.let { trace ->
        trace.prepare("plugin.configuration.saved",fields().put("action",action).put("state",state)
            .put("receipt",trace.json(receipt,"plugin-configuration-owner-receipt")).put("businessReceipt",reference)
            .put("configurationSha256",receipt.getString("configurationSha256")),"ok","$generation-saved",receipt.getString("readbackAtUtc"))
    }
    internal fun unknownEvent(action: String, receipt: JSONObject, reference: JSONObject): JSONObject? = context?.prepare(
        "plugin.configuration.unknown",fields().put("action",action).put("observation",receipt)
            .put("businessReceipt",reference),"effect_unknown","$generation-unknown",receipt.getString("readbackAtUtc"))
    fun configurationFailed(action: String, error: Throwable) { context?.failure("plugin.configuration.failed",error,fields().put("action",action)) }
    fun runtimeReturned(result: String, status: String) {
        context?.event("plugin.ready",fields().put("scope",runtimeScope)
            .put("observation","plugin_entrypoint_returned"))
        context?.event("plugin.released",fields().put("scope",runtimeScope)
            .put("result",result).put("status",status).put("observation","invocation_returned"),status)
    }
    fun runtimeFailed(error: Throwable) { context?.failure("plugin.failed",error,fields().put("scope",runtimeScope)) }
    private fun fields()=JSONObject().put("identity",identity).put("generation",generation)
    companion object {
        fun configuration(log: DiagnosticLog?, identity: String, action: String, input: JSONObject): PluginDiagnostics {
            val id=UUID.randomUUID().toString()
            val trace=log?.span("plugin-config-$id","plugin.configuration",JSONObject().put("pluginId",identity).put("operationId",id))
            val observer=PluginDiagnostics(trace,identity,id)
            if(trace!=null && log!=null) {
                observer.requests.put(trace.prepare("trace.started",JSONObject().put("profile","plugin_configuration").put("profileVersion",2)
                    .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)),eventId="$id-started"))
                observer.requests.put(trace.prepare("plugin.configuration.requested",observer.fields().put("action",action).put("input",input),eventId="$id-requested"))
                for(i in 0 until observer.requests.length()) log.publish(observer.requests.getJSONObject(i))
            }
            return observer
        }
        internal fun restore(log: DiagnosticLog, metadata: JSONObject): PluginDiagnostics {
            val id=metadata.getString("operationId")
            val trace=log.span(metadata.getString("traceId"),"plugin.configuration",JSONObject().put("pluginId",metadata.getString("identity"))
                .put("operationId",id),spanId=metadata.getString("spanId"))
            return PluginDiagnostics(trace,metadata.getString("identity"),id).also { it.requests=metadata.getJSONArray("requests") }
        }
        fun runtime(log: DiagnosticLog?, identity: String, generation: String, input: String,
                    parent: DiagnosticSpan? = null, scope: String = "synchronous_tool_invocation"): PluginDiagnostics {
            val refs=JSONObject().put("pluginId",identity).put("generation",generation)
            val trace=parent?.relatedTrace(component="plugin.runtime",refs=refs,relation="plugin_invocation")
                ?: log?.span("plugin-run-"+UUID.randomUUID(),"plugin.runtime",refs.put("originKnown",false))
            val observer=PluginDiagnostics(trace,identity,generation,scope)
            trace?.event("trace.started",JSONObject().put("profile","plugin").put("profileVersion",2)
                .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
            if(parent!=null && trace!=null) {
                val call=parent.businessRefs.optString("executionCallId")
                val event=when { call.isNotBlank() -> "tool.plugin.linked"; parent.businessRefs.optString("requestId").isNotBlank() -> "model.plugin.linked"; else -> "plugin.invocation.linked" }
                parent.event(event,JSONObject().put("pluginTraceId",trace.traceId).put("pluginId",identity).put("scope",scope)
                    .putOpt("executionCallId",call.takeIf(String::isNotBlank)))
            }
            trace?.event("plugin.requested",observer.fields().put("scope",scope).put("input",input))
            return observer
        }
    }
}
