import assert from 'node:assert/strict';
import {execFileSync,spawnSync} from 'node:child_process';
import {copyFileSync,mkdtempSync,readFileSync,rmSync,writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {repositoryRoot} from '../../support/repository.cjs';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const root=repositoryRoot(import.meta.url);
const run=(command,args)=>execFileSync(command,args,{cwd:root,encoding:'utf8',windowsHide:true}).trim();
const sha=ref=>run('git',['rev-parse','--verify','--end-of-options',ref+'^{commit}']);
assert.equal(process.argv.length,3,'npm run compare:harness --prefix dev/checks -- <baseline>');
const baseline=sha(process.argv[2]);
const desktop='app/desktop-superagent-host';
const integration='dev/checks/integration/superagent-runtime';
const cases=[desktop+'/test/BetaDispatchIntegrationTest.kt',desktop+'/test/HarnessReplayTest.kt',desktop+'/test/CardDeliveryRegressionTest.kt',
  desktop+'/test/QueuedCorrectionTest.kt',integration+'/test/RequestCorrectionTest.kt'];
const correction=integration+'/build/test-results/test/TEST-com.mindtravel.reduction.checks.superagentruntime.RequestCorrectionTest.xml';
const {machine}=await readDocumentedMachine(join(root,'docs/plugin/harness/superagent-delivery.md'),{
  section:'派单参数和工作区简介',labels:{DR01:'名称含数字',DR02:'省略内部目录名',DR03:'未获授权的目录',DR04:'简介过长',DR05:'简介可保存'}
});

function replay(cwd,old) {
  const outputs=[desktop+'/build/harness-replay.json',desktop+'/build/card-delivery.json',correction,desktop+'/build/queued-correction.json'];
  for(const file of outputs)rmSync(join(cwd,file),{force:true});
  const args=['gradlew','--offline','--max-workers=3','--continue',
    ':app:desktop-superagent-host:test','--rerun','--tests','*HarnessReplayTest','--tests','*CardDeliveryRegressionTest',
    '--tests','*QueuedCorrectionTest',':dev:checks:integration:superagent-runtime:test','--rerun','--tests','*RequestCorrectionTest'];
  if(!old){
    rmSync(join(cwd,desktop,'build/task-card-links.json'),{force:true});
    rmSync(join(cwd,'plugin/standard/cards/tools/build/card-delivery.json'),{force:true});
    args.splice(args.indexOf(':dev:checks:integration:superagent-runtime:test'),0,
      '--tests','*TaskCardLinkTest','--tests','*TaskProgressTest');
    args.push(':plugin:standard:cards:tools:test','--rerun','--tests','*CardDeliveryEvidenceTest');
  }
  const build=spawnSync('bash',args,{cwd,encoding:'utf8',windowsHide:true,maxBuffer:16*1024*1024});
  if(build.error)throw build.error;
  if(build.status!==0) {
    const failed=build.stdout.split('\n').filter(line=>line.startsWith('> Task ') && line.endsWith(' FAILED'));
    if(!old || !failed.length || failed.some(line=>!args.includes(line.split(' ')[2]))){
      throw Error(build.stdout.slice(-2500)+build.stderr.slice(-1200));
    }
  }
  const [routing,delivery,xml,queue]=outputs.map(file=>readFileSync(join(cwd,file),'utf8'));
  const checks={};
  const rows=JSON.parse(routing);
  assert.deepEqual(rows.map(row=>row.edge),['DR01','DR02','DR03','DR04','DR05']);
  const [named,missing,denied,long,normal]=rows;
  for(const row of [named,missing])checks[row.edge]=row.accepted && row.tickets===1 && row.hostNamed && !row.asksForDirectory;
  checks.DR03=denied.workspaceRefused && denied.tickets===0;
  checks.DR04=long.unchanged && long.explicitFailure && long.noRetry;
  checks.DR05=normal.saved;
  const cards=JSON.parse(delivery);
  assert.deepEqual(cards.map(row=>row.event),['CEK01','CEK02','CEK03','CEK04','CEK05']);
  for(const row of cards){
    assert.notEqual(row.accepted,row.refused,'No conclusive report receipt for '+row.event);
    checks[row.event]=['CEK02','CEK03','CEK05'].includes(row.event)?row.accepted:row.refused;
  }
  assert.doesNotMatch(xml,/<(?:error|skipped)\b|<failure (?![^>]*type="(?:java.lang.AssertionError|org.junit.ComparisonFailure)")/);
  for(const [,name,body] of xml.matchAll(/<testcase name="(RC\w+)"[^>]*?(?:\/>|>([\s\S]*?)<\/testcase>)/g)){
    checks[name.split('_').at(-2)]=!body?.includes('<failure ');
  }
  assert.deepEqual(Object.keys(checks).filter(id=>id.startsWith('RC')).sort(),['RC03','RC05','RC07']);
  const queued=JSON.parse(queue);
  checks.CQ01=queued.early && queued.copies===1;
  checks.CQ02=queued.tickets===0;
  assert.equal(build.status===0,Object.values(checks).every(Boolean),'Gradle and receipts disagree');
  return {checks,routing:rows,delivery:cards,queued};
}

const temp=mkdtempSync(join(tmpdir(),'reduction-harness-'));
let before;
try {
  const archive=join(temp,'source.tar');
  run('git',['archive','--output='+archive,baseline]);
  run('tar',['-xf',archive,'-C',temp]);
  for(const file of cases)copyFileSync(join(root,file),join(temp,file));
  before=replay(temp,true);
} finally { rmSync(temp,{recursive:true,force:true}); }
const after=replay(root,false);
const queue=await readDocumentedMachine(join(root,'docs/plugin/harness/request-correction.md'),{
  section:'连续说两句话',labels:{CQ01:'首轮未返回时收到改口',CQ02:'处理迟到的派单决定'}
});
assert.ok(after.checks.CQ01 && after.checks.CQ02);
queue.machine.verifyCoverage([[{event:'CQ01',state:'Marked'},{event:'CQ02',state:'Clear'}]]);
const links=await readDocumentedMachine(join(root,'docs/plugin/harness/superagent-delivery.md'),{
  section:'任务里的成品入口',labels:{CL01:'没有完成报告',CL02:'成品通过核验',CL03:'重读同一报告',CL04:'原件已删除或授权收回'}
});
const [waiting,...ready]=JSON.parse(readFileSync(join(root,desktop,'build/task-card-links.json'),'utf8'));
links.machine.verifyCoverage([[waiting],ready]);
const edge=(event,state)=>({event,state:after.checks[event]?state:'Unexpected'});
machine.verifyCoverage([[edge('DR01','Running'),edge('DR04','Unchanged')],
  [edge('DR02','Running'),edge('DR05','Updated')],[edge('DR03','Refused')]]);
for(const [file,...args] of [['app/desktop-superagent-host/card-delivery.mjs'],
  ['plugin/harness/superagent/request-correction.mjs',correction]]){
  run(process.execPath,['dev/checks/'+file,...args]);
}
const changed=Object.keys(before.checks).filter(id=>!before.checks[id] && after.checks[id]);
const report={baseline,current:sha('HEAD'),dirty:!!run('git',['status','--porcelain','--untracked-files=no']),changed,before,after};
writeFileSync(join(root,desktop,'build/harness-comparison.json'),JSON.stringify(report,null,2)+'\n');
console.table(Object.entries(after.checks).map(([id,pass])=>({id,before:before.checks[id],after:pass})));
console.log('Recovered:',changed.join(', ') || 'none');
