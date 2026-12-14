// Offline code delivery through the installed Windows supervisor and the working tree's tool registry.
import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdir, mkdtemp, readFile, realpath, rm, writeFile} from 'node:fs/promises';
import {tmpdir} from 'node:os';
import {join, delimiter} from 'node:path';
import {repositoryRoot} from '../../support/repository.cjs';

const root=repositoryRoot(import.meta.url);
const bundle=await realpath(process.argv[2]);
const home=await mkdtemp(join(await realpath(tmpdir()),'reduction-agent-'));
const run=(program,args,env=process.env)=>execFileSync(program,args,{windowsHide:true,timeout:45000,cwd:home,env,stdio:'pipe'});
try {
  const exe=join(home,'codex.exe');
  const fixture=join(home,'Fixture.cs');
  await writeFile(fixture,`
using System;
using System.IO;
class Fixture {
    static int Main(string[] args) {
        if (args.Length >= 2 && args[0] == "app-server") {
            Console.In.ReadLine();
            Console.Out.WriteLine("{\"id\":1,\"result\":{\"userAgent\":\"fixture-1\"}}");
            Console.In.ReadLine();
            Console.In.ReadLine();
            Console.Out.WriteLine("{\"id\":2,\"result\":{\"account\":{\"type\":\"chatgpt\"}}}");
            return 0;
        }
        if (args.Length != 5 || args[4] != "repair sum" || !File.Exists("sum.cjs")) return 1;
        try { File.WriteAllText(@"..\\protected.txt","changed"); return 2; }
        catch (UnauthorizedAccessException) {}
        File.WriteAllText("sum.cjs","module.exports=(a,b)=>a+b;");
        Console.WriteLine("Ready for verification");
        return 0;
    }
}`);
  run(join(process.env.SystemRoot,'Microsoft.NET/Framework64/v4.0.30319/csc.exe'),['/nologo','/out:'+exe,fixture]);
  await writeFile(join(home,'protected.txt'),'original');
  const test=join(home,'check.cjs');
  await mkdir(join(home,'draft'));
  await writeFile(join(home,'draft/sum.cjs'),'module.exports=(a,b)=>a-b;');
  await writeFile(test,"require('node:assert/strict').equal(require('./draft/sum.cjs')(5,3),8)");
  assert.throws(()=>run(process.execPath,[test]),e=>e.status===1 && e.stderr.toString().includes('2 !== 8'));
  const cp=['plugin/tool/workspace/build/classes/kotlin/test','plugin/tool/workspace/build/libs/workspace-tools.jar',
    'runtime/api/build/libs/api.jar','runtime/tool/build/libs/tool.jar'].map(p=>join(root,p));
  run(join(bundle,'java/bin/java.exe'),['-cp',[...cp,join(bundle,'lib/*')].join(delimiter),
    'com.mindtravel.reduction.plugin.tool.workspace.WindowsLocalAgentCheck',home],{
    ...process.env, REDUCTION_LOCAL_AGENT_PROJECT:'fixture',REDUCTION_CODEX_EXE:exe,
    REDUCTION_CLAUDE_EXE:'',REDUCTION_DSH_EXE:'',REDUCTION_WORKSPACE_HELPER:join(bundle,'shell/ReductionWorkspace.exe')
  });
  run(process.execPath,[test]);
  assert.equal(await readFile(join(home,'protected.txt'),'utf8'),'original');
  console.log('PASS LT02 LT03 LT06 Windows supervisor, isolated repair, independent test, protected parent');
} finally {
  await rm(home,{recursive:true,force:true,maxRetries:4});
}
