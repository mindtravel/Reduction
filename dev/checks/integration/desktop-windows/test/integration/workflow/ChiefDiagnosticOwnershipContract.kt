package com.mindtravel.reduction.checks.desktopwindows.integration.workflow

import com.mindtravel.reduction.logging.runtimeadapter.span

import com.mindtravel.reduction.runtime.chat.model.ChatGateway
import com.mindtravel.reduction.runtime.chat.model.ChatRequest

import com.mindtravel.reduction.plugin.model.routing.DiagnosticChatGateway

import com.mindtravel.reduction.runtime.workspace.objects

import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceCardCommand
import com.mindtravel.reduction.plugin.tool.workspace.WorkspaceFileToolProvider

import com.mindtravel.reduction.plugin.harness.legacy.host.chief.bindChiefDiagnosticContext

import com.mindtravel.reduction.runtime.loading.tool.ChatTool
import com.mindtravel.reduction.runtime.loading.tool.ToolExecution
import com.mindtravel.reduction.runtime.api.diagnostics.DiagnosticSpan
import com.mindtravel.reduction.logging.diagnostics.DiagnosticLog
import com.mindtravel.reduction.logging.diagnostics.DiagnosticVerifier
import com.mindtravel.reduction.runtime.tool.registry.ToolRegistry
import com.mindtravel.reduction.runtime.api.model.ChatMessage
import com.mindtravel.reduction.runtime.api.model.ChatStreamEvent
import com.mindtravel.reduction.runtime.api.model.DiagnosticMaterials
import com.mindtravel.reduction.runtime.api.model.Role
import com.mindtravel.reduction.runtime.api.model.ToolParam
import com.mindtravel.reduction.runtime.api.model.ToolSpec
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Uses the production binding/registry/CLI adapters; no optional plugin supplies a missing parent. */
internal fun verifyChiefDiagnosticOwnership(temp: File) {
    val folder=File(temp,"chief-diagnostic-ownership")
    DiagnosticLog(folder,"ownership-contract").use { log ->
        val root=log.span("ownership","workspace",JSONObject().put("ticket","fixture-ticket").put("epoch",1))
        root.event("trace.started",JSONObject().put("profile","system").put("profileVersion",2)
            .put("conditions",JSONObject().put("uiSubscribed",false).put("remoteExpected",false)))
        val node=requireNotNull(bindChiefDiagnosticContext(root,"workspace.node","node",
            JSONObject().put("node","node-1").put("attempt",1).put("actor","staff"),
            JSONObject().put("node","node-1").put("attempt",1).put("actor","staff").put("model","fixture-model")
                .put("harness","builtin").put("harnessVersion",1).put("status","running")))
        val model=requireNotNull(bindChiefDiagnosticContext(root,"workspace.model","model",
            facts=JSONObject().put("model","fixture-model").put("provider","fixture")))
        val chief=requireNotNull(bindChiefDiagnosticContext(root,"chief.submit_plan","chief_response",
            facts=JSONObject().put("role","chief").put("tool","submit_plan").put("model","fixture-model").put("provider","fixture")))
        val gateway=DiagnosticChatGateway(object:ChatGateway {
            override fun stream(request:ChatRequest,onEvent:(ChatStreamEvent)->Unit) {
                request.diagnostic!!.event("model.wire.request",JSONObject().put("boundary","fixture.local")
                    .put("body",JSONObject().put("messages",JSONArray(request.messages.map { it.toJson() }))))
                request.diagnostic!!.event("model.wire.response",JSONObject().put("boundary","fixture.local")
                    .put("body",JSONObject().put("text","observed fixture result")))
                onEvent(ChatStreamEvent.Content("observed fixture result"))
                onEvent(ChatStreamEvent.Finished("stop"))
                onEvent(ChatStreamEvent.Done)
            }
        })
        for(context in listOf(node,model,chief)) {
            val messages=listOf(ChatMessage(Role.USER,"fixture request"))
            gateway.stream(ChatRequest("", "fixture-model",messages,emptyList(),modelPlugin="fixture",diagnostic=context,
                diagnosticSources=DiagnosticMaterials.snapshot(messages,"fixture",context.spanId))) {}
        }

        lateinit var cli: WorkspaceCardCommand
        var cliParent: DiagnosticSpan? = null
        val observed=mutableListOf<Pair<String,DiagnosticSpan?>>()
        val card=object:ChatTool {
            override val spec=ToolSpec("card","Read-only fixture card",listOf(ToolParam("card","fixture card",required=true)))
            override fun execute(argumentsJson:String):String {
                val args=JSONObject(argumentsJson)
                check(args.getJSONObject("do").getBoolean("source"))
                return JSONObject().put("id","fixture-card").put("name","fixture").put("revision","body")
                    .put("lifecycleRevision","lifecycle").put("source","retained").toString()
            }
        }
        val shell=object:ChatTool {
            override val spec=ToolSpec("shell","Fixture shell-to-CARD bridge",listOf(ToolParam("command","CLI frame",required=true)))
            override fun execute(argumentsJson:String)=executeWithOutcome(argumentsJson).text
            override fun executeWithOutcome(argumentsJson:String):ToolExecution =
                cli.execute(JSONObject(JSONObject(argumentsJson).getString("command")),requireNotNull(cliParent))
        }
        val registry=ToolRegistry(listOf(shell,card),diagnostic=node,observe={name,raw,context,execute->
            observed+=name to context
            if(name=="shell") {
                val before=cliParent
                cliParent=context
                try { execute(raw) } finally { cliParent=before }
            } else execute(raw)
        })
        cli=WorkspaceFileToolProvider.cardCommand { args,parent -> registry.executeWithOutcome("card",args.toString(),parentDiagnostic=parent) }
        val result=registry.executeWithOutcome("shell",JSONObject().put("command",JSONObject()
            .put("argv",JSONArray(listOf("card","read","fixture"))).toString()).toString())
        check(result.status==ToolExecution.Status.SUCCEEDED)
        check(observed.map { it.first }==listOf("shell","card")) { "Nested CARD must pass through the same registry observation and authorization path" }
        val shellCall=requireNotNull(observed[0].second)
        val cardCall=requireNotNull(observed[1].second)
        check(shellCall.parentSpanId==node.spanId)
        check(cardCall.parentSpanId==shellCall.spanId)
        check(cardCall.businessRefs.getString("parentExecutionCallId")==shellCall.businessRefs.getString("executionCallId"))
        check(cardCall.businessRefs.isNull("modelCallId")) { "A CLI-produced call must not pretend to be a direct model declaration" }
        root.event("trace.finished",JSONObject().put("result","ok"),"ok")
        val rows=log.readTrace(root.traceId).objects()
        val bound=rows.filter { it.getString("eventType")=="task.context.bound" }.associateBy { it.getString("spanId") }
        check(bound.keys.containsAll(listOf(node.spanId,model.spanId,chief.spanId)))
        check(rows.none { it.getString("eventType").contains("plugin.linked") })
        for(request in rows.filter { it.getString("eventType")=="model.request" })
            check(request.getString("parentSpanId") in bound)
        val intact=log.verifyTrace(root.traceId)
        check(intact.getBoolean("complete")) { intact.toString(2) }
        val broken=log.readTraceReport(root.traceId)
        broken.put("events",JSONArray(rows.filter { it.getString("eventType")!="task.context.bound" }))
        val rejected=DiagnosticVerifier(log).verifySnapshot(broken)
        check(!rejected.getBoolean("complete") && rejected.getJSONArray("gaps").objects().any { it.getString("code")=="parent_unobserved" })
        println("PASS explicit builtin node/model parent facts, nested CLI registry authorization and rejection of missing parents")
    }
}
