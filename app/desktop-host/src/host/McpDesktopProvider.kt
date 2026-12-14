package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.workspace.SandboxCardChannel
import com.mindtravel.reduction.runtime.workspace.SandboxPolicy
import com.mindtravel.reduction.runtime.workspace.WorkspaceDraftRegistrar
import com.mindtravel.reduction.runtime.workspace.WorkspaceSandbox
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Desktop credentials never cross the ticket callback. Only a pre-bound read can be dispatched. */
internal class McpDesktopProvider(
    private val home:File, private val node:File, private val draft:File,
    private val sandbox:()->WorkspaceSandbox
) {
    private val cli=File(home,"mcp.mjs")
    val accounts=McpAccounts(::account)
    private val ready=lazy {
        Files.createDirectories(draft.toPath())
        check(draft.toPath().toRealPath()==draft.toPath())
        (sandbox() as WorkspaceDraftRegistrar).registerDraft(draft)
    }
    private fun policy() = SandboxPolicy(draft,listOf(draft),emptyList(),emptyList(),emptyList(),
        File(draft,".tmp"),emptyMap(),55000L)

    private fun isolation(signal:CancelSignal) {
        ready.value
        val probe=File(System.getenv("USERPROFILE"),".reduction-mcp-accounts/probe")
        check(probe.isFile)
        val code="""try{require('node:fs').readFileSync(process.argv[1]);process.exitCode=1}
            catch(e){process.exitCode=['EPERM','EACCES'].includes(e.code)?0:2}"""
        val result=sandbox().run(policy(),listOf(node.path,"-e",code,probe.path),signal)
        check(result.exitCode==0 && result.processTreeExited)
    }

    private fun account(id:String,action:String,signal:CancelSignal):String {
        require(id in setOf("xhs","outlook","rss") && action in setOf("check","login","logout"))
        if(id!="rss") isolation(signal)
        return invoke(id,"@"+action,JSONObject(),signal).takeIf {
            it in setOf("ready","offline","required","completed","cancelled","failed","changed")
        } ?: "offline"
    }

    private fun invoke(id:String,method:String,input:JSONObject,signal:CancelSignal):String {
        signal.ensureActive()
        val child=ProcessBuilder(node.path,cli.path,id,method,"-").apply {
            if (!method.startsWith("@")) environment()["REDUCTION_TOOL_MEDIA"]="1"
        }.directory(home).start()
        fun stop() {
            child.descendants().toList().asReversed().forEach { it.destroyForcibly() }
            child.destroyForcibly()
        }
        val hook=signal.onCancel(::stop)
        try {
            child.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(input.toString()) }
            val out=CompletableFuture.supplyAsync { child.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText().trim() } }
            val err=CompletableFuture.supplyAsync { child.errorStream.bufferedReader(Charsets.UTF_8).use { it.readLines().lastOrNull() } }
            if(!child.waitFor(if(method=="@login") 120L else 45L,TimeUnit.SECONDS)) {
                stop()
                if(method=="@login") return "cancelled"
                throw ToolProblem("unavailable","服务连接超时，请检查连接")
            }
            signal.ensureActive()
            if(child.exitValue()!=0) {
                val cause=err.get(2,TimeUnit.SECONDS)
                if(cause=="AUTH_REQUIRED") throw ToolProblem("login_required","登录已失效")
                throw ToolProblem("unavailable",if(cause=="M04") "插件连接失败，请检查服务" else "插件查询失败，登录状态未改变")
            }
            return out.get(2,TimeUnit.SECONDS)
        } finally {
            hook.close()
            if(child.isAlive) stop()
        }
    }

    fun read(id:String,method:String,input:JSONObject,signal:CancelSignal):String {
        ready.value
        val secured=id=="xhs" || id=="outlook"
        val generation=accounts.generation(id)
        fun active() {
            signal.ensureActive()
            if(accounts.generation(id)!=generation) throw ToolProblem("permission","账号或授权已改变")
        }
        val used=AtomicBoolean()
        var reply:String?=null
        var failure:Throwable?=null
        val channel=if(!secured) null else SandboxCardChannel(UUID.randomUUID().toString()) { frame ->
            if(frame.length()!=0 || !used.compareAndSet(false,true)) JSONObject().put("ok",false)
            else {
                runCatching {
                    active()
                    reply=invoke(id,method,input,signal)
                    active()
                }.onFailure { failure=it }
                JSONObject().put("ok",failure==null)
            }
        }
        val args=if(!secured) listOf(node.path,cli.path,id,method,input.toString()) else listOf(node.path,"-e",
            """fetch(process.env.REDUCTION_CARD_URL,{method:'POST',redirect:'error',
            body:JSON.stringify({token:process.env.REDUCTION_CARD_TOKEN})})
            .then(r=>r.json()).then(r=>{if(!r.ok)process.exitCode=1})""")
        val result=sandbox().run(policy(),args,signal,channel,::active)
        active()
        failure?.let { throw it }
        val text=if(secured) reply else result.stdout.trim()
        if(result.exitCode!=0 || result.stdoutTruncated || text.isNullOrBlank() ||
            result.cancelled || result.timedOut || !result.processTreeExited)
            throw ToolProblem("unavailable","插件查询失败，请检查连接")
        return text
    }
}
