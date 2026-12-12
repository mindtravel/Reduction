package com.mindtravel.reduction.plugin.tool.workspace

import com.mindtravel.reduction.runtime.platform.PlatformPaths
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandAccess
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandResult
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandCancelled
import com.mindtravel.reduction.runtime.api.CancelSignal
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.Base64
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicReference

/** Native process execution and confirmed process-tree shutdown, independent of the task engine. */
class WorkspaceProcessRunner(
    private val platform:PlatformPaths,
    private val recordResult:(WorkspaceCommandResult)->Unit,
    private val supervisor: WorkspaceCommandSupervisor,
    private val recordTransport: (JSONObject) -> Unit = {},
) {
    fun execute(kind:String,directory:String,argv:List<String>,environment:Map<String,String>,signal:CancelSignal,timeout:Long,access:WorkspaceCommandAccess):WorkspaceCommandResult {
        signal.ensureActive()
        access.checkCurrent();signal.ensureActive()
        val cwd=platform.localPath(directory).toPath().toRealPath()
        require(Files.isDirectory(cwd,NOFOLLOW_LINKS)) { "Workspace cwd is not a directory" }
        val mounts=access.mounts.map { it.directory.toPath().toAbsolutePath().normalize().let { path->
            require(Files.isDirectory(path,NOFOLLOW_LINKS)&&path.toRealPath()==path) { "Command mount must be a real directory" }
            path to it.writable
        } }.sortedBy{it.first.nameCount}
        require(mounts.isNotEmpty()&&mounts.any{cwd.startsWith(it.first)}) { "Command cwd is outside its approved mounts" }
        require(mounts.map{it.first}.distinct().size==mounts.size) { "Duplicate command mount" }
        val excluded=access.excluded.map { file->file.toPath().toAbsolutePath().normalize().also { path->
            require(mounts.any{path.startsWith(it.first)}&&!cwd.startsWith(path)) { "Invalid excluded command path" }
        } }
        // Upstream infra/environment.ts documents DSH's credential-shaped name filter.
        val env=(access.environment+environment).filterKeys { name->
            require(name.matches(Regex("[A-Za-z_][A-Za-z0-9_]*"))) { "Invalid environment variable name" }
            !Regex("KEY|PASSWORD|SECRET|TOKEN",RegexOption.IGNORE_CASE).containsMatchIn(name)
        }.also { values->require(values.values.none{it.contains('\u0000')}) }
        val payload=JSONObject().put("argv",JSONArray(argv)).put("cwd",cwd.toString()).put("environment",JSONObject(env))
            .put("mounts",JSONArray(mounts.map{JSONObject().put("path",it.first.toString()).put("writable",it.second)}))
            .put("excluded",JSONArray(excluded.map{it.toString()})).put("timeoutMs",timeout)
            .put("identity", (access.identityRoot ?: cwd.toFile()).canonicalPath)
            .apply { access.stagingRoot?.let { put("stagingRoot", it.canonicalPath) } }
            .apply { access.stateRoot?.let { put("stateRoot", it.canonicalPath) } }
        access.checkCurrent();signal.ensureActive()
        val process = supervisor.start()
        val output=Capture(process.inputStream,2*1024*1024);val diagnostic=Capture(process.errorStream,64*1024)
        val reason=AtomicReference<Throwable?>()
        fun stop(failure:Throwable) { reason.compareAndSet(null,failure);runCatching { process.outputStream.close() } }
        val subscription=signal.onCancel { stop(CancellationException("Cancelled")) }
        val began=System.nanoTime()
        var submissionFailure: Exception? = null
        try {
            try {process.outputStream.write((payload.toString()+"\n").toByteArray(UTF_8));process.outputStream.flush()}
            catch(failure:Exception){
                submissionFailure = failure
                runCatching { process.outputStream.close() }
            }
            while(!process.waitFor(100,TimeUnit.MILLISECONDS)) {
                try {signal.ensureActive();access.checkCurrent()}catch(failure:Throwable){stop(failure)}
                if(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began)>timeout+10_000)stop(TimeoutException("Workspace command supervisor exceeded its deadline"))
                if(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began)>timeout+20_000) {
                    process.destroyForcibly();process.waitFor()
                    throw IllegalStateException("Command supervisor failed to confirm complete process-tree shutdown")
                }
            }
            output.join();diagnostic.join()
            runCatching {
                recordTransport(JSONObject().put("kind", kind).put("argv", JSONArray(argv)).put("cwd", cwd.toString())
                    .put("launcherExit", process.exitValue()).put("stdoutPrefix", output.prefix())
                    .put("stderrPrefix", diagnostic.prefix()))
            }
            require(!output.truncated) { "Command supervisor result was truncated" }
            val raw=output.text()
            val record=try {JSONObject(raw)}catch(error:Exception){
                reason.get()?.let{throw it}
                // The launcher writes its NOT_STARTED receipt to stdout and the cause to stderr.
                // Keep both in the reported detail; the JSON parse failure above is not the reason.
                val detail = workspaceLauncherDiagnostic(diagnostic.bytes())
                val launcher = listOf(detail, raw.trim().take(4000)).filter{it.isNotEmpty()}.joinToString("\n")
                val message = "Isolated workspace command unavailable (launcher exit ${process.exitValue()})"
                throw IllegalStateException(if (launcher.isEmpty()) message else "$message: $launcher", submissionFailure)
            }
            require(record.getBoolean("treeExited")) { "Workspace process tree did not stop" }
            val pids=record.getJSONArray("pids").let { a->(0 until a.length()).map{a.getLong(it)} }
            val result=WorkspaceCommandResult(kind,directory,
                record.getInt("exitCode"),decode(record,"stdout"),decode(record,"stderr"),record.getBoolean("stdoutTruncated"),
                record.getBoolean("stderrTruncated"),record.getBoolean("cancelled")||signal.isCancelled,true,record.getLong("pid"),pids)
            recordResult(result)
            if(result.cancelled&&signal.isCancelled)throw WorkspaceCommandCancelled(result)
            reason.get()?.let{throw it}
            submissionFailure?.let { throw it }
            if(result.cancelled)throw WorkspaceCommandCancelled(result)
            access.checkCurrent();signal.ensureActive()
            return result
        } finally {
            subscription.close();runCatching{process.outputStream.close()}
            if(process.isAlive) {process.destroyForcibly();process.waitFor()}
            output.join();diagnostic.join()
        }
    }
    private fun decode(record:JSONObject,name:String)=String(Base64.getDecoder().decode(record.getString(name)),UTF_8)
    private class Capture(input:InputStream,private val maximum:Int) {
        private val bytes=java.io.ByteArrayOutputStream();@Volatile var truncated=false;private var error:Throwable?=null
        private val thread=kotlin.concurrent.thread(isDaemon=true,name="workspace-command-output") {
            try {input.use {stream->val buffer=ByteArray(8192);while(true){val count=stream.read(buffer);if(count<0)break
                val keep=minOf(count,maximum-bytes.size());if(keep>0)bytes.write(buffer,0,keep);if(keep<count)truncated=true}}}
            catch(failure:Throwable){error=failure}
        }
        fun join(){thread.join(5000);check(!thread.isAlive){"Command output reader did not exit"};error?.let{throw IllegalStateException("Command output failed",it)}}
        fun text()=bytes.toString(UTF_8)
        fun bytes(): ByteArray = bytes.toByteArray()
        fun prefix() = String(bytes(), 0, minOf(bytes.size(), 4096), UTF_8)
    }
}
