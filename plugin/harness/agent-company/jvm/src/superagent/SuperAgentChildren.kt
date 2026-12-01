package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
import com.mindtravel.reduction.core.tool.ToolProblem
import com.mindtravel.reduction.superagent.app.DeliveryMode
import com.mindtravel.reduction.superagent.app.SessionInfo
import com.mindtravel.reduction.superagent.app.SessionRole
import com.mindtravel.reduction.superagent.app.WorkspaceRuntime
import com.mindtravel.reduction.superagent.executor.WorkerChildren
import com.mindtravel.reduction.superagent.session.NativeSessionListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage

/** Child sessions use the same native model loop but belong to one assignment and a direct parent. */
internal class SuperAgentChildren(
    private val runtime: WorkspaceRuntime,
    private val stopJobs: (String) -> CompletionStage<Unit>
) : WorkerChildren {
    class Child(
        val info: SessionInfo,
        val parent: String,
        val root: String,
        val assignment: String,
        val authorize: () -> Unit
    ) {
        val released = CompletableFuture<Unit>()
        var finishing: CompletableFuture<Unit>? = null
        var status = "starting"
        var failure = false
        var interrupt = false
    }

    private val monitor = Any()
    private val children = linkedMapOf<String,Child>()
    private var closed = false
    private val subscription = runtime.sessions.subscribe(object : NativeSessionListener {
        override fun error(sessionId: String, failure: Throwable) {
            synchronized(monitor) { children[sessionId]?.failure = true }
        }
        override fun idle(sessionId: String, cancelled: Boolean) {
            val child = synchronized(monitor) {
                children[sessionId]?.takeIf { !it.released.isDone && owned(sessionId).isEmpty() }
            } ?: return
            finish(child, cancelled)
        }
    })

    fun binding(id: String): Child? = synchronized(monitor) { children[id]?.takeIf { !it.released.isDone } }

    fun launch(
        id: String, parent: SessionInfo, root: String, assignment: String,
        title: String, task: String, turn: CancelSignal, authorize: () -> Unit
    ): String {
        turn.ensureActive()
        authorize()
        val child = Child(SessionInfo(id,parent.directory,title,SessionRole.worker),parent.id,root,assignment,authorize)
        synchronized(monitor) {
            check(!closed) { "Subagent service is shutting down" }
            if (children[parent.id]?.status?.let { it!="running" }==true)
                throw ToolProblem("permission","Parent subagent is being released")
            check(children.putIfAbsent(id,child)==null) { "Subagent was already dispatched" }
        }
        try {
            runtime.sessions.ensure(child.info).toCompletableFuture().join()
            runtime.inbox.saveState(id,"native-child",JSONObject().put("parent",parent.id)
                .put("worker",root).put("assignment",assignment).toString())
            turn.ensureActive()
            runtime.sessions.prompt(id,"child-task:$id",task,DeliveryMode.Queue,authorize={
                turn.ensureActive()
                authorize()
            },accepted={ synchronized(monitor) { child.status = "running" } }).toCompletableFuture().join()
            return view(child).toString()
        } catch (failure: Exception) {
            finish(child, true)
            throw failure
        }
    }

    fun visible(owner: String, assignment: String?): String = synchronized(monitor) {
        JSONObject().put("agents",JSONArray(children.values.filter { it.parent==owner && it.assignment==assignment }.map(::view))).toString()
    }

    fun send(owner: String, assignment: String?, id: String, request: String, message: String, turn: CancelSignal): String {
        val child = target(owner,assignment,id)
        runtime.sessions.prompt(id,request,message,DeliveryMode.Steer,authorize={
            turn.ensureActive()
            child.authorize()
            synchronized(monitor) { check(child.status=="running") { "Subagent is no longer running" } }
        }).toCompletableFuture().join()
        return view(child).toString()
    }

    fun interrupt(owner: String, assignment: String?, id: String): String {
        val child = target(owner,assignment,id)
        finish(child,true)
        return view(child).toString()
    }

    override fun waitForChildren(parentSessionId: String): CompletionStage<Boolean> {
        val active = synchronized(monitor) { owned(parentSessionId) }
        return CompletableFuture.allOf(*active.map { it.released }.toTypedArray()).thenApply { active.isNotEmpty() }
    }

    override fun liveChildren(parentSessionId: String): CompletionStage<List<String>> =
        CompletableFuture.completedFuture(synchronized(monitor) { owned(parentSessionId).map { it.info.id } })

    override fun drainChildren(parentSessionId: String, childIds: List<String>): CompletionStage<Unit> {
        val matching = synchronized(monitor) { owned(parentSessionId).filter { it.info.id in childIds } }
        return all(matching.map { finish(it,true) })
    }

    fun stop(): CompletionStage<Unit> {
        val active = synchronized(monitor) { closed=true; children.values.filterNot { it.released.isDone } }
        return all(active.map { finish(it,true) }).thenApply { subscription.close() }
    }

    private fun finish(child: Child, interrupt: Boolean): CompletableFuture<Unit> {
        val result = synchronized(monitor) {
            if (child.released.isDone) return child.released
            if (interrupt) child.interrupt=true
            child.finishing?.let { return it }
            child.status = "stopping"
            CompletableFuture<Unit>().also { child.finishing=it }
        }
        val id = child.info.id
        val descendants = synchronized(monitor) { owned(id) }.map { finish(it,true) }
        all(descendants + stopJobs(id) + runtime.sessions.release(id)).thenCompose {
            val outcome = synchronized(monitor) {
                when {
                    closed || child.interrupt -> "cancelled"
                    child.failure -> "failed"
                    else -> "completed"
                }
            }
            val notice = if (outcome=="cancelled") CompletableFuture.completedFuture(Unit) else {
                val status = runtime.inbox.state(id,"turn-status")?.let { JSONObject(it).optString("state") }
                val text = if (status=="completed") runtime.inbox.messages(id,com.mindtravel.reduction.superagent.app.SessionBox.history)
                    .lastOrNull { it.message().optString("role")=="assistant" }?.message()?.optString("content").orEmpty()
                else "Subagent did not deliver a result."
                runtime.sessions.prompt(child.parent,"child-result:$id","Subagent $id $outcome.\n$text",
                    DeliveryMode.Steer,authorize=child.authorize).handle { _, _ -> Unit }
            }
            notice.thenApply { outcome }
        }.whenComplete { outcome, failure ->
            synchronized(monitor) {
                if (failure==null) child.status=outcome
                child.finishing=null
            }
            if (failure==null) { child.released.complete(Unit);result.complete(Unit) }
            else result.completeExceptionally(failure)
        }
        return result
    }

    private fun owned(parent: String): List<Child> = children.values.filter { it.parent==parent && !it.released.isDone }

    private fun target(owner: String, assignment: String?, id: String): Child {
        val child = synchronized(monitor) {
            children[id]?.takeIf { it.parent==owner && it.assignment==assignment && it.status=="running" }
        } ?: throw ToolProblem("permission","Subagent is not available to this session and assignment")
        child.authorize()
        return child
    }

    private fun view(child: Child): JSONObject = synchronized(monitor) {
        JSONObject().put("agent_id",child.info.id).put("title",child.info.title).put("status",child.status)
    }

    private fun all(stages: List<CompletionStage<Unit>>) =
        CompletableFuture.allOf(*stages.map { it.toCompletableFuture() }.toTypedArray()).thenApply { Unit }
}
