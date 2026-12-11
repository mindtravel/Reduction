package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.platform.shellPath
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandFailed
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult


import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRunnerFactory

import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceCommands
import org.json.JSONObject
import java.io.File
import java.util.concurrent.*

sealed interface WorkspaceCommandRequest {
    val directory: String
    data class Prepare(val command:String,override val directory:String,val environment:Map<String,String>):WorkspaceCommandRequest
    data class Verify(override val directory:String):WorkspaceCommandRequest
}
/**
 * Native prepare/verification under the same user-scope, network and mount boundary as
 * WorkspaceBash. The host must approve an explicit access snapshot; no raw Shell fallback.
 */
class SuperAgentWorkspaceCommands(
    private val io:Executor,
    private val authorize:(WorkspaceCommandRequest)->WorkspaceCommandAccess,
    private val recordResult:(WorkspaceCommandResult)->Unit,
    private val platform:CompanyPlatform,
    runner: WorkspaceCommandRunnerFactory,
    private val prepareTimeoutMs:Long=600_000,
    private val verifyTimeoutMs:Long=60_000,
    private val workspaceRoot:File?=null,
    recordTransport: (JSONObject) -> Unit = {},
):WorkspaceCommands {
    private val gitLock = Any()
    private val shellRoot by lazy { workspaceRoot?.let { platform.shellPath(it.path) } }
    init {require(prepareTimeoutMs in 1..600_000);require(verifyTimeoutMs in 1..60_000)}
    override fun run(command:String,directory:String,environment:Map<String,String>,signal:CancelSignal):CompletionStage<Unit> =
        CompletableFuture.supplyAsync({
            require(command.isNotBlank()&&command.length<=32_768) { "Prepare command is empty or too long" }
            val result=execute(WorkspaceCommandRequest.Prepare(command,directory,environment.toMap()),listOf("/bin/sh","-c",command),environment,signal,prepareTimeoutMs)
            if(result.exitCode!=0)throw WorkspaceCommandFailed(result,result.stderr.trim().ifEmpty{"Prepare command exited with "+result.exitCode})
            Unit
        },io)
    override fun verifyDirectory(directory:String,signal:CancelSignal):CompletionStage<Unit> =
        CompletableFuture.supplyAsync({
            // Without Git nothing is initialised or verified as a repository. The worker shell
            // also refuses Git, so an authorized repository's local credentials stay unread.
            if(!platform.gitAvailable)return@supplyAsync Unit
            val request = WorkspaceCommandRequest.Verify(directory)
            val config = listOf("git","config","-z","--show-scope","--get-regexp","^(credential\\..*|http\\..*extraheader)$")
            val result = if (workspaceRoot == null) {
                execute(request, config, emptyMap(), signal, verifyTimeoutMs)
            } else synchronized(gitLock) {
                signal.ensureActive()
                val access = authorize(request)
                // Several roots may be mounted; verification only needs the bound workspace one.
                val mount = access.mounts.firstOrNull { it.directory == workspaceRoot }
                val argv = platform.gitVerification(if (mount == null) "" else requireNotNull(shellRoot),
                    mount?.writable == true, config)
                processes.execute("verify", directory, argv, emptyMap(), signal, verifyTimeoutMs, access)
            }
            if(result.exitCode==127 && result.stderr.contains("Git 未安装"))
                throw WorkspaceCommandFailed(result,result.stderr.trim())
            if(result.exitCode==1)return@supplyAsync Unit
            if(result.exitCode!=0)throw WorkspaceCommandFailed(result,result.stderr.trim().ifEmpty{"Git directory verification exited with "+result.exitCode})
            check(!result.stdoutTruncated) { "Git configuration output exceeded the verification limit" }
            val fields=result.stdout.split('\u0000')
            val pairs=if(fields.lastOrNull()=="")fields.dropLast(1)else fields
            require(pairs.size%2==0) { "Git returned an incomplete scoped configuration record" }
            val forbidden=pairs.chunked(2).filter{it[0] in setOf("local","worktree")}.map{it[1].substringBefore('\n')}
            check(forbidden.isEmpty()) { "The git configuration of the repository sets "+forbidden.joinToString(", ")+", which the agent's git would also read; remove them." }
            Unit
        },io)

    private val processes by lazy { runner.create(recordResult, recordTransport) }
    private fun execute(request:WorkspaceCommandRequest,argv:List<String>,environment:Map<String,String>,signal:CancelSignal,timeout:Long):WorkspaceCommandResult {
        signal.ensureActive()
        val access=authorize(request)
        return processes.execute(if(request is WorkspaceCommandRequest.Prepare)"prepare" else "verify",
            request.directory,argv,environment,signal,timeout,access)
    }
}
