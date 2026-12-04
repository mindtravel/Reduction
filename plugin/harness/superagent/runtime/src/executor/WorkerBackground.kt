/* Port of pinned SuperAgent executor/background.ts. MIT; see bundled license. */
package com.mindtravel.reduction.plugin.harness.superagent.runtime.executor

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.session.WorkerSessions
import java.util.concurrent.*

data class WorkerJob(val id: String, val owner: String?, val status: String, val label: String? = null)
data class NamedWorkerJob(val id: String, val name: String)
data class EndedWorkerJob(val name: String, val status: String)
interface WorkerJobs {
    fun list(caller: String): List<WorkerJob>
    fun wait(id: String, timeoutMs: Long, caller: String, signal: CancelSignal?): CompletionStage<String>
    fun kill(id: String, caller: String, reason: String)
    fun subscribe(owner: String, listener: (String) -> Unit): AutoCloseable
}
interface WorkerChildren {
    fun waitForChildren(parentSessionId: String): CompletionStage<Boolean>
    fun liveChildren(parentSessionId: String): CompletionStage<List<String>>
    fun drainChildren(parentSessionId: String, childIds: List<String>): CompletionStage<Unit>
}
/** Operations owned by the real native tool/job registry, not simulated by Ticket state. */
interface WorkerBackground {
    fun runningJobs(sessionId: String, except: Set<String> = emptySet()): List<NamedWorkerJob>
    fun untilQuiet(sessionId: String, signal: CancelSignal, except: Set<String> = emptySet()): CompletionStage<Boolean>
    fun killJobs(sessionId: String, reason: String, except: Set<String> = emptySet()): CompletionStage<Unit>
    fun collectJob(sessionId: String, job: NamedWorkerJob, signal: CancelSignal): CompletionStage<EndedWorkerJob?>
    fun stopSubagents(sessionId: String, keepInbox: Boolean): CompletionStage<Unit>
    fun stopBackground(sessionId: String, reason: String, keepInbox: Boolean): CompletionStage<Unit>
}
internal data class UntilResult<T>(val completed: Boolean, val value: T? = null)
internal fun <T> until(work: CompletionStage<T>, control: ScheduledExecutorService, signal: CancelSignal? = null, ms: Long? = null): CompletableFuture<UntilResult<T>> {
    val result=CompletableFuture<UntilResult<T>>()
    if(signal?.isCancelled==true){result.complete(UntilResult(false));return result}
    val cancel=signal?.onCancel { result.complete(UntilResult(false)) }
    val timer=ms?.let { control.schedule({result.complete(UntilResult(false))},it,TimeUnit.MILLISECONDS) }
    work.whenComplete { value,error -> if(error==null)result.complete(UntilResult(true,value)) else result.completeExceptionally(unwrapExecutorFailure(error)) }
    result.whenComplete { _,_->cancel?.close();timer?.cancel(false) }
    return result
}
internal fun unwrapExecutorFailure(error: Throwable): Throwable =
    if((error is CompletionException || error is ExecutionException)&&error.cause!=null)unwrapExecutorFailure(error.cause!!) else error
internal fun <T> attemptExecutor(work: () -> CompletionStage<T>): CompletionStage<T> = try{work()}catch(error:Throwable){CompletableFuture<T>().also{it.completeExceptionally(error)}}
internal fun <T> completedExecutor(value:T): CompletableFuture<T> = CompletableFuture.completedFuture(value)
internal fun settledExecutor(stages: List<CompletionStage<*>>): CompletableFuture<Unit> =
    CompletableFuture.allOf(*stages.map { it.handle { _,_->Unit }.toCompletableFuture() }.toTypedArray()).thenApply { Unit }

/** An absent registry is an explicitly absent tool service, matching upstream ctx.get(). */
class NativeWorkerBackground(
    private val sessions: WorkerSessions, private val jobs: WorkerJobs?, private val children: WorkerChildren?,
    private val control: ScheduledExecutorService, private val killWaitMs: Long = 10_000,
    private val drainLimitMs: Long = 10_000, private val collectWaitMs: Long = 600_000,
    private val requireConfirmedStop: Boolean = false
) : WorkerBackground {
    private val joins=mutableMapOf<String,CompletionStage<Boolean>>()
    private fun running(status:String)=status=="running"||status=="stopping"
    private fun owned(sessionId:String,except:Set<String>)=jobs?.list(sessionId).orEmpty().filter { it.owner==sessionId&&running(it.status)&&it.id !in except }
    override fun runningJobs(sessionId:String,except:Set<String>)=owned(sessionId,except).map {
        val label=it.label?.lineSequence()?.firstOrNull()?.trim().orEmpty()
        NamedWorkerJob(it.id,if(label.isEmpty())it.id else "${it.id} ($label)")
    }
    private fun childrenEnd(sessionId:String):CompletionStage<Boolean> {
        if(children==null)return completedExecutor(false)
        return joins.getOrPut(sessionId) {
            val stage=children.waitForChildren(sessionId)
            stage.whenCompleteAsync({_,_->joins.remove(sessionId)},control)
        }
    }
    private fun jobsEnd(sessionId:String,signal:CancelSignal,except:Set<String>):CompletionStage<Boolean> {
        if(jobs==null||owned(sessionId,except).isEmpty())return completedExecutor(false)
        val result=CompletableFuture<Boolean>()
        val subscription=jobs.subscribe(sessionId) { type->
            if((type=="settled"||type=="removed")&&owned(sessionId,except).isEmpty())result.complete(true)
        }
        val cancelled=signal.onCancel { result.complete(false) }
        if(owned(sessionId,except).isEmpty())result.complete(true)
        result.whenComplete {_,_->subscription.close();cancelled.close()}
        return result
    }
    override fun untilQuiet(sessionId:String,signal:CancelSignal,except:Set<String>):CompletionStage<Boolean> {
        fun look():CompletionStage<Boolean> = until(childrenEnd(sessionId),control,signal).thenComposeAsync({ child ->
            jobsEnd(sessionId,signal,except).thenComposeAsync({ job ->
                if(signal.isCancelled||sessions.running(sessionId))completedExecutor(false)
                else if(child.value!=true&&!job)completedExecutor(true) else look()
            },control)
        },control)
        return look()
    }
    override fun killJobs(sessionId:String,reason:String,except:Set<String>):CompletionStage<Unit> {
        val live=owned(sessionId,except);if(jobs==null)return completedExecutor(Unit)
        val failures=mutableListOf<Throwable>()
        // Register collection before kill so a completion does not wake the worker.
        val waits=live.map { job -> attemptExecutor { jobs.wait(job.id,killWaitMs,sessionId,null) } }
        for(job in live)try{jobs.kill(job.id,sessionId,reason)}catch(error:Throwable){failures.add(error)}
        return settledExecutor(waits).thenApplyAsync({
            if(failures.isNotEmpty())throw IllegalStateException("Killing the shell jobs of $sessionId failed").also { e->failures.forEach(e::addSuppressed) }
            if(requireConfirmedStop)for((index,wait) in waits.withIndex()) {
                check(!running(wait.toCompletableFuture().join())) { "Shell job ${live[index].id} has not confirmed exit" }
            }
            Unit
        },control)
    }
    override fun collectJob(sessionId:String,job:NamedWorkerJob,signal:CancelSignal):CompletionStage<EndedWorkerJob?> {
        if(jobs==null||signal.isCancelled)return completedExecutor(null)
        fun next():CompletionStage<EndedWorkerJob?> = attemptExecutor { jobs.wait(job.id,collectWaitMs,sessionId,signal) }
            .handleAsync({status,error->if(error==null)status else null},control).thenComposeAsync({status ->
                if(status==null||signal.isCancelled)completedExecutor(null)
                else if(!running(status))completedExecutor(EndedWorkerJob(job.name,status)) else next()
            },control)
        return next()
    }
    override fun stopSubagents(sessionId:String,keepInbox:Boolean):CompletionStage<Unit> {
        if(children==null||!sessions.exists(sessionId))return completedExecutor(Unit)
        return children.liveChildren(sessionId).thenComposeAsync({ live ->
            if(live.isEmpty())completedExecutor(Unit)
            else {
                val result=CompletableFuture<Unit>()
                until(attemptExecutor { children.drainChildren(sessionId,live) },control,ms=drainLimitMs).whenCompleteAsync({_,failure ->
                    sessions.cancel(sessionId,keepInbox)
                    until(sessions.whenIdle(sessionId),control,ms=drainLimitMs).whenCompleteAsync({_,idleFailure->
                        val error=failure?:idleFailure
                        if(error==null)result.complete(Unit) else result.completeExceptionally(unwrapExecutorFailure(error))
                    },control)
                },control);result
            }
        },control)
    }
    override fun stopBackground(sessionId:String,reason:String,keepInbox:Boolean):CompletionStage<Unit> {
        val failures=mutableListOf<Throwable>()
        return attemptExecutor { killJobs(sessionId,reason) }.handleAsync({_,failure->if(failure!=null)failures.add(unwrapExecutorFailure(failure));Unit},control)
            .thenComposeAsync({ attemptExecutor { stopSubagents(sessionId,keepInbox) } },control)
            .handleAsync({_,failure->
                if(failure!=null)failures.add(unwrapExecutorFailure(failure))
                if(failures.isNotEmpty())throw IllegalStateException("Stopping the background work of $sessionId failed").also { e->failures.forEach(e::addSuppressed) }
                Unit
            },control)
    }
}
