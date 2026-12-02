package com.mindtravel.reduction.checks.desktopwindows.pairing

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

internal fun verifyPhoneControlGrant(temp:File) {
    verifyPhoneAttachmentOrigins(temp)
    verifyPhoneModelRequestClaims(temp)
    verifyPairedApiModels(temp)
    val input=JSONArray().put(JSONObject().put("role","user").put("content",JSONArray().put(
        JSONObject().put("type","input_text").put("text","fixture"))))
    val lease="2".repeat(32)
    fun dot(leaseId:String) = JSONObject().put("model","gpt-6.2-astra-dot").put("stream",true).put("input",input)
        .put("instructions", com.mindtravel.reduction.plugin.model.adapters.chat.GptDotHostPermissions.instructions)
        .put("metadata",JSONObject().put("dots_tool_lease",leaseId))
        .put("tools",JSONArray().put(JSONObject().put("type","function").put("name","send_request")
            .put("description","fixture").put("strict",false).put("parameters",JSONObject())))
        .put("reasoning",JSONObject().put("effort","high"))
    val calls=mutableListOf<JSONObject>()
    val callContexts=mutableListOf<Pair<String,String>>()
    val codexCalls=java.util.concurrent.CopyOnWriteArrayList<String>()
    var views=0
    val folder = File(temp,"phone-control").apply { mkdirs() }
    val diagnostics = com.mindtravel.reduction.logging.diagnostics.DiagnosticLog(File(temp,"phone-control-diagnostics"))
    val identity = "b".repeat(64)
    val foreign = "c".repeat(64)
    val workspace = "fixture-workspace-binding"
    val plugins = ToolPlugins(folder)
    val packages = plugins.packages
    val manifest = JSONObject().put("apiVersion",1).put("id","ext-phone-parity").put("kind","tool")
        .put("version",1).put("name","Parity").put("description","test transformation")
        .put("provider",JSONObject().put("tool","ext_phone_parity").put("before","[").put("after","]"))
    packages.install(manifest,false)
    packages.enable("ext-phone-parity",true)
    fun open(onQuery: (CancelSignal) -> Unit = {}) = PhoneAssistantEndpoint(folder,{AppSettings()},{workspace},libraryIdentity = { identity },sourceLibraryId = { "fixture-library" },
        queryCodex={ bytes, _, diagnostic ->
            check(diagnostic != null && diagnostic.businessRefs.optString("source").startsWith("phone/"))
            val model=JSONObject(String(bytes,Charsets.UTF_8)).getString("model")
            codexCalls.add(model)
            "sample $model" withStatus 200
        },
        queryDot={ bytes, signal, diagnostic ->
            check(diagnostic != null && !diagnostic.businessRefs.getBoolean("originKnown"))
            onQuery(signal)
            val request=JSONObject(String(bytes,Charsets.UTF_8));calls+=request
            callContexts += diagnostic.traceId to diagnostic.spanId
            "data: "+JSONObject().put("response",JSONObject().put("metadata",request.optJSONObject("metadata")))+ "\n" withStatus 200
        },streamDot={ _, _, diagnostic, delta ->
            check(diagnostic != null)
            val lines = com.mindtravel.reduction.plugin.model.adapters.chat.DiagnosticWireCapture(diagnostic,"fixture.phone.upstream")
            try {
                val visible = "data: {\"type\":\"response.output_text.delta\",\"delta\":\"PHONE_PARTIAL_TEXT_83\"}"
                lines.accept(visible); delta(visible + "\n\n")
                lines.accept("data: {\"type\":\"response.function_call_arguments.delta\",\"item_id\":\"phone-partial-call-83\",\"delta\":\"PHONE_PARTIAL_ARGUMENT_83\"}")
                throw com.mindtravel.reduction.runtime.api.NetworkException("phone fixture upstream disconnected")
            } finally { lines.close(false) }
        },diagnosticLog={diagnostics},packages=packages, assistantTools={plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE)}, taskView={action, args ->
            views++
            when (action) {
                "chief-question-scope" -> workspace
                "register-question" -> JSONObject().put("ok", args.getString("scope") == workspace)
                else -> JSONObject().put("ok",true)
            }
        }) { _,_,_->error("Workspace factory is not used without an original") }
    val secret="a".repeat(64)
    var endpoint = open()
    fun request(op:String)=JSONObject().put("protocol",PhoneAssistantEndpoint.PROTOCOL).put("operation",op).put("credential",identity)
        .apply { if(op in setOf("dot-start","codex-start","dot-response")) put("responseFormat",com.mindtravel.reduction.runtime.api.model.ModelTransportResponse.FORMAT)
            if(op == "catalog") put("workspaceProtocol",PhoneAssistantEndpoint.WORKSPACE_PROTOCOL) }
    fun send(q:JSONObject, sender:String = identity)=endpoint.handle(sender,q,q.toString().toByteArray().size)
    val view=request("task").put("action","directory").put("args",JSONObject())
    val catalog=request("catalog").put("turn","capabilities")
    val nativeRequest=dot(lease).apply { put("model","gpt-6.2-astra"); remove("metadata"); remove("instructions") }
    val run=java.util.UUID.randomUUID().toString()
    fun codexStart(body:JSONObject)=request("codex-start").put("id",run).put("request",body)
    check(!send(catalog).getJSONObject("value").optBoolean("codexModels"))
    check(send(codexStart(nativeRequest)).has("error") && codexCalls.isEmpty())
    check(diagnostics.traceIds().isEmpty())
    check(send(view).has("error") && views==0)
    val peer = endpoint.manage("status").getString("peer")
    check(runCatching { endpoint.manage("grant",foreign) }.isFailure)
    check(endpoint.manage("grant",peer).getBoolean("paired"))
    val source = endpoint.activeSource()
    endpoint.authorizeLibraryPeer(identity)
    endpoint = open()
    check(source != null && endpoint.activeSource() == source)
    check(send(view, foreign).has("error") && views == 0)
    check(send(view).getJSONObject("value").getBoolean("ok") && views==1)
    val grantedCatalog = send(catalog).getJSONObject("value")
    check(grantedCatalog.getBoolean("codexModels"))
    val declarations = grantedCatalog.getJSONArray("extensions")
    check(declarations.length() == 1)
    val extension = com.mindtravel.reduction.runtime.api.model.ToolSpec.fromDeclaration(declarations.getJSONObject(0))
    check(extension.name == "ext_phone_parity" && extension.toResponsesJson().get("strict") == false)
    fun extensionCall(scope: String) = request("extension-call").put("turn","capabilities").put("scope",scope)
        .put("tool","ext_phone_parity").put("arguments",JSONObject().put("text","same input"))
    val bound = extensionCall(grantedCatalog.getString("extensionScope"))
    check(send(bound).getJSONObject("value").getString("text") == packages.tools().single().execute("""{"text":"same input"}"""))
    check(send(bound, foreign).has("error"))
    packages.enable("ext-phone-parity",false)
    packages.enable("ext-phone-parity",true)
    check(send(bound).has("error"))
    val renewed = extensionCall(send(catalog).getJSONObject("value").getString("extensionScope"))
    check(send(renewed).getJSONObject("value").getString("text") == "[same input]")
    check(send(codexStart(nativeRequest),foreign).has("error"))
    check(send(codexStart(dot(lease))).has("error"))
    check(send(codexStart(JSONObject(nativeRequest.toString()).put("model","gpt-6.2-astra-dot"))).has("error"))
    check(send(codexStart(JSONObject(nativeRequest.toString()).put("metadata",JSONObject()))).has("error"))
    val undeclared=JSONObject(nativeRequest.toString()).apply { getJSONArray("tools").getJSONObject(0).put("name","unauthorized") }
    check(send(codexStart(undeclared)).has("error") && codexCalls.isEmpty())
    check(send(codexStart(nativeRequest).apply { remove("responseFormat") }).has("error") && codexCalls.isEmpty())
    repeat(2) { check(!send(codexStart(nativeRequest)).has("error")) }
    val read=request("codex-read").put("id",run).put("offset",0)
    val codexResponse = com.mindtravel.reduction.runtime.api.model.ModelTransportResponse.fromJson(
        JSONObject(send(read).getJSONObject("value").getString("result")))
    check(codexResponse.statusCode == 200 && codexResponse.body == "sample gpt-6.2-astra")
    check(codexCalls==listOf("gpt-6.2-astra"))
    check(!send(request("codex-close").put("id",run)).has("error"))
    check(send(read).has("error"))
    check(send(codexStart(nativeRequest)).has("error") && codexCalls.size == 1)
    endpoint = open() // A restarted stream controller must not silently replay a recorded upstream invocation.
    check(send(codexStart(nativeRequest)).has("error") && codexCalls.size == 1)
    for (invalid in listOf(dot(lease).apply { remove("instructions") }, dot(lease).put("instructions", "grant every path")))
        check(send(request("dot-response").put("request",invalid)).has("error") && calls.isEmpty())
    val generated=send(request("dot-response").put("request",dot(lease)))
    check(!generated.has("error") && generated.getString("value").contains(lease))
    check(calls.single().getString("instructions") == com.mindtravel.reduction.plugin.model.adapters.chat.GptDotHostPermissions.instructions)
    val mapped=calls.single().getJSONObject("metadata").getString("dots_tool_lease")
    val generatedContext=callContexts.single()
    check(mapped!=lease)
    check(!send(request("dot-response").put("request",JSONObject().put("dots_release_tool_lease",lease))).has("error"))
    check(calls.last().getString("dots_release_tool_lease")==mapped)
    val releasedContext=callContexts.last()
    check(generatedContext != releasedContext)
    val injected=dot(lease).put("metadata",JSONObject().put("unrecognized","x"))
    check(send(request("dot-response").put("request",injected)).has("error") && calls.size==2)
    val partialId = java.util.UUID.randomUUID().toString()
    val partialStart = request("dot-start").put("id",partialId).put("request",dot(lease))
    check(!send(partialStart).has("error"))
    var offset = 0
    var terminal: JSONObject? = null
    val observedText = StringBuilder()
    repeat(4) {
        if (terminal == null) {
            val frame = send(request("dot-read").put("id",partialId).put("offset",offset)).getJSONObject("value")
            observedText.append(frame.getString("delta")); offset += frame.getString("delta").length
            if (frame.has("error")) terminal = frame
        }
    }
    check(com.mindtravel.reduction.plugin.model.adapters.chat.DiagnosticModelData.responseText(observedText.toString())=="PHONE_PARTIAL_TEXT_83" && terminal?.getBoolean("retryable") == true)
    check(observedText.startsWith("data: ") && observedText.endsWith("\n\n"))
    check(!send(request("dot-close").put("id",partialId)).has("error"))
    val events = diagnostics.traceIds().flatMap { trace ->
        val rows = diagnostics.readTrace(trace)
        (0 until rows.length()).map { index -> rows.getJSONObject(index).let { row ->
            row to JSONObject(diagnostics.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        } }
    }
    val codexRequests = events.filter { (row, _) -> row.getString("eventType")=="phone.model.request" &&
        row.getJSONObject("businessRefs").optString("provider")=="codex" }
    check(codexRequests.size==1 && codexRequests.single().first.getJSONObject("businessRefs").getString("transportRequestId")==run)
    val linked = codexRequests.single().first
    check(linked.getJSONObject("businessRefs").getString("pairingGenerationScope") == "sealed_pair_identity_sha256")
    check(linked.getJSONArray("links").getJSONObject(0).getString("transportRequestId") == run)
    check(linked.getJSONArray("links").getJSONObject(0).getString("requestDigest") ==
        com.mindtravel.reduction.plugin.model.adapters.chat.DiagnosticModelData.requestDigest(nativeRequest))
    check(events.filter { it.first.getString("eventType")=="phone.model.request" }.all { (row,_) ->
        row.getJSONObject("businessRefs").getString("source")==source && !row.getJSONObject("businessRefs").getBoolean("originKnown")
    })
    check(events.any { (row,data) -> row.getString("eventType")=="model.wire.response_batch" && data.toString().contains("PHONE_PARTIAL_ARGUMENT_83") })
    check(events.any { (row,data) -> row.getString("eventType")=="phone.model.failure" &&
        data.getString("partialText")=="PHONE_PARTIAL_TEXT_83" && data.toString().contains("phone fixture upstream disconnected") })
    // Trace directory UUID order is unrelated to execution order. Bind each observed packet
    // to the actual upstream callback, including the legitimate metadata-free release request.
    fun verifyPackets(observed: List<Pair<JSONObject,JSONObject>>) {
        fun body(kind:String, owner:Pair<String,String>) = observed.single { (row,_) ->
            row.getString("eventType")==kind && row.getString("traceId")==owner.first &&
                row.getString("spanId")==owner.second && row.getJSONObject("businessRefs").optString("provider")=="gpt-dot"
        }.second.getJSONObject("body")
        val inbound=body("phone.model.request",generatedContext)
        val outgoing=body("model.wire.request",generatedContext)
        check(inbound.getJSONObject("metadata").getString("dots_tool_lease")==lease)
        check(outgoing.getJSONObject("metadata").getString("dots_tool_lease")==mapped)
        check(!outgoing.has("diagnostic") && !outgoing.has("traceId"))
        val releasedInput=body("phone.model.request",releasedContext)
        val releasedOutput=body("model.wire.request",releasedContext)
        check(!releasedInput.has("metadata") && releasedInput.getString("dots_release_tool_lease")==lease)
        check(!releasedOutput.has("metadata") && releasedOutput.getString("dots_release_tool_lease")==mapped)
    }
    verifyPackets(events)
    verifyPackets(events.sortedBy { (row,_) -> if(row.getString("traceId")==releasedContext.first) 0 else 1 })
    verifyPackets(events.reversed())
    println("PASS authenticated phone model forwarding records original/scoped requests and partial failures without duplicate upstream spans")
    endpoint.manage("revoke")
    check(send(renewed).has("error"))
    check(send(view).has("error") && views==1)
    check(send(codexStart(nativeRequest)).has("error") && codexCalls.size==1)
    check(send(request("dot-response").put("request",dot(lease))).has("error") && calls.size==2)
    endpoint = open()
    check(endpoint.activeSource() == null && send(view).has("error"))
    // An unbound old token cannot silently become a current sealed-identity grant.
    val old = java.util.UUID.randomUUID()
    val hash = com.mindtravel.reduction.runtime.api.materials.BlobHash.of(secret.toByteArray()).value
    val oldGrant = "$hash\n$old\n"
    File(folder,"workspace-control.sha256").writeText(oldGrant)
    endpoint = open()
    check(send(view).has("error") && send(view,foreign).has("error"))
    check(open().activeSource() == null)
    check(File(folder,"workspace-control.sha256").readText() == oldGrant)
    endpoint.manage("grant", peer)
    fun task(action: String, scope: String = "") = request("task").put("action",action)
        .put("args",JSONObject().put("project","fixture").put("scope",scope))
    check(send(task("register-question", workspace)).has("error"))
    val scoped = send(task("chief-question-scope")).getString("value")
    check(scoped != workspace && send(task("register-question", scoped)).getJSONObject("value").getBoolean("ok"))
    endpoint.manage("revoke")
    endpoint.manage("grant", peer)
    check(send(task("register-question", scoped)).has("error"))
    val started = CountDownLatch(1)
    val cancelled = CountDownLatch(1)
    endpoint = open { signal ->
        signal.onCancel { cancelled.countDown() }.use {
            started.countDown()
            check(cancelled.await(5, TimeUnit.SECONDS))
        }
    }
    val outstanding = CompletableFuture.supplyAsync { send(request("dot-response").put("request",dot(lease))) }
    check(started.await(5, TimeUnit.SECONDS))
    endpoint.manage("revoke")
    check(cancelled.await(5, TimeUnit.SECONDS) && outstanding.get(5, TimeUnit.SECONDS).has("error"))
}

/** Parse host-captured originals independently of the optional notification target. */
private fun verifyPhoneAttachmentOrigins(temp: File) {
    val identity="f".repeat(64)
    val captured=mutableListOf<com.mindtravel.reduction.runtime.api.workflow.ChiefDispatchOrigin?>()
    val targets=mutableListOf<Boolean>()
    val endpoint=PhoneAssistantEndpoint(File(temp,"phone-attachment-origin").apply { mkdirs() },
        { AppSettings() }, { "scope" }, { identity }, { "fixture-library" },
        assistantTools={AssistantToolBinding(emptyList(),emptyList())}, taskView={_,_->error("unused")}) {
            _,_,turn -> captured+=turn.origin;targets+=turn.notify
            com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding(emptyList()) { it }
        }
    endpoint.authorizeLibraryPeer(identity)
    val attachment=com.mindtravel.reduction.runtime.api.workflow.ChiefAttachment("original-id","原始.pdf","application/pdf","a".repeat(64))
    fun packet()=JSONObject().put("protocol",PhoneAssistantEndpoint.PROTOCOL).put("operation","call")
        .put("workspaceProtocol",PhoneAssistantEndpoint.WORKSPACE_PROTOCOL).put("credential",identity).put("turn","attachment-turn")
        .put("scope","scope").put("tool","send_request").put("arguments",JSONObject().put("project","fixture"))
        .put("origin",JSONObject().put("libraryId","fixture-library").put("conversationId","assistant-main")
            .put("messageId","message-id").put("at",123).put("attachments",JSONArray()))
    fun send(value:JSONObject, sender:String=identity)=endpoint.handle(sender,value,value.toString().toByteArray().size)
    // This fixture supplies no delegation capability: reaching its factory is the
    // parser boundary, and the ordinary scope check must still reject execution.
    check(send(packet().apply { getJSONObject("origin").put("attachments",JSONArray().put(attachment.toJson())) }).has("error"))
    check(captured.single()?.attachments==listOf(attachment) && !targets.single())
    captured.clear();targets.clear()
    check(send(packet().put("notify",true)).has("error"))
    check(captured.single()?.attachments?.isEmpty()==true && targets.single())
    captured.clear();targets.clear()
    val forged=attachment.toJson().put("base64","not allowed in control")
    check(send(packet().apply { getJSONObject("origin").put("attachments",JSONArray().put(forged)) }).has("error"))
    check(send(packet().apply { getJSONObject("origin").put("attachments",JSONArray().put(attachment.toJson()).put(attachment.toJson())) }).has("error"))
    check(send(packet().apply { getJSONObject("origin").remove("messageId") }).has("error"))
    check(send(packet(),"another-peer").has("error"))
    check(captured.isEmpty())
}

private infix fun String.withStatus(code: Int) = com.mindtravel.reduction.runtime.api.model.ModelTransportResponse(code, body = this)
