import {repositoryRoot} from '../../../support/repository.cjs';
// Run after :platform:windows:installDist, using Node with node:sqlite and Java 17.
// node dev/checks/platform/windows/performance/desktop-requests.mjs --output /tmp/desktop-requests.json
import assert from 'node:assert/strict';
import {randomUUID, createHash} from 'node:crypto';
import {spawnSync} from 'node:child_process';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {performance} from 'node:perf_hooks';
import {DatabaseSync} from 'node:sqlite';
import {setTimeout as delay} from 'node:timers/promises';
import {fileURLToPath} from 'node:url';
import {parseArgs} from 'node:util';
import fixture from '../../../support/desktop/isolated-host.cjs';
import settingsFixture from '../../../support/desktop/settings-fixture.cjs';

const {values} = parseArgs({options:{
  output:{type:'string'}, cold:{type:'string',default:'10'}, warm:{type:'string',default:'30'},
}});
function count(value, name) {
  const n = Number(value);
  assert(Number.isSafeInteger(n) && n > 0, '--' + name + ' must be a positive integer');
  return n;
}
const coldCount = count(values.cold, 'cold');
const warmCount = count(values.warm, 'warm');
const warmupCount = 5, spacingMs = 100;
const root = repositoryRoot(import.meta.url);
const library = path.resolve(process.env.REDUCTION_TEST_LIBRARY || path.join(root, 'platform/windows/build/install/reduction/lib'));
async function jarHash(name) {
  return createHash('sha256').update(await fs.readFile(path.join(library, name))).digest('hex');
}
const desktopJarSha256 = await jarHash('desktop.jar');
const applicationJarSha256 = await jarHash('application.jar');
const javaVersion = spawnSync(fixture.java, ['-version'], {encoding:'utf8', windowsHide:true});
if (javaVersion.error) throw javaVersion.error;
assert.equal(javaVersion.status, 0, javaVersion.stderr);
const sandbox = await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-perf-requests-'));
const project = 'performance', order = 'isolated-order';
const workspace = path.join(sandbox, 'workspace');
const profile = path.join(sandbox, 'profile');
const database = path.join(profile, 'data/workspace-chiefs/work-orders.sqlite3');
const env = Object.fromEntries(['PATH','Path','SystemRoot','WINDIR','SystemDrive','ComSpec','PATHEXT','LANG','LC_ALL',
  'JAVA_HOME','TMP','TEMP','TMPDIR'].filter(k => process.env[k]).map(k => [k,process.env[k]]));
env.REDUCTION_TOOLS_DIR = path.join(profile, 'tools');

const steps = {
  ready:'JVM launch through the isolated host readiness poll (up to 100 ms polling granularity)',
  recovered:'JVM launch through a correct first evidence page on a previously populated profile',
  read:'POST /chief/order-review-material, latest five evidence entries',
  write:'POST /chief/order-evidence, append one unique human evidence entry',
  control:'POST /chief/topics, same loopback transport and JSON decoding, no work-order lookup',
};
const notes = [];
let host;
async function request(endpoint, input, close = false) {
  const headers = {'X-Reduction':'1','Content-Type':'application/json'};
  if (close) headers.Connection = 'close';
  const start = performance.now();
  const response = await fetch(host.base + '/chief/' + endpoint, {
    method:'POST', headers,
    body:JSON.stringify(input), signal:AbortSignal.timeout(30000),
  });
  const headersAt = performance.now();
  const body = await response.text();
  const bodyAt = performance.now();
  const value = JSON.parse(body);
  const end = performance.now();
  assert.equal(response.status, 200, endpoint + ': ' + JSON.stringify(value));
  return {value, timing:{total:end-start, throughHeaders:headersAt-start, bodyRead:bodyAt-headersAt,jsonParse:end-bodyAt}};
}
async function readPage(close = false) {
  const {value, timing} = await request('order-review-material', {project, order, kind:'evidence'}, close);
  assert.deepEqual(value.items.map(row => [row.source,row.note]), notes.slice(-5).reverse().map(note => ['test',note]));
  return timing;
}
async function append() {
  const note = 'Synthetic acceptance evidence ' + String(notes.length+1).padStart(3,'0');
  const input = {project, order, request:randomUUID(), source:'test', note};
  const {value, timing} = await request('order-evidence', input);
  assert.equal(value.ok, true);
  notes.push(note);
  return timing;
}
async function control(close = false) {
  const {value, timing} = await request('topics', {}, close);
  assert.equal(typeof value.unknown, 'string');
  return timing;
}
function summary(samples) {
  const sorted = [...samples].sort((a,b) => a-b);
  const at = fraction => +sorted[Math.ceil(sorted.length*fraction)-1].toFixed(2);
  return {n:sorted.length,p50:at(.5),p90:at(.9),p95:at(.95),max:at(1)};
}
function summarize(rows) {
  const report = {};
  for (const key of Object.keys(rows[0])) {
    const sample = rows[0][key];
    if (typeof sample === 'number') report[key] = summary(rows.map(r => r[key]));
    else report[key] = Object.fromEntries(Object.keys(sample).map(k => [k,summary(rows.map(r => r[key][k]))]));
  }
  return report;
}

const cold = [], warm = [], transport = [];
const diagnosticRounds = Math.min(warmCount, 12);
try {
  await fs.mkdir(workspace);
  await fs.mkdir(profile);
  host = await fixture.open(profile, library, env);
  const settings = JSON.parse(await host.call('loadSettings',[]));
  settings.opencodeEnabled = true;
  settings.agentDirectories = [{projectId:project, path:workspace, writable:false}];
  assert(await settingsFixture.saveSettings(host.call.bind(host),settings));
  // The desktop integration suite seeds a synthetic human-owned order in this same table.
  const db = new DatabaseSync(database);
  try {
    db.prepare('INSERT INTO delivery_order (id,project,title,deliverable,acceptance,topic,stage,updated) VALUES (?,?,?,?,?,?,?,?)')
      .run(order,project,'Performance fixture','Synthetic report','Verified note','docs','open',1);
  } finally { db.close(); }
  for (let i=0;i<6;i++) await append();
  await readPage();
  const startedAt = new Date().toISOString();
  for (let i=0;i<coldCount;i++) {
    await host.close();
    host = null;
    const start = performance.now();
    host = await fixture.open(profile, library, env);
    const ready = performance.now()-start;
    const read = await readPage();
    const recovered = performance.now()-start;
    const write = await append();
    await readPage();
    cold.push({ready,recovered,read,write});
  }
  for (let i=0;i<warmupCount+warmCount;i++) {
    const controlTime = await control();
    const write = await append();
    const read = await readPage();
    if (i>=warmupCount) warm.push({write,read,control:controlTime});
    await delay(spacingMs);
  }
  // Counterbalance request order, then compare default pooling with explicit connection close.
  // All four operations run against the exact same persisted evidence and pause before every request.
  const variants = [['readDefault',readPage,false],['readClose',readPage,true],
    ['topicsDefault',control,false],['topicsClose',control,true]];
  for (let round=0;round<diagnosticRounds;round++) {
    const results = {};
    for (let i=0;i<variants.length;i++) {
      const [key, run, close] = variants[(round+i)%variants.length];
      await delay(spacingMs);
      results[key] = await run(close);
    }
    transport.push(results);
  }
  await host.close();
  host = null;
  const ledger = new DatabaseSync(database, {readOnly:true});
  try {
    const stored = ledger.prepare('SELECT source,note FROM order_evidence WHERE order_id=? ORDER BY rowid').all(order);
    assert.deepEqual(stored.map(row => [row.source,row.note]),notes.map(note => ['test',note]));
  } finally { ledger.close(); }
  const report = {schema:1,scenario:'desktop-work-order-evidence',startedAt,finishedAt:new Date().toISOString(),unit:'ms',
    params:{coldCount,warmCount,warmupCount,diagnosticRounds,spacingMs,seedNotes:6,orders:1,concurrency:1},
    operations:steps, coldSemantics:'Fresh JVM, same populated database and OS caches; read is the first business request; write follows that read.',
    environment:{node:process.version,platform:process.platform,arch:process.arch,cpu:os.cpus()[0]?.model,logicalCpus:os.cpus().length,
      java:(javaVersion.stderr || javaVersion.stdout).trim().split(/\r?\n/)[0],
      desktopJarSha256,applicationJarSha256},
    summaries:{cold:summarize(cold),warm:summarize(warm),transport:summarize(transport)},samples:{cold,warm,transport},correctness:{allPagesVerified:true,durableUniqueNotes:notes.length}};
  const json = JSON.stringify(report,null,2)+'\n';
  if (values.output) {
    const output = path.resolve(values.output);
    await fs.mkdir(path.dirname(output), {recursive:true});
    await fs.writeFile(output, json);
  } else process.stdout.write(json);
} finally {
  if(host) await host.close();
  await fs.rm(sandbox,{recursive:true,force:true});
}
