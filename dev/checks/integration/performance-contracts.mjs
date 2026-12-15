import fs from 'node:fs/promises';
import path from 'node:path';
import os from 'node:os';
import {spawn} from 'node:child_process';
import {createHash} from 'node:crypto';
import {finished} from 'node:stream/promises';
import {repositoryRoot} from '../support/repository.cjs';
import {evaluatePerformance, formatMarkdown, formatConsole} from '../support/performance/evaluator.mjs';
import {readFrozenReference, readFrozenNativeReference, snapshotJarDirectory, assertSameSnapshot} from '../support/performance/reference.mjs';

const root = repositoryRoot(import.meta.url);
const args = process.argv.slice(2);
const options = {samples:5, cpu:1, library:path.join(root,'platform/windows/build/install/reduction/lib')};
const names = new Map([['--reference','reference'],['--output','output'],['--library','library'],
  ['--reference-library','referenceLibrary'],['--samples','samples'],['--cpu','cpu'],['--jdk','jdk'],['--strace','strace']]);
while (args.length) {
  const key = args.shift();
  if (!names.has(key) || !args.length || args[0].startsWith('--'))
    throw new Error('Usage: performance-contracts.mjs --reference <frozen-assets> --output <empty-directory> [--library <lib>] [--reference-library <lib>] [--samples N] [--cpu N] [--jdk <jdk>] [--strace <executable>]');
  options[names.get(key)] = args.shift();
}
if (!options.reference || !options.output) throw new Error('--reference and --output are required');
for (const key of ['reference','output','library','referenceLibrary','jdk','strace']) if (options[key]) options[key] = path.resolve(options[key]);
options.samples = Number(options.samples); options.cpu = Number(options.cpu);
if (!Number.isInteger(options.samples) || options.samples < 1 || !Number.isFinite(options.cpu) || options.cpu < 1)
  throw new Error('samples must be a positive integer and CPU rate must be >=1');
await fs.mkdir(options.output, {recursive:true});
if ((await fs.readdir(options.output)).length) throw new Error('Evidence directory must be empty');
const sha = data => createHash('sha256').update(data).digest('hex');
const environment = {platform:process.platform, architecture:process.arch, node:process.version,
  cpuModel:os.cpus()[0]?.model, logicalCpus:os.cpus().length, samples:options.samples, cpuRate:options.cpu};
async function suiteInputs() {
  const paths = [
    'dev/checks/integration/performance-contracts.mjs',
    'dev/checks/package.json', 'dev/checks/package-lock.json',
    'dev/checks/plugin/standard/ui/phone-ui-performance.mjs',
    'dev/checks/plugin/standard/ui/performance-browser.mjs',
    'dev/checks/plugin/standard/ui/performance-probe.mjs',
    'dev/checks/plugin/standard/ui/resize-panes-performance.mjs',
    'dev/checks/plugin/standard/ui/chat-resilience-contract.mjs',
    'dev/checks/plugin/standard/ui/chat-input-performance-contract.mjs',
    'dev/checks/support/browser/settings-fixture.mjs',
    'dev/checks/support/repository.cjs'
  ];
  async function walk(relative) {
    for (const item of await fs.readdir(path.join(root,relative), {withFileTypes:true})) {
      if (item.name==='__pycache__' || item.name==='node_modules' || item.name==='build') continue;
      const name=relative+'/'+item.name;
      if (item.isDirectory()) await walk(name);
      else if (item.isFile() && /\.(?:mjs|cjs|js|py|java|kt|json|md)$/.test(item.name)) paths.push(name);
    }
  }
  await walk('dev/checks/support/performance');
  await walk('dev/checks/platform/windows/performance/native');
  const hashes={};
  for (const name of [...new Set(paths)].sort()) hashes[name]=sha(await fs.readFile(path.join(root,name)));
  return hashes;
}
const testInputs = await suiteInputs();
const referenceBefore = await readFrozenReference(options.reference);
const productionBefore = await snapshotJarDirectory(options.library);
const nativeReferenceBefore = options.referenceLibrary ? await readFrozenNativeReference(options.referenceLibrary) : null;
const snapshotDescription = ({assets, metadata, ...description}) => description;
const execution = {schema:1,status:'running',startedAt:new Date().toISOString(),root,options,environment,
  testInputs,testInputsSha256:sha(JSON.stringify(testInputs)),referenceInputs:snapshotDescription(referenceBefore),
  productionJars:productionBefore,nativeReferenceInputs:nativeReferenceBefore ? snapshotDescription(nativeReferenceBefore) : null,stages:[]};
const saveExecution = () => fs.writeFile(path.join(options.output,'execution.json'),JSON.stringify(execution,null,2)+'\n');
await saveExecution();

async function collect(id, executable, argv, {control=false, reportFile='report.json'}={}) {
  const output = path.join(options.output,id);
  const record = {id,command:[executable,...argv],status:'running',kind:control?'probe-control':'measurement',report:id+'/'+reportFile,log:id+'.log'};
  execution.stages.push(record); await saveExecution();
  const logPath = path.join(options.output,record.log);
  const file = await fs.open(logPath,'wx'); const log = file.createWriteStream();
  const started = performance.now(); let result = null;
  try {
    const child = spawn(executable,argv,{cwd:root,env:process.env,windowsHide:true,stdio:['ignore','pipe','pipe']});
    child.stdout.on('data',data=>{log.write(data);process.stdout.write(data);});
    child.stderr.on('data',data=>{log.write(data);process.stderr.write(data);});
    const exit = await new Promise((resolve,reject)=>{
      child.once('error',reject); child.once('close',(code,signal)=>resolve({code,signal}));
    });
    record.exitCode = exit.code; record.signal = exit.signal;
    result = JSON.parse(await fs.readFile(path.join(output,reportFile),'utf8'));
    if (!Array.isArray(result.cases) || !result.cases.length) throw new Error(id+': no case observations in report.json');
    if (!(control ? result.status==='passed' : ['measured','observed'].includes(result.status))) throw new Error(id+': collector status '+String(result.status));
    if (control && (result.cases.length!==3 || result.cases.some(c=>c.status!=='passed'||!c.correctness?.checks?.length||c.correctness.checks.some(k=>k.passed!==true)))) throw new Error(id+': probe controls did not all pass');
    if (result.collectionErrors?.length) throw new Error(id+': '+result.collectionErrors.length+' collection error(s)');
    for (const key of ['sourceDrift','testInputDrift']) {
      if (Array.isArray(result[key]) && result[key].length) throw new Error(id+': '+key+' '+result[key].join(', '));
    }
    const budgetFailure = exit.code === 1 && result.gateStatus === 'failed' &&
      ['measured', 'observed'].includes(result.status) && !result.collectionErrors?.length;
    record.status = exit.code === 0 || budgetFailure ? 'collected' : 'failed';
    record.producerGateStatus = result.gateStatus ?? null;
    if (exit.code !== 0 && !budgetFailure) record.error = 'Collector exited '+(exit.signal || exit.code);
    record.reportSha256 = sha(await fs.readFile(path.join(output,reportFile)));
  } catch (error) {record.status='failed';record.error=error.stack || String(error);}
  finally {log.end();await finished(log);record.durationMs=performance.now()-started;record.logSha256=sha(await fs.readFile(logPath));await saveExecution();}
  return result;
}

const browserOutput = path.join(options.output,'browser');
const browser = await collect('browser',process.execPath,[
  'dev/checks/plugin/standard/ui/performance-browser.mjs','--reference',options.reference,
  '--output',browserOutput,'--samples',String(options.samples),'--cpu',String(options.cpu)]);
const nativeArgs = ['dev/checks/platform/windows/performance/native/run-native.py','--library',options.library,
  '--output',path.join(options.output,'native'),'--cpu',String(options.cpu)];
if (options.referenceLibrary) nativeArgs.push('--reference-library',options.referenceLibrary);
if (options.jdk) nativeArgs.push('--java-home',options.jdk);
if (options.strace) nativeArgs.push('--strace',options.strace);
const native = await collect('native',process.env.PYTHON || (process.platform==='win32'?'python':'python3'),nativeArgs);
const resizePanes = await collect('resize-panes',process.execPath,[
  'dev/checks/plugin/standard/ui/resize-panes-performance.mjs',
  '--output',path.join(options.output,'resize-panes')]);
const storageControls = await collect('storage-controls',process.execPath,[
  'dev/checks/plugin/standard/ui/performance-browser.mjs','--storage-controls',
  '--output',path.join(options.output,'storage-controls'),'--cpu',String(options.cpu)],
  {control:true,reportFile:'storage-controls.json'});
const cases = [browser,native,resizePanes].flatMap(result=>Array.isArray(result?.cases)?result.cases:[]);
const referenceCases = [browser,native].flatMap(result=>Array.isArray(result?.referenceCases)?result.referenceCases:[]);
const frozenReference = {...(browser?.reference || {}),frozen:true,sha256:referenceBefore.metadataSha256,
  metadataSha256:referenceBefore.metadataSha256,assetTreeSha256:referenceBefore.assetTreeSha256};
const input = {schema:2,cases,referenceCases,environment:{...environment,browser:browser?.environment??null,native:native?.environment??null},reference:{...frozenReference,browser:frozenReference,native:native?.reference??null}};
await fs.writeFile(path.join(options.output,'observations.json'),JSON.stringify(input,null,2)+'\n');
let report;
try { report = evaluatePerformance(input); }
catch (error) { report = {schema:1,status:'failed',evaluationError:error.stack || String(error),cases:[]}; }
const artifactDrift=[];
report.testInputDrift=[];
try {
  const finalTestInputs=await suiteInputs();
  report.testInputDrift=[...new Set([...Object.keys(testInputs),...Object.keys(finalTestInputs)])].filter(name=>testInputs[name]!==finalTestInputs[name]);
} catch (error) {report.testInputDrift.push(String(error));}
async function verifyStable(label, before, read) {
  try {
    const after=await read();
    assertSameSnapshot(before,after,label);
    if (before.metadataSha256 && after.metadataSha256!==before.metadataSha256) throw new Error(label+': metadata identity changed');
  }
  catch (error) {artifactDrift.push({scope:label,error:String(error)});}
}
await verifyStable('frozen browser reference',referenceBefore,()=>readFrozenReference(options.reference,{expectedMetadataSha256:referenceBefore.metadataSha256}));
await verifyStable('production JARs through final P13',productionBefore,()=>snapshotJarDirectory(options.library));
if (nativeReferenceBefore) await verifyStable('frozen native reference',nativeReferenceBefore,()=>readFrozenNativeReference(options.referenceLibrary));
if (browser?.reference?.assetTreeSha256 && browser.reference.assetTreeSha256!==referenceBefore.assetTreeSha256)
  artifactDrift.push({scope:'browser collector reference',error:'Collector did not use the validated asset tree'});
for (const [name, expected] of Object.entries(browser?.sourceHashes??{})) {
  try {
    const full=path.resolve(root,name);
    if (!full.startsWith(root+path.sep) || sha(await fs.readFile(full))!==expected)
      artifactDrift.push({scope:'current browser source',error:name});
  } catch(error) {artifactDrift.push({scope:'current browser source',error:name+': '+String(error)});}
}
report.artifactDrift=artifactDrift;
if (report.testInputDrift.length || artifactDrift.length) {report.performanceStatus=report.status;report.status='failed';}
report.storageControls = storageControls ? {status:storageControls.status,cases:storageControls.cases?.length,report:'storage-controls/storage-controls.json'} : {status:'missing'};
report.execution = {testInputsSha256:execution.testInputsSha256,stages:execution.stages,observations:'observations.json',
  observationsSha256:sha(await fs.readFile(path.join(options.output,'observations.json')))};
if (execution.stages.some(stage=>stage.status==='failed')) {
  report.performanceStatus=report.status; report.status='failed';
  report.collectionErrors=execution.stages.filter(stage=>stage.status==='failed').map(stage=>({id:stage.id,error:stage.error}));
}
const producerGateFailures = execution.stages.filter(stage=>stage.producerGateStatus==='failed').map(stage=>stage.id);
if (producerGateFailures.length) {
  report.performanceStatus ??= report.status;
  report.status='failed'; report.producerGateFailures=producerGateFailures;
}
await fs.writeFile(path.join(options.output,'report.json'),JSON.stringify(report,null,2)+'\n');
if (!report.evaluationError) {
  const integrityLines=['','## Collection and input integrity','','| Stage | Status | Exit | Producer gate |','|---|---|---:|---|',
    ...execution.stages.map(stage=>'| '+[stage.id,stage.status,stage.exitCode??'—',stage.producerGateStatus??'—'].join(' | ')+' |'),'',
    'Test input drift: '+JSON.stringify(report.testInputDrift)+'.',
    'Artifact drift: '+JSON.stringify(report.artifactDrift)+'.',
    'Collection errors: '+JSON.stringify(report.collectionErrors??[])+'.',
    'Validated reference metadata SHA-256: '+referenceBefore.metadataSha256+'.',''];
  await fs.writeFile(path.join(options.output,'report.md'),formatMarkdown(report)+integrityLines.join('\n'));
  console.log(formatConsole(report));
} else console.error(report.evaluationError);
execution.status=report.status;execution.completedAt=new Date().toISOString();await saveExecution();
console.log('Performance report: '+path.join(options.output,'report.json'));
process.exitCode=report.status==='passed'?0:1;
