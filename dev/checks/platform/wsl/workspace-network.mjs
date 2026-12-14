import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {once} from 'node:events';
import {access, constants, mkdtemp, mkdir, readFile, rm, writeFile} from 'node:fs/promises';
import {createServer} from 'node:net';
import {join} from 'node:path';
import {homedir, tmpdir} from 'node:os';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {repositoryRoot} from '../../support/repository.cjs';

const root=repositoryRoot(import.meta.url);
const {machine,location}=await readDocumentedMachine(join(root,'docs/plugin/harness/workspace-sandbox.md'),{
  section:'工单联网',labels:{NW01:'启动联网命令',NW02:'收到预期字节',NW03:'对端拒绝连接',NW04:'请求中取消'}
});
const dir=await mkdtemp(join(tmpdir(),'ticket-net-'));
const work=join(dir,'work'),input=join(dir,'input');
const token=randomUUID();
const installed=[];
for(const name of ['claude','codex','dsh']){
  const path=join(homedir(),'.local/bin',name);
  if(await access(path,constants.X_OK).then(()=>true,()=>false)) installed.push(path);
}
const command=`
import os,shutil,socket,ssl,subprocess,sys
from pathlib import Path
for program in sys.argv[2:]:
    assert shutil.which(Path(program).name)==program,program
    probe=subprocess.run([program,'--version'],capture_output=True,timeout=8)
    assert probe.returncode==0 and probe.stdout.strip(),(program,probe.returncode)
with socket.create_connection(('localhost',int(sys.argv[1])),timeout=6) as stream:
    chunk=stream.recv(128)
    assert chunk
    Path('proof').write_bytes(chunk)
assert Path('/etc/passwd').is_file() and Path('/etc/resolv.conf').is_file() and ssl.create_default_context().get_ca_certs()
try: Path(os.environ['INPUT_KEEP']).write_text('changed')
except OSError: pass
else: raise Exception('read-only mount changed')
`;
const traces=[];
async function check(mode,event,expected){
  const server=createServer();
  server.listen(0,'127.0.0.1');
  await once(server,'listening');
  const port=server.address().port;
  if(mode==='refuse') await new Promise(resolve=>server.close(resolve));
  const process=spawn('systemd-run',['--user','--scope','--quiet','-p','TasksMax=32','-p','MemoryMax=2G',
    '/usr/bin/python3','-I','-B',join(root,'platform/wsl/resources/workspace-supervisor.py')],{timeout:40000,windowsHide:true});
  const done=once(process,'close');
  const error=[];
  process.stderr.on('data',chunk=>error.push(chunk));
  let peer;
  server.on('connection',socket=>{
    peer=socket;
    socket.on('error',err=>{if(err.code!=='ECONNRESET') throw err;});
    socket.resume();
    if(mode==='cancel')process.stdin.end();
    else socket.end(token);
  });
  process.stdin.write(JSON.stringify({identity:'net-test',argv:['/usr/bin/python3','-I','-B','-c',command,String(port),
    ...(mode==='ok'?installed:[])],
    mounts:[{path:work,source:work,writable:true,protectGit:true},{path:input,source:input,writable:false,protectGit:false}],
    excluded:[],cwd:work,scratch:join(work,'.reduction-tmp'),unrestricted:false,
    environment:{INPUT_KEEP:join(input,'keep')},timeoutMs:35000,outputLimitBytes:1048576})+'\n');
  try {
    const [code,signal]=await done;
    const evidence=location(event)+' '+Buffer.concat(error).toString().slice(-350);
    assert.equal(signal,null,evidence);
    assert.notEqual(code,125,location('NW01')+' '+evidence);
    if(mode==='ok'){
      assert.equal(code,0,evidence);
      assert.equal(await readFile(join(work,'proof'),'utf8'),token,evidence);
      assert.equal(await readFile(join(input,'keep'),'utf8'),'original',evidence);
    }else if(mode==='refuse'){
      assert.notEqual(code,0,evidence);
      assert.match(evidence,/ConnectionRefusedError/);
    }else{
      assert(peer,evidence);
      if(!peer.closed) await once(peer,'close',{signal:AbortSignal.timeout(2500)});
      assert.equal(code,143,evidence);
    }
    traces.push([{event:'NW01',state:'Running'},{event,state:expected}]);
  }finally{
    process.stdin.destroy();
    peer?.destroy();
    if(server.listening)server.close();
  }
}
try {
  await mkdir(work);await mkdir(input);
  await writeFile(join(input,'keep'),'original');
  await check('ok','NW02','Received');
  await check('refuse','NW03','Failed');
  await check('cancel','NW04','Stopped');
  console.log(machine.verifyCoverage(traces), installed.map(path=>path.split('/').pop()));
}finally{await rm(dir,{recursive:true,force:true});}
