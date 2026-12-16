package com.mindtravel.reduction.app.desktopsuperagent.superagent

import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandRunnerFactory

import com.mindtravel.reduction.runtime.platform.CompanyPlatform
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess


import com.mindtravel.reduction.runtime.api.CancelSignal
import com.mindtravel.reduction.runtime.config.AppSettings
import com.mindtravel.reduction.runtime.permissions.WorkspaceGrant
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.Later
import com.mindtravel.reduction.plugin.harness.superagent.runtime.app.WorkspaceRuntime
import com.mindtravel.reduction.plugin.harness.superagent.core.Ticket
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.NativeWorkspaceDirectories
import com.mindtravel.reduction.plugin.harness.superagent.runtime.executor.WorkspaceDirectories
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executor

/** Binds Ticket execution paths and commands to the current workspace authorization. */
class SuperAgentExecutionDirectories(
    private val platform: CompanyPlatform,
    private val runner: WorkspaceCommandRunnerFactory,
    private val project: String,
    private val root: File,
    private val protectedRoots: List<File>,
    private val settings: () -> AppSettings,
    private val grants: () -> WorkspaceGrant,
    private val checkWorkspace: () -> Unit,
    private val executionFile: (String) -> File,
    private val environmentVariables: (WorkspaceRuntime, Ticket) -> Map<String, String>,
    private val commandAccess: (WorkspaceRuntime, WorkspaceCommandRequest) -> WorkspaceCommandAccess,
    private val io: Executor,
    private val observe: (String, JSONObject) -> Unit,
    private val failures: HostFailures = HostFailures(),
) {
    fun bind(runtime: WorkspaceRuntime): WorkspaceDirectories {
        val commands=SuperAgentWorkspaceCommands(io,{ request->
            checkWorkspace()
            val before=runtime.store.settings().executor;val grant=grants()
            val candidate=when(request) {
                is WorkspaceCommandRequest.Prepare->request.environment["DSH_SUPERAGENT_TICKET"]?.let(runtime.store.tickets::get)
                is WorkspaceCommandRequest.Verify->runtime.store.tickets.list().singleOrNull { ticket->
                    ticket.execution?.directory?.let(executionFile) == executionFile(request.directory)
                }
            }
            val bound=requireNotNull(candidate) { "Workspace command has no owning Ticket" }
            val execution=requireNotNull(bound.execution) { "Ticket has no prepared execution identity" }
            val expected=environmentVariables(runtime,bound)
            if(request is WorkspaceCommandRequest.Prepare)require(request.command==before.prepare.trim() && request.environment==expected &&
                executionFile(request.directory)==executionFile(execution.directory).parentFile) {
                "Prepare request differs from its Ticket or saved configuration"
            }
            val access=commandAccess(runtime,request)
            access.copy(environment=access.environment+expected,checkCurrent={
                checkWorkspace()
                check(runtime.store.settings().executor==before && grants()==grant) { "Command authorization changed" }
                val current=requireNotNull(runtime.store.tickets.get(bound.id)) { "Command Ticket disappeared" }
                check(current.execution==execution && environmentVariables(runtime,current)==expected) { "Ticket execution environment changed" }
                access.checkCurrent()
            })
        },{ result->observe("workspace.command",JSONObject().put("kind",result.kind).put("directory",result.directory)
            .put("exitCode",result.exitCode).put("cancelled",result.cancelled).put("processTreeExited",result.processTreeExited)
            .put("supervisorPid",result.supervisorPid).put("observedPids",JSONArray(result.observedPids))) },
            runner = runner, recordTransport = { observe("workspace.command.transport", it) })
        val directories=NativeWorkspaceDirectories(commands,io,runtime.control)
        fun checkDirectory(directory:String) {
            checkWorkspace()
            val configured=runtime.store.settings().executor.directory
            val base=if(configured.isEmpty())File(runtime.config.taskRoot,"work") else executionFile(configured)
            if(configured.isNotEmpty()) {
                require(base.canonicalFile.toPath().startsWith(root.toPath())) { "Worker root is outside this workspace" }
                check(settings().agentDirectories.single{it.projectId==project}.writable) { "Worker root is not writable" }
            }
            val target=executionFile(directory).toPath().toAbsolutePath().normalize()
            require(target.parent==base.toPath().toAbsolutePath().normalize()) { "Worker directory is outside its configured root" }
            val owner=runtime.store.tickets.list().singleOrNull { ticket->
                ticket.execution?.directory?.let { executionFile(it).toPath().toAbsolutePath().normalize() }==target
            }
            require(owner!=null && owner.execution?.name?.isNotEmpty()==true && target.fileName.toString()==owner.execution!!.name) {
                "Worker directory does not belong to its Ticket"
            }
            var ancestor=target
            while(!Files.exists(ancestor,NOFOLLOW_LINKS))ancestor=requireNotNull(ancestor.parent)
            require(ancestor.toRealPath()==ancestor) { "Worker directory follows a changed path" }
            if(configured.isNotEmpty())require(protectedRoots.none { target.startsWith(it.canonicalFile.toPath()) }) { "Worker directory is protected" }
        }
        return object:WorkspaceDirectories {
            override fun exists(directory:String):CompletionStage<Boolean> {
                checkDirectory(directory)
                return directories.exists(executionFile(directory).path)
            }
            override fun verifyExisting(directory: String, signal: CancelSignal): CompletionStage<Unit> {
                checkDirectory(directory)
                return commands.verifyDirectory(executionFile(directory).path, signal)
            }
            override fun prepare(directory:String,command:String,environment:Map<String,String>,signal:CancelSignal,timeoutMs:Long):CompletionStage<Unit> {
                checkDirectory(directory)
                val target=executionFile(directory)
                return directories.prepare(target.path,command,environment,signal,timeoutMs).handle { value,failure->
                    if(failure==null) value else {
                        val cause=unwrapHostFailure(failure)
                        if(isControlFailure(cause) || signal.isCancelled) throw cause
                        val ticket=runCatching {
                            runtime.store.tickets.list().firstOrNull { it.execution?.directory?.let { path -> executionFile(path) }==target }
                        }.getOrNull()
                        if(ticket==null) throw cause
                        throw failures.fail(runtime,ticket.id,HostFailure.launch(hostFailureDetail(cause)),cause)
                    }
                }
            }
        }
    }

    private fun unwrapHostFailure(error:Throwable):Throwable {
        var current=error
        while(current is java.util.concurrent.CompletionException || current is java.util.concurrent.ExecutionException) {
            current=current.cause ?: return current
        }
        return current
    }

    private fun isControlFailure(error:Throwable):Boolean {
        var current:Throwable?=error
        while(current!=null) {
            if(current is java.util.concurrent.CancellationException || current is Later)return true
            val next=current.cause
            if(next===current)break
            current=next
        }
        return false
    }

    private fun hostFailureDetail(error:Throwable):String {
        var current=error
        while(true) {
            val next=current.cause ?: break
            if(next===current)break
            current=next
        }
        return current.message?.takeIf(String::isNotBlank) ?: current.javaClass.simpleName
    }
}
