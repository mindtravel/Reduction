package com.mindtravel.reduction.desktop

import com.mindtravel.reduction.core.CancelSignal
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

data class WorkspaceCommandMount(val directory:File,val writable:Boolean)
/** Approved mounts and environment, with a live authorization check supplied by the caller. */
data class WorkspaceCommandAccess(val mounts:List<WorkspaceCommandMount>,val excluded:List<File>,
    val environment:Map<String,String> = emptyMap(),val checkCurrent:()->Unit)
data class WorkspaceCommandResult(val kind:String,val directory:String,val exitCode:Int,val stdout:String,val stderr:String,
    val stdoutTruncated:Boolean,val stderrTruncated:Boolean,val cancelled:Boolean,val processTreeExited:Boolean,
    val supervisorPid:Long,val observedPids:List<Long>)
class WorkspaceCommandFailed(val result:WorkspaceCommandResult,message:String):IllegalStateException(message)
class WorkspaceCommandCancelled(val result:WorkspaceCommandResult):CancellationException("Workspace command cancelled after its process tree exited")

/** Native process execution and confirmed process-tree shutdown, independent of the task engine. */
class WorkspaceProcessRunner(
    private val platform:ToolProcessPlatform,
    private val recordResult:(WorkspaceCommandResult)->Unit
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
        val command=platform.linuxCommand(listOf("/usr/bin/systemd-run","--user","--scope","--quiet",
            "--property=TasksMax=32","--property=MemoryMax=384M","/usr/bin/python3","-I","-c",BOOTSTRAP),rootDirectory=true)
        access.checkCurrent();signal.ensureActive()
        val process=ProcessBuilder(command).apply{if(!platform.windows)directory(File("/"))}.start()
        val output=Capture(process.inputStream,2*1024*1024);val diagnostic=Capture(process.errorStream,64*1024)
        val reason=AtomicReference<Throwable?>()
        fun stop(failure:Throwable) { reason.compareAndSet(null,failure);runCatching { process.outputStream.close() } }
        val subscription=signal.onCancel { stop(CancellationException("Cancelled")) }
        val began=System.nanoTime()
        try {
            try {process.outputStream.write((payload.toString()+"\n").toByteArray(UTF_8));process.outputStream.flush()}
            catch(failure:Exception){stop(failure)}
            while(!process.waitFor(100,TimeUnit.MILLISECONDS)) {
                try {signal.ensureActive();access.checkCurrent()}catch(failure:Throwable){stop(failure)}
                if(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began)>timeout+10_000)stop(TimeoutException("Workspace command supervisor exceeded its deadline"))
                if(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-began)>timeout+20_000) {
                    process.destroyForcibly();process.waitFor()
                    throw IllegalStateException("Command supervisor failed to confirm complete process-tree shutdown")
                }
            }
            output.join();diagnostic.join()
            require(!output.truncated) { "Command supervisor result was truncated" }
            val raw=output.text()
            val record=try {JSONObject(raw)}catch(error:Exception){
                reason.get()?.let{throw it}
                throw IllegalStateException("Isolated workspace command unavailable: "+diagnostic.text().take(4000),error)
            }
            require(record.getBoolean("treeExited")) { "Workspace process tree did not stop" }
            val pids=record.getJSONArray("pids").let { a->(0 until a.length()).map{a.getLong(it)} }
            val result=WorkspaceCommandResult(kind,directory,
                record.getInt("exitCode"),decode(record,"stdout"),decode(record,"stderr"),record.getBoolean("stdoutTruncated"),
                record.getBoolean("stderrTruncated"),record.getBoolean("cancelled")||signal.isCancelled,true,record.getLong("pid"),pids)
            recordResult(result)
            if(result.cancelled&&signal.isCancelled)throw WorkspaceCommandCancelled(result)
            reason.get()?.let{throw it}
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
    }
    companion object {
        private val SUPERVISOR = """
import base64,ctypes,json,os,select,signal,subprocess,sys,time
from pathlib import Path
def native(raw):
    if not os.path.isabs(raw):
        raw=subprocess.check_output(['/usr/bin/wslpath','-a',raw],text=True).strip()
    candidate=Path(os.path.abspath(raw));resolved=candidate.resolve(strict=True)
    if candidate!=resolved:raise ValueError("Command path changed through a link")
    return str(resolved)
def children(pid):
    try:
        return [int(x) for x in Path('/proc/'+str(pid)+'/task/'+str(pid)+'/children').read_text().split()]
    except FileNotFoundError:return []
def tree(pid):
    result=[]
    for child in children(pid):result.extend(tree(child));result.append(child)
    return result
def reap():
    while True:
        try:
            pid,_=os.waitpid(-1,os.WNOHANG)
            if not pid:return
        except ChildProcessError:return
def run():
    data=json.loads(sys.stdin.buffer.readline())
    if os.getuid()==0:raise RuntimeError('An unprivileged worker identity is required')
    if ctypes.CDLL(None,use_errno=True).prctl(36,1,0,0,0)!=0:raise OSError(ctypes.get_errno(),'subreaper')
    cwd=native(data['cwd']);mounts=[(native(m['path']),m['writable']) for m in data['mounts']]
    system=['/usr/bin','/usr/lib','/usr/lib64','/bin','/lib','/lib64']
    for mount,writable in mounts:
        if type(writable)!=bool or not Path(mount).is_dir():raise ValueError('Invalid approved mount')
        if any(os.path.commonpath([mount,os.path.realpath(p)]) in [mount,os.path.realpath(p)] for p in system):raise ValueError('Approved mount overlaps the runtime')
    args=['/usr/bin/bwrap','--die-with-parent','--new-session','--unshare-all','--unshare-user','--disable-userns',
          '--cap-drop','ALL','--clearenv','--tmpfs','/','--dir','/usr','--dev','/dev','--proc','/proc','--size',str(32<<20),'--tmpfs','/tmp',
          '--setenv','HOME','/tmp','--setenv','PATH','/usr/bin:/bin','--setenv','LANG','C.UTF-8']
    for p in system:
        if os.path.islink(p):args+=['--symlink',os.readlink(p),p]
        elif os.path.isdir(p):args+=['--ro-bind',p,p]
    # Parent paths are private empty directories; only explicit mount roots expose host files.
    created={'/','/usr','/tmp','/dev','/proc'}
    for mount,writable in sorted(mounts,key=lambda m:len(Path(m[0]).parts)):
        for parent in reversed(Path(mount).parents):
            p=str(parent)
            if p not in created and not any(p==m or p.startswith(m+'/') for m,_ in mounts if m!=mount):args+=['--dir',p];created.add(p)
        args+=['--bind' if writable else '--ro-bind',mount,mount];created.add(mount)
    for raw in data['excluded']:
        p=native(raw)
        if Path(p).is_dir():args+=['--tmpfs',p,'--remount-ro',p]
        else:args+=['--ro-bind','/dev/null',p]
    for name,value in data['environment'].items():args+=['--setenv',name,value]
    blocked=data['environment'].get('DSH_SUPERAGENT_BLOCKED_COMMANDS','').split()
    import re
    if any(not re.fullmatch(r'[A-Za-z0-9._-]+',name) or name in ('.','..','gh','git','lark-cli') for name in blocked):
        raise ValueError('Invalid blocked command name')
    shim_fds=[]
    if blocked:
        fd=os.memfd_create('blocked-command')
        os.write(fd,b"#!/bin/sh\necho 'This command is blocked in this workspace.' >&2\nexit 1\n")
        os.lseek(fd,0,0);shim_fds.append(fd)
        args+=['--dir','/run/blocked','--perms','0555','--ro-bind-data',str(fd),'/run/blocked-command']
        for name in sorted(set(blocked)):args+=['--symlink','../blocked-command','/run/blocked/'+name]
        args+=['--setenv','PATH','/run/blocked:'+data['environment'].get('PATH','/usr/bin:/bin')]
    args+=['--chdir',cwd,'--remount-ro','/','--']+data['argv']
    group=next(line.strip().split(':',2)[2] for line in Path('/proc/self/cgroup').read_text().splitlines() if line.startswith('0::'))
    scope=Path('/sys/fs/cgroup')/group.lstrip('/')
    for field,limit in [('pids.max',32),('memory.max',384<<20)]:
        value=(scope/field).read_text().strip()
        if value=='max' or int(value)>limit:raise RuntimeError('Worker cgroup limit missing: '+field)
    proc=subprocess.Popen(args,stdin=subprocess.DEVNULL,stdout=subprocess.PIPE,stderr=subprocess.PIPE,start_new_session=True,pass_fds=shim_fds)
    for fd in shim_fds:os.close(fd)
    streams={proc.stdout.fileno():('stdout',proc.stdout,1<<20),proc.stderr.fileno():('stderr',proc.stderr,1<<16)}
    collected={'stdout':bytearray(),'stderr':bytearray()};cut={'stdout':False,'stderr':False};seen=set();cancelled=False
    deadline=time.monotonic()+data['timeoutMs']/1000
    def consume(ready):
        for fd in ready:
            if fd==0:continue
            name,stream,limit=streams[fd];chunk=os.read(fd,8192)
            if not chunk:stream.close();del streams[fd];continue
            keep=min(len(chunk),limit-len(collected[name]));collected[name].extend(chunk[:keep]);cut[name]|=keep<len(chunk)
    try:
        while proc.poll() is None or streams:
            seen.update(tree(os.getpid()))
            if time.monotonic()>=deadline:cancelled=True;break
            ready,_,_=select.select([0]+list(streams),[],[],0.05)
            if 0 in ready:
                if not os.read(0,4096):cancelled=True;break
                raise RuntimeError('Unexpected command control input')
            consume(ready)
    finally:
        if cancelled:
            # runAsWorker uses graceMs: 2000. Signal the command tree, keeping the
            # outer Bubblewrap monitor alive until cleanup or the grace deadline.
            # Bubblewrap's PID-1 reaper keeps the command's normal TERM semantics.
            # Parents are notified before sleeps so interruption cannot advance a
            # shell whose default TERM handler has not received the signal yet.
            for pid in reversed(tree(proc.pid)):
                try:os.kill(pid,signal.SIGTERM)
                except ProcessLookupError:pass
            grace=time.monotonic()+2
            while proc.poll() is None and time.monotonic()<grace:
                seen.update(tree(os.getpid()))
                ready,_,_=select.select(list(streams),[],[],min(.05,max(0,grace-time.monotonic())))
                consume(ready)
        seen.update(tree(os.getpid()))
        for pid in tree(os.getpid()):
            try:os.kill(pid,signal.SIGKILL)
            except ProcessLookupError:pass
        proc.wait()
        end=time.monotonic()+8
        while True:
            reap();remaining=tree(os.getpid())
            if not remaining:break
            for pid in remaining:
                try:os.kill(pid,signal.SIGKILL)
                except ProcessLookupError:pass
            if time.monotonic()>end:raise RuntimeError('Owned command process tree did not exit')
            time.sleep(.01)
        # The last TERM handler writes may arrive after proc.poll observes exit.
        while streams:
            ready,_,_=select.select(list(streams),[],[],.1)
            if not ready:raise RuntimeError('Owned command output did not close after process-tree exit')
            consume(ready)
        for _,stream,_ in streams.values():stream.close()
    print(json.dumps({'pid':os.getpid(),'pids':sorted(seen),'exitCode':proc.returncode,'cancelled':cancelled,'treeExited':True,
        'stdout':base64.b64encode(collected['stdout']).decode(),'stderr':base64.b64encode(collected['stderr']).decode(),
        'stdoutTruncated':cut['stdout'],'stderrTruncated':cut['stderr']}),flush=True)
try:run()
except Exception as failure:print('Workspace command supervisor: '+str(failure),file=sys.stderr);sys.exit(125)
""".trimIndent()
        // Match WorkspaceBash: wsl.exe must not reparse quotes inside Python source.
        private val BOOTSTRAP="import base64;exec(base64.b64decode('"+
            Base64.getEncoder().encodeToString(SUPERVISOR.toByteArray(UTF_8))+"'))"
    }
}
