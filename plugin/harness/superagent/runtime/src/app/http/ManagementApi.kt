/* Kotlin port of pinned app/http.ts. Network/same-origin/device authorization stays in the platform. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.app.http

import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.PromptVariable
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsConflict
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.SettingsInvocation
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInBase
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.builtInParts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.defaultPrompts
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.dayAgo
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.decisionList
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.executorLoad
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.merge
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.obj
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.overview
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.policyHistory
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.search
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.settingsView
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.sourcesStatus
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.threadDetail
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.threadList
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ticketDetail
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.ticketList
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.views.wire
import com.mindtravel.reduction.plugin.harness.superagent.core.NativeData
import com.mindtravel.reduction.plugin.harness.superagent.core.UserError
import com.mindtravel.reduction.plugin.harness.superagent.core.key
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.PolicyJson
import com.mindtravel.reduction.plugin.harness.superagent.runtime.policy.policyVersion
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import org.json.JSONObject

private class RouteError(val status:Int,message:String):IllegalStateException(message)
private data class Matched(val key:String,val params:Map<String,String>)
private data class Save(val value:Any?,val revision:Long)

class ManagementApi(private val host:HttpHost) {
    fun maxBodyBytes(path:String):Long = if(path in listOf("prompts","prompts/preview"))
        4L*host.machine.promptMaxChars+4096 else 128L*1024

    fun handle(request:ApiRequest,invocation:SettingsInvocation):CompletionStage<ApiResponse> {
        val frozen=request.copy(query=request.query.toMap())
        val work=try {host.ready.thenCompose { dispatch(frozen,invocation) }}
            catch(error:Throwable){CompletableFuture.failedFuture(error)}
        return work.handle { value,error -> if(error==null)ApiResponse(200,value) else failure(unwrap(error)) }
    }
    private fun <T> control(op:SettingsInvocation,work:()->T)=host.control(op,work)
    private fun read(op:SettingsInvocation,work:()->Any):CompletionStage<Any> = control(op,work)
    private fun <T> afterChecked(op:SettingsInvocation,work:()->CompletionStage<T>):CompletionStage<Any> =
        control(op){Unit}.thenCompose{work()}.thenCompose{value->read(op){value as Any}}
    private fun <T> prepared(op:SettingsInvocation,prepare:()->T,work:(T)->CompletionStage<out Any>):CompletionStage<Any> =
        control(op,prepare).thenCompose{work(it).thenApply{it as Any}}

    private fun dispatch(request:ApiRequest,op:SettingsInvocation):CompletionStage<Any> {
        val route=match(request.method,request.path)?:throw RouteError(404,"Unknown operation")
        val params=route.params;val query=request.query
        fun ticket()=params.getValue("id").also{if(host.store.tickets.get(it)==null)throw RouteError(404,"Ticket not found")}
        fun body()=parseBody(request,maxBodyBytes(request.path))
        return when(route.key) {
            "GET state" -> read(op){stateView(host)}
            "GET overview" -> read(op){overview(host,host.health,policyVersion(host.store.settings()),
                executorLoad(host.store,host.executorActiveCount()),host.setupState().let{it.problem?:it.feishuProblem})}
            "GET search" -> read(op){search(host,query["q"].orEmpty(),host.sourceLinks)}
            "GET sources" -> read(op){wire(sourcesStatus(host,host.health,host.setupState()))}
            "GET settings" -> read(op){settingsView(host,host.health,host.setupState(),host.machine.stateDir,host.machine.taskRoot)}
            "POST sources/:id/labels" -> afterChecked(op){host.settings.refreshLabels(params.getValue("id"),op)}
            "GET threads" -> read(op){threadList(host,query["filter"]?.takeIf{it in THREAD_FILTERS}?:"subscribed",offset(query["offset"]),limit(query["limit"],20,1000))}
            "GET threads/:key" -> read(op){threadDetail(host,params.getValue("key"),query["before"],limit(query["limit"],50,100),query["around"])
                ?:throw RouteError(404,"Thread not found")}
            "POST threads/:key/unsubscribe" -> prepared(op,{
                val key=params.getValue("key");key to host.engine.unsubscribe(key)
            }){(key,removed)->host.contextDelivery("subscription:"+key).thenApply{obj("removed" to removed,"thread" to key,"context_delivery" to it)}}
            "POST triggers/:id/requeue" -> read(op){
                val queued=host.engine.reevaluate(params.getValue("id"));host.requestPass();obj("queued" to queued)}
            "GET decisions" -> read(op){decisionList(host,query["kind"].orEmpty().split(',').filter(String::isNotEmpty),
                offset(query["offset"]),limit(query["limit"],30,200),if(query["window"]=="24h")dayAgo(host) else "")}
            "POST decisions/:id/dismiss" -> read(op){host.engine.dismiss(params.getValue("id"));obj("dismissed" to true)}
            "GET tickets" -> read(op){ticketList(host,query["state"]?.takeIf{it in TICKET_FILTERS}?:"open",offset(query["offset"]),limit(query["limit"],20,1000))}
            "GET tickets/:id" -> read(op){
                val id=params.getValue("id");val detail=ticketDetail(host,id)?:throw RouteError(404,"Ticket not found")
                val value=host.store.tickets.get(id)?:throw RouteError(404,"Ticket not found")
                detail.put("environment",wire(if(host.configured())host.ticketEnvironment(value) else emptyList<PromptVariable>()))
            }
            "POST tickets/:id/retry" -> read(op){host.engine.retryTicket(ticket());obj("retried" to true)}
            "POST tickets/:id/stop" -> read(op){host.engine.stopTicket(ticket());obj("stopped" to true)}
            "POST executor/pause" -> prepared(op,{val raw=objectBody(body());boolean(raw,"paused")}){host.settings.pause(it,"panel",op)}
            "PUT settings/:block" -> prepared(op,{
                val block=params.getValue("block")
                if(block !in listOf("policy","eval","executor")&&!Regex("^source:[a-z][a-z0-9-]*$").matches(block))
                    invalid("","Invalid input")
                if(block.startsWith("source:")&&host.sources.instances().none{"source:"+it.id==block})throw RouteError(404,"Source not found")
                val raw=objectBody(body());block to Save(raw["value"],number(raw,"revision"))
            }){(block,saved)->host.settings.save(block,saved.value,saved.revision,"panel",op)}
            "GET policy/history" -> read(op){policyHistory(host,policyVersion(host.store.settings()))}
            "POST policy-sync/:id" -> afterChecked(op){host.settings.sync(params.getValue("id"),op).thenApply{obj("policy" to it.toValue())}}
            "POST setup/check" -> read(op){host.checkSetup();obj("restarting" to true)}
            "GET models" -> afterChecked(op,host::models)
            "GET prompts" -> read(op){
                val revision=query["revision"]?.let{queryCount(it,"revision")}
                promptsView(host,revision,query["offset"]?.let{queryCount(it,"offset")}?:0)
            }
            "PUT prompts" -> prepared(op,{
                val raw=objectBody(body());Save(objectBody(raw["config"],"config"),number(raw,"baseRevision"))
            }){saved->
                @Suppress("UNCHECKED_CAST")
                host.savePrompts(saved.value as NativeData,saved.revision,op)
            }
            "POST prompts/preview" -> read(op){host.prompts.preview(body()).toJson()}
            else -> throw RouteError(404,"Unknown operation")
        }
    }
}

fun stateView(host:HttpHost):JSONObject {
    val setup=host.setupState();val deployment=setup.deployment.takeIf{host.configured()}
    val github=deployment?.get("github") as? Map<*,*>
    val feishu=deployment?.get("feishu") as? Map<*,*>
    val accounts=deployment?.let{obj("repository" to it["repository"],"agent" to github?.get("login"),
        "feishu" to (feishu?.let{f->obj(*listOf("appId","brand","botId","name").map{it to f[it]}.toTypedArray())}?:JSONObject.NULL))}
    val machine=host.machine
    val settings=host.store.settings()
    return obj("setup" to obj("machine" to obj("stateDir" to machine.stateDir,"promptMaxChars" to machine.promptMaxChars,
        "admissionContextMaxPages" to machine.admissionContextMaxPages,"admissionContextTimeoutMs" to machine.admissionContextTimeoutMs),
        "problem" to (setup.problem?:JSONObject.NULL),"feishuProblem" to (setup.feishuProblem?:JSONObject.NULL),"accounts" to (accounts?:JSONObject.NULL)),
        "load" to merge(executorLoad(host.store,host.executorActiveCount()).toJson(),obj("maxWorkers" to settings.executor.maxWorkers)),
        "masterId" to host.masterId,"paused" to settings.paused,"health" to host.health)
}
fun promptsView(host:HttpHost,revision:Long?,offset:Long):JSONObject {
    val current=host.prompts.current();val shown=if(revision==null||revision==current.revision)current else host.prompts.version(revision)
    val parts=builtInParts().map{(key,part)->merge(obj("key" to key),wire(part.toValue()) as JSONObject).put("base",builtInBase(part.text))}
    return merge(merge(obj("masterId" to host.masterId,"current" to shown.toValue(),"defaults" to defaultPrompts().toValue(),
        "sections" to listOf("communication","scope","delivery"),"skillName" to "^[a-z][a-z0-9-]*$","builtin" to listOf("feishu","github"),
        "skillPrefix" to "dsh-superagent-","parts" to parts,"defaultChanged" to host.prompts.defaultChanged(shown.config).map{it.toValue()}),
        host.sessionStatus()),host.prompts.history(offset).toJson())
}
private fun parseBody(request:ApiRequest,maximum:Long):Any? {
    val text=request.body.orEmpty()
    if(text.toByteArray(Charsets.UTF_8).size.toLong()>maximum)throw RouteError(400,"Request exceeds "+maximum+" bytes")
    return try {PolicyJson.parse(text)}catch(_:Exception){throw RouteError(400,"The request body is not JSON")}
}
private fun invalid(path:String,message:String):Nothing=throw ApiValidationError(listOf(ApiIssue(path,message)))
private fun objectBody(value:Any?,path:String=""):NativeData {
    if(value !is Map<*,*>||value.keys.any{it !is String})invalid(path,"Invalid input: expected object")
    @Suppress("UNCHECKED_CAST") return value as NativeData
}
private fun boolean(value:NativeData,key:String)=value[key] as? Boolean?:invalid(key,"Invalid input: expected boolean")
private fun number(value:NativeData,key:String):Long {
    val number=value[key] as? Number?:invalid(key,"Invalid input: expected number")
    val n=number.toDouble()
    if(!n.isFinite()||n<0||n%1.0!=0.0||n>Long.MAX_VALUE.toDouble())invalid(key,"Invalid input: expected nonnegative integer")
    return number.toLong()
}
private fun jsNumber(value:String?):Double? {
    if(value==null)return null
    val text=value.trim()
    if(text.isEmpty())return 0.0
    return when {
        Regex("^0[xX][0-9a-fA-F]+$").matches(text)->text.substring(2).toLongOrNull(16)?.toDouble()
        Regex("^0[bB][01]+$").matches(text)->text.substring(2).toLongOrNull(2)?.toDouble()
        Regex("^0[oO][0-7]+$").matches(text)->text.substring(2).toLongOrNull(8)?.toDouble()
        else->text.toDoubleOrNull()
    }
}
private fun offset(raw:String?):Int=jsNumber(raw)?.takeIf{it.isFinite()&&it>=0&&it%1.0==0.0}?.coerceAtMost(Int.MAX_VALUE.toDouble())?.toInt()?:0
private fun limit(raw:String?,fallback:Int,max:Int):Int=jsNumber(raw)?.takeIf{it.isFinite()&&it>0&&it%1.0==0.0}?.coerceAtMost(max.toDouble())?.toInt()?:fallback
private fun queryCount(raw:String,key:String):Long {
    val value=jsNumber(raw)?:invalid(key,"Invalid input: expected number")
    if(!value.isFinite()||value<0||value%1.0!=0.0||value>Long.MAX_VALUE.toDouble())invalid(key,"Invalid input: expected nonnegative integer")
    return value.toLong()
}
private fun decoded(segment:String):String = try {
    val bytes=ByteArrayOutputStream();var at=0
    while(at<segment.length) {
        if(segment[at]=='%') {
            require(at+2<segment.length)
            val byte=segment.substring(at+1,at+3).toIntOrNull(16)?:error("escape")
            bytes.write(byte);at+=3
        }else{
            val point=segment.codePointAt(at);bytes.write(String(Character.toChars(point)).toByteArray(Charsets.UTF_8));at+=Character.charCount(point)
        }
    }
    Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes.toByteArray())).toString()
}catch(_:Exception){throw RouteError(400,"A path segment has a malformed escape")}
private fun match(method:String,path:String):Matched? {
    val segments=path.split('/')
    for(key in MANAGEMENT_ROUTES) {
        val verb=key.substringBefore(' ');val pattern=key.substringAfter(' ').split('/')
        if(verb!=method||pattern.size!=segments.size||pattern.indices.any{!pattern[it].startsWith(':')&&pattern[it]!=segments[it]})continue
        return Matched(key,pattern.indices.filter{pattern[it].startsWith(':')}.associate{pattern[it].drop(1) to decoded(segments[it])})
    }
    return null
}
private fun unwrap(error:Throwable):Throwable=if((error is CompletionException||error is ExecutionException)&&error.cause!=null)unwrap(error.cause!!) else error
private fun failure(error:Throwable):ApiResponse = when(error) {
    is ApiValidationError -> ApiResponse(400,obj("error" to error.message,"issues" to error.issues.map{obj("path" to it.path,"message" to it.message)}))
    is ApiSetupError -> ApiResponse(400,obj("error" to error.message,"setup" to error.problem))
    is RouteError -> ApiResponse(error.status,obj("error" to error.message))
    is UserError -> ApiResponse(if(error.missing)404 else 400,obj("error" to error.message,"code" to error.code,"values" to error.values))
    is SettingsConflict,is PromptConflict -> ApiResponse(409,obj("error" to error.message))
    is IllegalArgumentException -> ApiResponse(400,obj("error" to "Invalid settings: ","issues" to listOf(obj("path" to "","message" to (error.message?:error.toString())))))
    else -> ApiResponse(500,obj("error" to (error.message?:error.toString())))
}
