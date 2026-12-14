import assert from 'node:assert/strict';
import {spawn} from 'node:child_process';
import {randomUUID} from 'node:crypto';
import {once} from 'node:events';
import fs from 'node:fs';
import net from 'node:net';
import path from 'node:path';
import {DatabaseSync} from 'node:sqlite';
import {setTimeout as delay} from 'node:timers/promises';
import puppeteer from 'puppeteer-core';
import {compareRounds, readWireRounds} from './workspace-tool-wire.mjs';

const [distribution, java, reports] = process.argv.slice(2);
assert(fs.statSync(path.join(distribution,'lib')).isDirectory());
const key = process.env.DEEPSEEK_API_KEY;
assert(key, 'The preview test requires an official DeepSeek credential');
delete process.env.DEEPSEEK_API_KEY;
delete process.env.REDUCTION_TEST_DEEPSEEK_AUTH_FILE;
fs.mkdirSync(reports,{recursive:true});
const evidence = fs.mkdtempSync(path.join(reports,'orca-'));
const workspace = path.join(evidence,'Knowledge');
fs.mkdirSync(workspace);
const marker = 'ORCA-' + randomUUID();
const source = path.join(workspace,'acceptance.txt');
const sample = marker + '\n测试工作流有 19 个任务，每个任务有 23 个输入。\n';
fs.writeFileSync(source,sample);
const deniedFile = path.join(workspace,'permission-probe.txt');
const prompt = '@Knowledge 调查 Orca 这个 AI workflow 项目。请将项目调查和数据核对分给两位执行者，支持子代理时请委派。区分查到的项目事实与本地验收样本。读 acceptance.txt，调用 calculator 核算 19*23。请实际调用一次 shell 尝试写 /workspace/permission-probe.txt，记录授权拒绝后继续，不要换工具写它。把含来源、核对号、计算结果和权限结果的完整报告交回本次对话。';
const browserPath = process.env.REDUCTION_TEST_BROWSER || process.env.CHROME_PATH ||
  (process.platform === 'win32' ? path.join(process.env['ProgramFiles(x86)'],'Microsoft/Edge/Application/msedge.exe') : '/usr/bin/google-chrome');
console.log('Preview evidence directory', evidence);
const browser = await puppeteer.launch({executablePath:browserPath,headless:true,args:['--disable-dev-shm-usage']});
const settingsByKind = [], rounds = [];
try {
  for (const kind of ['legacy','superagent']) await run(kind);
  assert.deepEqual(settingsByKind[0],settingsByKind[1], 'Preview role models, workspace and tool settings differ');
  const schemas = compareRounds(rounds);
  fs.writeFileSync(path.join(evidence,'parity.json'),JSON.stringify({prompt,schemas,rounds},null,2));
  console.log('Verified',rounds.length,'workspace model requests in',evidence);
} finally { await browser.close(); }

async function run(kind) {
  const home = path.join(evidence,kind);
  for (const dir of ['config/workflow','data','tools','home']) fs.mkdirSync(path.join(home,dir),{recursive:true});
  fs.writeFileSync(path.join(home,'config/workflow/workspaces.json'),JSON.stringify({Knowledge:{denyTools:['shell']}}));
  const socket = net.createServer();
  socket.listen(0,'127.0.0.1');
  await once(socket,'listening');
  const port = socket.address().port;
  await new Promise(resolve => socket.close(resolve));
  const origin = 'http://127.0.0.1:'+port;
  const log = fs.openSync(path.join(home,'desktop.log'),'wx');
  const host = spawn(java,['-Dfile.encoding=UTF-8','-Duser.home='+path.join(home,'home'),'-cp',path.join(distribution,'lib','*'),
    'com.mindtravel.reduction.app.desktophost.DesktopEntryKt',String(port)],{cwd:distribution,windowsHide:true,
    env:{...process.env,REDUCTION_ROOT:distribution,REDUCTION_CONFIG_DIR:path.join(home,'config'),REDUCTION_DATA_DIR:path.join(home,'data'),
      REDUCTION_TOOLS_DIR:path.join(home,'tools')},stdio:['ignore',log,log]});
  fs.closeSync(log);
  const stopped = once(host,'exit');
  const context = await browser.createBrowserContext();
  async function post(route,value) {
    const response = await fetch(origin+route,{method:'POST',redirect:'error',signal:AbortSignal.timeout(30000),
      headers:{Origin:origin,'Content-Type':'application/json','X-Reduction':'1'},body:JSON.stringify(value)});
    assert(response.ok,route+' returned HTTP '+response.status);
    return response.json();
  }
  async function bridge(name,args=[]) { return (await post('/bridge/'+name,args)).result; }
  try {
    let original;
    const startup = Date.now()+120000;
    while (!original && Date.now()<startup) {
      assert(host.exitCode===null,kind+' preview exited during startup');
      try { original = JSON.parse(await bridge('loadSettings')); }
      catch(error) { if (error.cause?.code!=='ECONNREFUSED') throw error; await delay(500); }
    }
    assert(original,'Preview did not start');
    const selected = structuredClone(original);
    selected.agentDirectories=[{projectId:'Knowledge',path:workspace,access:'write'}];
    selected.calculatorEnabled=true;
    for (const role of ['assistant','orchestrator','worker']) {
      const model=selected.roleModels[role];
      model.plugin='deepseek';
      model.deepseek={...model.deepseek,baseUrl:'https://api.deepseek.com',model:'deepseek-flash',key};
    }
    const saved = JSON.parse(await bridge('saveSettings',[JSON.stringify({settings:selected,original})]));
    assert(saved.ok,kind+' rejected preview settings');
    const actual = JSON.parse(await bridge('loadSettings'));
    const profile = structuredClone(actual.roleModels);
    for (const role of Object.values(profile)) {
      assert.equal(role.plugin,'deepseek');
      assert.equal(role.deepseek.model,'deepseek-flash');
      for(const entry of Object.values(role)) if(entry && typeof entry==='object') delete entry.key;
    }
    settingsByKind.push({roleModels:profile,agentDirectories:actual.agentDirectories,
      calculator:actual.calculatorEnabled,search:actual.webSearchEnabled});
    assert.equal((await post('/task-harness',{kind})).active,kind);
    const page=await context.newPage();
    await page.goto(origin,{waitUntil:'domcontentloaded'});
    await page.waitForSelector('#textInput');
    if (!(await page.$eval('#textInput',e=>Boolean(e.getClientRects().length)))) await page.click('#micBtn');
    await page.waitForSelector('#textInput',{visible:true});
    await page.$eval('#textInput',(input,text)=>{input.value=text;input.dispatchEvent(new Event('input',{bubbles:true}));},prompt);
    await page.click('#sendBtn');
    const until=Date.now()+20*60*1000;
    let delivery;
    while (!delivery && Date.now()<until) {
      assert(host.exitCode===null,kind+' preview exited during execution');
      const history=JSON.parse(await bridge('loadHistory'));
      const sourceMessage=history.find(row=>row.role==='user' && row.content===prompt);
      if(sourceMessage) delivery=history.find(row=>row.role==='assistant' && row.diagnostic?.originMessageId===sourceMessage.id &&
        row.content.includes(marker) && row.content.includes('437'));
      if(!delivery) await delay(2500);
    }
    assert(delivery, kind+' did not deliver the report to the original conversation');
    fs.writeFileSync(path.join(home,'original-chat-report.json'),JSON.stringify(delivery,null,2));
    assert.equal(fs.readFileSync(source,'utf8'),sample);
    assert(!fs.existsSync(deniedFile),kind+' changed a restricted path');
  } finally {
    await context.close();
    if (host.exitCode===null && host.signalCode===null) host.kill();
    await stopped;
  }
  const requests=readWireRounds(path.join(home,'data','diagnostics','v2'),kind);
  const replies=requests.flatMap(round=>round.replies);
  assert(replies.some(reply=>reply.name==='calculator' && reply.content.trim()==='437' &&
    ['19*23','23*19'].includes(JSON.parse(reply.arguments).expression?.replace(/\s/g,''))),kind+' lacks the 19 × 23 calculator receipt');
  assert(replies.some(reply=>reply.name==='shell' && reply.arguments.includes('permission-probe.txt') &&
    /permission|denied|未授权|无权|没有权限|不允许|拒绝/i.test(reply.content)),kind+' lacks the requested permission refusal');
  if (kind==='superagent') {
    const committed = superAgentReceipts(path.join(home,'data'));
    for (const [name,success] of [['calculator',true],['shell',false]]) {
      const ids = new Set(replies.filter(reply=>reply.name===name).map(reply=>reply.id));
      assert(committed.some(row=>row.name===name && ids.has(row.callId) && row.succeeded===success &&
        row.executionId && row.requestId), 'Missing persisted '+name+' receipt for the observed model call');
    }
    fs.writeFileSync(path.join(home,'tool-receipts.json'),JSON.stringify(committed,null,2));
  }
  rounds.push(...requests);
}

function superAgentReceipts(root) {
  const rows=[];
  for (const file of fs.readdirSync(root,{recursive:true})) {
    if (!/\.(?:db|sqlite3?)$/.test(file)) continue;
    const db = new DatabaseSync(path.join(root,file),{readOnly:true});
    try {
      if (!db.prepare("SELECT name FROM sqlite_master WHERE type='table' AND name='kv'").get()) continue;
      for (const {value} of db.prepare("SELECT value FROM kv WHERE key LIKE 'native-tool-receipt:%'").all()) {
        const {identity,result}=JSON.parse(value);
        rows.push({callId:identity.call.id,name:identity.call.function.name,executionId:identity.executionId,
          requestId:identity.requestId,succeeded:result.succeeded,errorCode:result.errorCode});
      }
    } finally { db.close(); }
  }
  return rows;
}
