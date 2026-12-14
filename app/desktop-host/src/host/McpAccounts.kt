package com.mindtravel.reduction.app.desktophost.host

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong

/** One attempt per local connection. Only a local user action can buy a new prompt. */
internal class McpAccounts(
    private val command: (String,String,CancelSignal) -> String,
    private val observe: (String,String) -> Unit = { _,_ -> }
) {
    private class Connection {
        @Volatile var identity = "unknown"
        @Volatile var health = "unknown"
        @Volatile var generation = 0L
        @Volatile var checked = 0L
        var prompted = 0L
        var attempt: Attempt? = null
    }
    private class Attempt(val generation:Long) {
        val signal = CancelSignal()
        val result = CompletableFuture<String>()
        @Volatile var prompting = false
        var readers = 0
        var explicit = false
    }
    private val connections = ConcurrentHashMap<String,Connection>()
    private fun connection(id:String) = connections.computeIfAbsent(id) { Connection() }
    private val interaction = AtomicLong()
    fun foreground() { interaction.set(System.nanoTime()) }
    fun generation(id:String) = connection(id).generation
    fun close() { connections.keys.forEach(::invalidate) }
    fun invalidate(id:String) {
        val c=connection(id)
        synchronized(c) {
            c.generation++
            c.checked=0
            c.identity="unknown"
            c.attempt?.signal?.cancel()
            c.attempt?.result?.complete("changed")
            c.attempt=null
        }
    }

    fun status(id:String):JSONObject {
        val c=connection(id)
        return synchronized(c) {
            JSONObject().put("identity",c.identity).put("health",c.health)
                .put("checked",c.checked).put("busy",c.attempt!=null)
                .put("waiting",c.attempt?.prompting==true)
        }
    }
    fun mark(id:String,health:String) {
        val c=connection(id)
        c.health=health
        if(health!="ready") c.checked=0
        if(health=="expired") c.identity="required"
    }

    fun action(id:String,action:String):JSONObject {
        if(action=="cancel") invalidate(id)
        else if(action!="status") {
            require(action in setOf("check","login","logout"))
            if(action=="logout") invalidate(id)
            begin(id,action,false)
        }
        return status(id)
    }

    fun ensure(id:String,interactive:Boolean,signal:CancelSignal):Long {
        signal.ensureActive()
        val a=begin(id,"use",interactive)
        try {
          while(true) {
            signal.ensureActive()
            val state=try { a.result.get(150,TimeUnit.MILLISECONDS) } catch (_:TimeoutException) { continue }
            if(generation(id)!=a.generation) throw ToolProblem("permission","连接已变化，请重新发起查询")
            return when(state) {
                "ready" -> a.generation
                "required" -> throw ToolProblem("login_required","需要本人在桌面插件设置中登录，请勿重复调用")
                "cancelled" -> throw ToolProblem("login_cancelled","登录已取消或超时，本次查询已结束")
                "changed" -> throw ToolProblem("permission","账号或授权已变化，请重新确认")
                else -> throw ToolProblem("unavailable","插件服务或浏览器无法连接，请在插件设置中检查连接")
            }
          }
        } finally {
            val c=connection(id)
            synchronized(c) {
                if(c.attempt===a && --a.readers==0 && !a.explicit) invalidate(id)
            }
        }
    }

    private fun begin(id:String,action:String,interactive:Boolean):Attempt {
        val c=connection(id)
        synchronized(c) {
            c.attempt?.let {
                if(action=="use") it.readers++ else if(action=="login") it.explicit=true
                if(it.prompting) observe("AU07","Pending")
                return it
            }
            val a=Attempt(c.generation)
            if(action=="use" && c.identity=="ready" && c.checked>0 &&
                System.currentTimeMillis()-c.checked in 0..30000) {
                a.result.complete("ready")
                return a
            }
            if(action=="use") a.readers++ else a.explicit=true
            c.attempt=a
            val turn=interaction.get()
            // Do not run a blocking provider on a waiting caller’s common pool.
            kotlin.concurrent.thread(name="mcp-account-$id",isDaemon=true) {
                val state=runCatching { resolve(c,id,action,a,interactive,turn) }.getOrDefault("offline")
                synchronized(c) {
                    if(c.attempt!==a) return@thread
                    c.attempt=null
                    c.health=if(state=="offline") "offline" else "ready"
                    if(state!="offline") c.identity=state
                    c.checked=if(state=="ready") System.currentTimeMillis() else 0
                    a.result.complete(state)
                }
            }
            return a
        }
    }

    private fun resolve(c:Connection,id:String,action:String,a:Attempt,interactive:Boolean,turn:Long):String {
        fun run(op:String):String {
            a.signal.ensureActive()
            return command(id,op,a.signal)
        }
        if(action=="logout") return run("logout")
        val initial=run("check")
        if(initial=="ready") { observe("AU01","Ready"); return initial }
        if(initial!="required") { observe("AU03","Fault"); return initial }
        observe("AU02","Needed")
        synchronized(c) {
            if(c.attempt!==a) return "changed"
            c.identity="required"
            if(action!="login" && (!interactive || turn==0L || turn==c.prompted ||
                    System.nanoTime()-turn !in 0..TimeUnit.SECONDS.toNanos(90))) {
                observe("AU05","Paused")
                return "required"
            }
            c.prompted=turn
            a.prompting=true
            observe("AU04","Pending")
        }
        val login=run("login")
        if(login=="failed" || login=="offline") { observe("AU06","Fault"); return "offline" }
        if(login!="completed" || a.signal.isCancelled) { observe("AU09","End"); return "cancelled" }
        observe("AU08","Verify")
        val result=run("check")
        when(result) {
            "ready" -> observe("AU10","Ready")
            "changed" -> observe("AU11","End")
            "required" -> observe("AU13","Paused")
            else -> observe("AU12","Fault")
        }
        return result
    }
}
