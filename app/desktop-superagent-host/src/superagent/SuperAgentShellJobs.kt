package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.api.model.ToolCall
import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.api.model.ToolFailureCause
import com.mindtravel.reduction.runtime.api.model.ToolFailureEffect
import com.mindtravel.reduction.runtime.api.model.ToolFailures
import com.mindtravel.reduction.runtime.loading.tool.ToolProblem
import com.mindtravel.reduction.runtime.lifecycle.loop.HarnessToolResult
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerJob
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkerJobs
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executor
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeoutException

/** One registry per workspace runtime. The verified shell runner owns the actual process. */
class SuperAgentShellJobs(private val io: Executor, private val control: ScheduledExecutorService) : WorkerJobs {
    fun executeTool(call: ToolCall, sessionId: String, assignment: String?, cancel: CancelSignal): HarnessToolResult {
        val args = JSONObject(call.arguments)
        return try {
            val answer = when (call.name) {
                "job_list" -> listVisible(sessionId,assignment)
                "job_kill" -> requestKill(args.getString("job_id"),sessionId,assignment)
                "job_output" -> {
                    val millis = args.opt("timeout_ms") ?: 5000
                    require(millis is Int && millis >= 0) { "timeout_ms 必须是非负整数" }
                    output(args.getString("job_id"),sessionId,assignment,
                        if (args.optBoolean("wait")) millis.toLong() else 0L,cancel)
                }
                else -> error("Unknown job tool")
            }
            HarnessToolResult(answer,true)
        } catch (error: ToolProblem) {
            val schema = ToolFailures.schemaOf(WorkspaceToolPolicy.JOB_TOOLS.firstOrNull { it.name == call.name })
            HarnessToolResult(ToolFailures.textFor(error, call.name, schema),false,error.code)
        }
    }

    private class Job(
        val id: String,
        val owner: String,
        val assignment: String?,
        val label: String,
        val tool: String,
        val schema: JSONObject?,
        val authorize: () -> Unit,
        val notify: (JSONObject) -> CompletionStage<Unit>,
        val trace: (String, JSONObject) -> Unit
    ) {
        val signal = CancelSignal()
        @Volatile var started = false
        val outcome = CompletableFuture<HarnessToolResult>()
        val published = CompletableFuture<Boolean>()
        val ended = CompletableFuture<String>()
        var visible = false
        var status = "running"
        var waiters = 0
        var stopRequested = false
    }

    private val monitor = Any()
    private val jobs = linkedMapOf<String, Job>()
    private val listeners = mutableMapOf<String, MutableSet<(String) -> Unit>>()
    private val releasedOwners = mutableSetOf<String>()
    private var closed = false

    fun start(
        id: String, owner: String, assignment: String?, label: String, foregroundMs: Long,
        turn: CancelSignal, authorize: () -> Unit, record: (HarnessToolResult) -> Unit,
        notify: (JSONObject) -> CompletionStage<Unit>,
        trace: (String, JSONObject) -> Unit = { _, _ -> },
        tool: String = "shell",
        schema: JSONObject? = null,
        run: (CancelSignal, () -> Unit) -> HarnessToolResult
    ): HarnessToolResult {
        turn.ensureActive()
        authorize()
        val job = Job(id, owner, assignment, label, tool, schema, authorize, notify, trace)
        synchronized(monitor) {
            check(!closed && owner !in releasedOwners) { "Shell jobs are shutting down for this session" }
            check(jobs.putIfAbsent(id, job) == null) { "Shell job was already dispatched" }
        }
        runCatching { job.trace("shell.job.dispatched", JSONObject()) }
        val waiting = job.outcome.copy()
        val handle = turn.onCancel { waiting.cancel(false); requestStop(job) }
        try {
            try {
                io.execute { runJob(job, run) }
            } catch (failure: RuntimeException) {
                finish(job, HarnessToolResult(ToolFailures.text(tool, ToolFailureCause.Reason("Shell executor is unavailable"),
                ToolFailureEffect.NOT_EXECUTED, schema), false, "executor_unavailable"))
            }
            // One foreground budget includes queueing, authorization and input preparation.
            // A slow start stays owned by the registry until a terminal receipt arrives.
            val foreground = if (foregroundMs == 0L) null else try {
                waiting.get(foregroundMs, MILLISECONDS)
            } catch (_: TimeoutException) { null }
            turn.ensureActive()
            val result = foreground ?: HarnessToolResult(
                JSONObject().put("job_id", id).put("status", "running").put("phase", phase(job)).toString(), true)
            record(result)
            synchronized(monitor) { job.visible = foreground == null }
            job.published.complete(foreground == null)
            return result
        } finally {
            handle.close()
            if (!job.published.isDone) {
                requestStop(job)
                job.published.complete(false)
            }
        }
    }

    private fun runJob(job: Job, run: (CancelSignal, () -> Unit) -> HarnessToolResult) {
        val outcome = try {
            job.signal.ensureActive()
            run(job.signal) { job.started = true }
        } catch (cancelled: com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled) {
            // A stopped command keeps what it already wrote, like the foreground Shell does.
            val result = cancelled.result
            HarnessToolResult(JSONObject().put("exit", result.exitCode)
                .put("output", result.stdout + result.stderr).put("cancelRequested", true).toString(),
                false, "cancelled")
        } catch (_: CancellationException) {
            HarnessToolResult(ToolFailures.text(job.tool, ToolFailureCause.Reason("Shell job stopped"),
                ToolFailureEffect.POSSIBLY_PARTIAL, job.schema), false, "cancelled")
        } catch (failure: ToolProblem) {
            HarnessToolResult(ToolFailures.textFor(failure, job.tool, job.schema), false, failure.code)
        } catch (failure: Exception) {
            HarnessToolResult(ToolFailures.textFor(failure, job.tool, job.schema), false, "tool_failure")
        }
        finish(job, outcome)
    }

    private fun finish(job: Job, outcome: HarnessToolResult) {
        runCatching {
            val result = runCatching { JSONObject(outcome.text) }.getOrNull()
            job.trace("shell.job.result", JSONObject().put("exit", result?.opt("exit") ?: JSONObject.NULL)
                .putOpt("errorCode", outcome.errorCode).put("succeeded", outcome.succeeded)
                .put("outputPrefix", (result?.optString("output") ?: outcome.text).take(4096)))
        }
        job.outcome.complete(outcome)
        job.published.thenAccept { visible ->
            val status = when {
                outcome.errorCode == "stop_unconfirmed" -> "stopping"
                job.signal.isCancelled -> "cancelled"
                outcome.succeeded -> "completed"
                else -> "failed"
            }
            val shouldNotify = synchronized(monitor) {
                visible && status != "stopping" && !closed && !job.stopRequested && job.waiters == 0
            }
            val message = if (shouldNotify) {
                // Queue the durable session input before signalling quiet to the executor.
                runCatching { job.authorize(); job.notify(view(job, status, outcome)) }.getOrNull()
            } else null
            (message ?: CompletableFuture.completedFuture(Unit)).whenComplete { _, _ ->
                val callbacks = synchronized(monitor) {
                    job.status = status
                    if (!visible && status != "stopping") jobs.remove(job.id)
                    listeners[job.owner]?.toList().orEmpty()
                }
                if (status == "stopping") job.ended.completeExceptionally(
                    ToolProblem("stop_unconfirmed", "Shell job ${job.id} has no process-tree exit receipt"))
                else {
                    job.ended.complete(status)
                    callbacks.forEach { it("settled") }
                }
            }
        }
    }

    private fun requestStop(job: Job) {
        val cancel = synchronized(monitor) {
            if (job.status != "running") false else {
                job.stopRequested = true
                job.status = "stopping"
                true
            }
        }
        if (cancel) job.signal.cancel()
    }

    override fun list(caller: String): List<WorkerJob> = synchronized(monitor) {
        jobs.values.filter { it.owner == caller }.map { WorkerJob(it.id, it.owner, it.status, it.label) }
    }

    override fun wait(id: String, timeoutMs: Long, caller: String, signal: CancelSignal?): CompletionStage<String> {
        val job = synchronized(monitor) { jobs[id]?.takeIf { it.owner == caller } }
            ?: return CompletableFuture.completedFuture("removed")
        return waitFor(job, timeoutMs, signal)
    }

    private fun waitFor(job: Job, timeoutMs: Long, signal: CancelSignal?): CompletableFuture<String> {
        if (timeoutMs == 0L) return CompletableFuture.completedFuture(synchronized(monitor) { job.status })
        synchronized(monitor) { job.waiters++ }
        val result = CompletableFuture<String>()
        val cancel = signal?.onCancel { result.completeExceptionally(CancellationException()) }
        val timeout = control.schedule({ result.complete(synchronized(monitor) { job.status }) }, timeoutMs, MILLISECONDS)
        result.whenComplete { _, _ ->
            synchronized(monitor) { job.waiters-- }
            timeout.cancel(false)
            cancel?.close()
        }
        job.ended.whenComplete { status, failure ->
            if (failure == null) result.complete(status) else result.completeExceptionally(failure)
        }
        return result
    }

    override fun kill(id: String, caller: String, reason: String) {
        val job = synchronized(monitor) { jobs[id]?.takeIf { it.owner == caller } }
        if (job != null) requestStop(job)
    }

    override fun subscribe(owner: String, listener: (String) -> Unit): AutoCloseable {
        synchronized(monitor) { listeners.getOrPut(owner) { linkedSetOf() }.add(listener) }
        return AutoCloseable {
            synchronized(monitor) {
                listeners[owner]?.let { set -> if (set.remove(listener) && set.isEmpty()) listeners.remove(owner) }
            }
        }
    }

    fun stop(): CompletionStage<Unit> {
        val owned = synchronized(monitor) { closed = true; jobs.values.toList() }
        owned.forEach(::requestStop)
        return CompletableFuture.allOf(*owned.map { it.ended }.toTypedArray()).thenApply { Unit }
    }

    fun stopOwner(owner: String): CompletionStage<Unit> {
        val owned = synchronized(monitor) {
            releasedOwners.add(owner)
            jobs.values.filter { it.owner == owner }
        }
        owned.forEach(::requestStop)
        return CompletableFuture.allOf(*owned.map { it.ended }.toTypedArray()).thenApply { Unit }
    }

    fun listVisible(owner: String, assignment: String?): String {
        val owned = synchronized(monitor) {
            jobs.values.filter { it.visible && it.owner == owner && it.assignment == assignment }
        }
        return JSONObject().put("jobs", JSONArray(owned.mapNotNull { job ->
            runCatching { job.authorize(); readView(job, output = false) }.getOrNull()
        })).toString()
    }

    fun output(id: String, owner: String, assignment: String?, timeoutMs: Long, signal: CancelSignal): String {
        val job = visible(id, owner, assignment)
        try {
            waitFor(job, timeoutMs, signal).get()
        } catch (failure: ExecutionException) {
            throw (failure.cause ?: failure)
        }
        job.authorize()
        signal.ensureActive()
        return readView(job).toString()
    }

    fun requestKill(id: String, owner: String, assignment: String?): String {
        val job = visible(id, owner, assignment)
        requestStop(job)
        return readView(job, output = false).toString()
    }

    private fun visible(id: String, owner: String, assignment: String?): Job {
        val job = synchronized(monitor) {
            jobs[id]?.takeIf { it.visible && it.owner == owner && it.assignment == assignment }
        } ?: throw ToolProblem("permission", "Shell job is not available to this session and assignment")
        job.authorize()
        return job
    }

    private fun readView(job: Job, output: Boolean = true): JSONObject {
        val status = synchronized(monitor) { job.status }
        val result = if (output && job.ended.isDone && !job.ended.isCompletedExceptionally)
            job.outcome.getNow(null) else null
        return view(job, status, result)
    }

    private fun phase(job: Job) = if (job.started) "started" else "preparing"

    private fun view(job: Job, status: String, result: HarnessToolResult?) =
        JSONObject().put("job_id", job.id).put("status", status).put("label", job.label)
            .putOpt("phase", if (status == "running") phase(job) else null)
            .putOpt("result", result?.let {
                runCatching { JSONObject(it.text) }.getOrElse { _ -> JSONObject().put("output", it.text) }
                    .putOpt("error", it.errorCode)
            })
}
