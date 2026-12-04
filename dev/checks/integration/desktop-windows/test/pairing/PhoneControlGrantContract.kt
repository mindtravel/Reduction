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
    fun native(model:String="gpt-6.2-astra") = JSONObject().put("model",model).put("stream",true).put("input",input)
        .put("tools",JSONArray().put(JSONObject().put("type","function").put("name","send_request")
            .put("description","fixture").put("strict",false).put("parameters",JSONObject())))
        .put("reasoning",JSONObject().put("effort","high"))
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
        queryCodex={ bytes, signal, diagnostic ->
            check(diagnostic != null && diagnostic.businessRefs.optString("source").startsWith("phone/"))
            onQuery(signal)
            val model=JSONObject(String(bytes,Charsets.UTF_8)).getString("model")
            codexCalls.add(model)
            "sample $model" withStatus 200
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
        .apply { if(op == "codex-start") put("responseFormat",com.mindtravel.reduction.runtime.api.model.ModelTransportResponse.FORMAT)
            if(op == "catalog") put("workspaceProtocol",PhoneAssistantEndpoint.WORKSPACE_PROTOCOL) }
    fun send(q:JSONObject, sender:String = identity)=endpoint.handle(sender,q,q.toString().toByteArray().size)
    val view=request("task").put("action","directory").put("args",JSONObject())
    val catalog=request("catalog").put("turn","capabilities")
    val nativeRequest=native()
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
        com.mindtravel.reduction.runtime.http.DiagnosticModelData.requestDigest(nativeRequest))
    check(events.filter { it.first.getString("eventType")=="phone.model.request" }.all { (row,_) ->
        row.getJSONObject("businessRefs").getString("source")==source && !row.getJSONObject("businessRefs").getBoolean("originKnown")
    })
    println("PASS authenticated phone model forwarding records Codex requests without duplicate upstream spans")
    endpoint.manage("revoke")
    check(send(renewed).has("error"))
    check(send(view).has("error") && views==1)
    check(send(codexStart(nativeRequest)).has("error") && codexCalls.size==1)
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
    val outstanding = CompletableFuture.supplyAsync {
        send(request("codex-start").put("id",java.util.UUID.randomUUID().toString()).put("request",nativeRequest))
    }
    check(started.await(5, TimeUnit.SECONDS))
    endpoint.manage("revoke")
    check(cancelled.await(5, TimeUnit.SECONDS) && outstanding.get(5, TimeUnit.SECONDS).has("error"))
}

/** Parse host-captured originals independently of the optional notification target. */
private fun verifyPhoneAttachmentOrigins(temp: File) {
    val identity="f".repeat(64)
    val captured=mutableListOf<com.mindtravel.reduction.runtime.api.workflow.DispatchOrigin?>()
    val targets=mutableListOf<Boolean>()
    val endpoint=PhoneAssistantEndpoint(File(temp,"phone-attachment-origin").apply { mkdirs() },
        { AppSettings() }, { "scope" }, { identity }, { "fixture-library" },
        assistantTools={AssistantToolBinding(emptyList(),emptyList())}, taskView={_,_->error("unused")}) {
            _,_,turn -> captured+=turn.origin;targets+=turn.notify
            com.mindtravel.reduction.runtime.loading.tool.AssistantToolsBinding(emptyList()) { it }
        }
    endpoint.authorizeLibraryPeer(identity)
    val attachment=com.mindtravel.reduction.runtime.api.workflow.OriginAttachment("original-id","原始.pdf","application/pdf","a".repeat(64))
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
