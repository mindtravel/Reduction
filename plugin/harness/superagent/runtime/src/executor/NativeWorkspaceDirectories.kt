package com.mindtravel.reduction.plugin.harness.superagent.runtime.executor

import com.mindtravel.reduction.runtime.api.CancelSignal
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.LinkOption
import java.util.concurrent.*

/** Native tool module owns shell selection, identity, permissions and actual child-process exit. */
interface WorkspaceCommands {
    fun run(command:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit>
    fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit>
}

/** Filesystem preparation with the upstream one-time-directory and failed-command rules. */
class NativeWorkspaceDirectories(private val commands:WorkspaceCommands,private val io:Executor,private val control:ScheduledExecutorService):WorkspaceDirectories {
    override fun exists(directory:String):CompletionStage<Boolean> = CompletableFuture.supplyAsync({Files.exists(Path.of(directory))},io)
    override fun prepare(directory:String,command:String,environment:Map<String,String>,signal:CancelSignal,timeoutMs:Long):CompletionStage<Unit> {
        val path=Path.of(directory).toAbsolutePath().normalize()
        val linked=CancelSignal();val cancellation=signal.onCancel(linked::cancel)
        val timeout=control.schedule(linked::cancel,timeoutMs,TimeUnit.MILLISECONDS)
        val work=CompletableFuture.supplyAsync({signal.ensureActive();Files.createDirectories(requireNotNull(path.parent));Unit},io)
            .thenComposeAsync({
                if(command.trim().isEmpty())completedExecutor(Unit) else {
                    val result=CompletableFuture<Unit>()
                    attemptExecutor { commands.run(command.trim(),path.parent.toString(),environment,linked) }.whenComplete {_,failure->
                        if(failure==null)result.complete(Unit) else {
                            CompletableFuture.runAsync({try{if(Files.isDirectory(path,LinkOption.NOFOLLOW_LINKS))Files.delete(path)}catch(_:Exception){}},io).whenComplete {_,_->
                                val cause=unwrapExecutorFailure(failure)
                                result.completeExceptionally(PrepareFailed("The prepare command failed: "+(cause.message?:cause.toString()),cause))
                            }
                        }
                    };result
                }
            },control).thenComposeAsync({
                CompletableFuture.supplyAsync({signal.ensureActive();Files.createDirectories(path);Unit},io)
            },control).thenComposeAsync({commands.verifyDirectory(path.toString(),signal)},control)
        work.whenComplete {_,_->timeout.cancel(false);cancellation.close()}
        return work
    }
}
