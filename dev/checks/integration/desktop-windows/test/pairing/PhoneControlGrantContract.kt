package com.mindtravel.reduction.checks.desktopwindows.pairing

import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolBinding
import com.mindtravel.reduction.app.desktophost.host.tools.AssistantToolExposure
import com.mindtravel.reduction.app.desktophost.pairing.PhoneAssistantEndpoint
import com.mindtravel.reduction.app.desktophost.host.ToolPlugins

import com.mindtravel.reduction.runtime.config.AppSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal fun verifyPhoneControlGrant(temp:File) {
    verifyPhoneAttachmentOrigins(temp)
    verifyPhoneModelRequestClaims(temp)
    verifyPairedApiModels(temp)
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
    var modelReads=0
    var beforeModelReturn: () -> Unit = {}
    val roles=JSONObject().put("privateRole", "private").put("assistant",JSONObject()
        .put("provider","fixture").put("model","assistant-model").put("configured",true).put("revision",9)
        .put("credential","private").put("username","private").put("workspace","private")
        .put("capabilities",JSONObject().put("inputs",JSONArray(listOf("text","image","private")))
            .put("outputs",JSONArray(listOf("text"))).put("tools",true).put("source","discovered").put("path","private")))
    fun open() = PhoneAssistantEndpoint(folder,{AppSettings()},{workspace},libraryIdentity = { identity },sourceLibraryId = { "fixture-library" },
        taskRoles={modelReads++;beforeModelReturn();roles},
        diagnosticLog={diagnostics}, assistantTools={plugins.assistantTools(AssistantToolExposure.PAIRED_PHONE)}, taskView={action, args ->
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
        .apply { if(op == "catalog") put("workspaceProtocol",PhoneAssistantEndpoint.WORKSPACE_PROTOCOL) }
    fun send(q:JSONObject, sender:String = identity)=endpoint.handle(sender,q,q.toString().toByteArray().size)
    val view=request("task").put("action","directory").put("args",JSONObject())
    val catalog=request("catalog").put("turn","capabilities")
    check(send(catalog).getJSONObject("value").length() == 0)
    check(modelReads==0)
    check(send(request("api-start").put("id",java.util.UUID.randomUUID().toString()).put("request",JSONObject())).has("error"))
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
    check(grantedCatalog.has("apiModels"))
    val taskRoles=grantedCatalog.getJSONObject("taskRoles")
    check(!taskRoles.toString().contains("private") && taskRoles.keySet()==setOf("assistant"))
    val assistant=taskRoles.getJSONObject("assistant")
    check(assistant.getString("model")=="assistant-model" && assistant.getInt("revision")==9)
    check(assistant.getJSONObject("capabilities").getJSONArray("inputs").length()==2)
    check(send(request("notifications")).getJSONObject("taskRoles").similar(taskRoles))
    roles.put("worker",JSONObject().put("model","fixture/model").put("provider","fixture")
        .put("capabilities",JSONObject().put("inputs",JSONArray().put(JSONObject().put("key","private")))
            .put("outputs","image").put("tools","true").put("source","private")))
    val worker=send(catalog).getJSONObject("value").getJSONObject("taskRoles").getJSONObject("worker")
    check(!worker.toString().contains("private") && !worker.getBoolean("configured"))
    val caps=worker.getJSONObject("capabilities")
    check(caps.getString("source")=="unknown" && !caps.getBoolean("tools"))
    check(caps.getJSONArray("inputs").length()==0 && caps.getJSONArray("outputs").length()==0)
    roles.getJSONObject("worker").put("model","https://private/path")
    check(!send(catalog).getJSONObject("value").getJSONObject("taskRoles").has("worker"))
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
    check(events(diagnostics).filter { it.first.getString("eventType")=="phone.model.request" }.isEmpty())
    println("PASS authenticated phone control grants workspace tools without exposing model transports")
    // Revocation while the task store is read must prevent release of the captured status.
    var outsideLock=false
    beforeModelReturn={
        outsideLock=!Thread.holdsLock(endpoint)
        endpoint.manage("revoke")
    }
    val stale=send(catalog)
    check(outsideLock && stale.has("error") && !stale.has("value"))
    beforeModelReturn={}
    endpoint.authorizeLibraryPeer(identity)
    endpoint.manage("revoke")
    val readsBefore=modelReads
    check(send(catalog).getJSONObject("value").length()==0 && !send(request("notifications")).has("taskRoles"))
    check(modelReads==readsBefore)
    check(send(renewed).has("error"))
    check(send(view).has("error") && views==1)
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
}

private fun events(diagnostics: com.mindtravel.reduction.logging.diagnostics.DiagnosticLog): List<Pair<JSONObject, JSONObject>> =
    diagnostics.traceIds().flatMap { trace ->
        val rows = diagnostics.readTrace(trace)
        (0 until rows.length()).map { index -> rows.getJSONObject(index).let { row ->
            row to JSONObject(diagnostics.readEvidence(row.getJSONObject("dataRef")).toString(Charsets.UTF_8))
        } }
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
        .put("scope","scope").put("tool","send_request").put("arguments",JSONObject().put("project","fixture")
            .put("brief","请把这份原始文件完整交到工作区，并写明核对结论。"))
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
    check(captured.single()?.attachments==listOf(attachment))
    captured.clear();targets.clear()
    check(send(packet().apply { getJSONObject("origin").put("attachments",JSONArray().put(attachment.toJson()).put(attachment.toJson())) }).has("error"))
    check(send(packet().apply { getJSONObject("origin").remove("messageId") }).has("error"))
    check(send(packet(),"another-peer").has("error"))
    check(captured.isEmpty())
}
