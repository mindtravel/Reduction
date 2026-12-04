package com.mindtravel.reduction.platform.wsl

import com.mindtravel.reduction.runtime.platform.WorkspaceSupervisorFactory
import com.mindtravel.reduction.runtime.workspace.WorkspaceCommandSupervisor
import com.mindtravel.reduction.runtime.api.desktop.DesktopDefaults
import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

internal class LinuxWorkspaceCommandSupervisor(private val startLinuxScope: (String) -> Process) : WorkspaceCommandSupervisor {
    override fun start(): Process = startLinuxScope(BOOTSTRAP)

    companion object {
        private val SUPERVISOR = """
import base64,ctypes,json,os,select,signal,subprocess,sys,time
from pathlib import Path
def native(raw):
    if not os.path.isabs(raw):
        raw=subprocess.check_output([${org.json.JSONObject.quote(DesktopDefaults.linuxTool("wslpath"))},'-a',raw],text=True).strip()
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
    args=[${org.json.JSONObject.quote(DesktopDefaults.linuxTool("bubblewrap"))},'--die-with-parent','--new-session','--unshare-all','--unshare-user','--disable-userns',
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

public class LinuxWorkspaceCommandSupervisorFactory : WorkspaceSupervisorFactory {
    override fun create(startLinuxScope: (String) -> Process): WorkspaceCommandSupervisor = LinuxWorkspaceCommandSupervisor(startLinuxScope)
}
