import {repositoryRoot} from '../../support/repository.cjs';
import { fixtureCards } from '../../support/card-write-fixture.cjs';
import settingsFixture from '../../support/desktop/settings-fixture.cjs';
import agentLedgerFixture from '../../support/desktop/agent-ledger-fixture.cjs';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { spawn } from 'node:child_process';
import { once } from 'node:events';
import fs from 'node:fs/promises';
import http from 'node:http';
import net from 'node:net';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { setTimeout as delay } from 'node:timers/promises';

// Run with native Node and Java on each desktop OS after :platform:windows:installDist.
const root = repositoryRoot(import.meta.url);
const promptManifest = JSON.parse(await fs.readFile(path.join(root, 'plugin/skill/prompt-pack.json'), 'utf8'));
const promptFile = name => fs.readFile(path.join(root, promptManifest.workflowPrompts.find(entry => entry.name === name).source), 'utf8').then(text => text.trim());
const home = await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-assistant-'));
const data = path.join(home, '.local/share/reduction');
await fs.mkdir(data, { recursive: true });
agentLedgerFixture.seedAgentLedger(path.join(data, 'harness.sqlite3'), {
  schemaVersion: 1, last: 42, runs: [{ number: 42, id: 'voice-review', folder: '/fixture',
    folderName: 'fixture', task: '检查导航图', criteria: ['保存导航图'], outcome: '待验收',
    phase: 'archived', endedAt: 1, deliveryRevision: 2, needsUserCheck: true, resumeOnUserRequest: true }]
});
const requests = [];
let firstReportAt;
let deliveryPass = 0;
const twoCards = '分别写 Mika 和 DeepSeek SuperAgent 两张卡';
const changingCard = '交付一张用于验证汇总期间变更的卡片';
const changingTitle = '汇总版本检查样本';
const model = http.createServer(async (request, response) => {
  const parts = [];
  for await (const part of request) parts.push(part);
  if (!request.url.endsWith('/chat/completions')) {
    response.writeHead(404).end();
    return;
  }
  const body = JSON.parse(Buffer.concat(parts));
  requests.push(body);
  const names = (body.tools ?? []).map(t => t.function.name);
  const call = (name, args) => ({tool_calls:[{index:0,id:'smoke-call',type:'function',function:{name,arguments:JSON.stringify(args)}}]});
  let delta = {content:'voice-chat-ok'};
  const userInput = body.messages.findLast(m => m.role === 'user')?.content;
  const payload = typeof userInput === 'string' && userInput.startsWith('{') ? JSON.parse(userInput) : {};
  const directChief = body.model === 'chief-smoke' && names.includes('read');
  if (directChief && body.messages.some(m => typeof m.content === 'string' && m.content.includes('"goal":"图表页核读"'))) {
    const completed = body.messages.filter(m=>m.role==='tool');
    if (!completed.length) delta = call('read',{card:'图表页测试卡',page:process.env.REDUCTION_TEST_PDF ? 2 : 1});
    else if (completed.length === 1) {
      const picture = body.messages.flatMap(m=>Array.isArray(m.content)?m.content:[]).find(p=>p.type==='image_url');
      assert(picture?.image_url.url.startsWith('data:image/'), `Staff must receive the rendered page: ${completed[0].content.slice(0, 500)}`);
      const metadata = JSON.parse(completed[0].content);
      assert(metadata.width > 0 && metadata.height > 0 && metadata.sha256.length === 64);
      delta=call('card',{card:'图表页测试卡',do:{comment:'核对坐标轴与图例',page:metadata.page,quote:'Figure'}});
    } else if (completed.length === 2) delta = call('card',{card:'图表页测试卡',do:{quote:'阅读提示',comment:'保存原始观察'}});
    else if (completed.length === 3) delta = call('card',{card:'图表页测试卡'});
    else {
      assert(completed.at(-1).content.includes('保存原始观察') && completed.at(-1).content.includes('核对坐标轴与图例'));
      delta={content:'已验证整页图片并回读两条批注。'};
    }
  } else if (directChief && payload.goal === twoCards && names.includes('card')) {
    const outputs = body.messages.filter(m=>m.role==='tool');
    assert(!body.tools.some(t=>'summary' in t.function.parameters.properties));
    const slot = body.tools.find(t=>t.function.name==='card').function.parameters.properties.deliverable;
    if (payload.deliverables.length > 1) assert.deepEqual(slot?.enum, payload.deliverables.map(item=>item.id));
    else assert.equal(slot, undefined);
    if (!outputs.length && deliveryPass === 1) {
      const mika = payload.deliverables.find(item=>item.subject==='Mika');
      assert(mika?.id);
      delta = call('card',{card:'Mika',deliverable:mika.id,do:{create:'来自 wangzan101/Mika 的测试卡'}});
    }
    else if (!outputs.length && deliveryPass === 2) {
      assert.deepEqual(payload.deliverables.map(d=>d.subject),['SuperAgent']);
      assert.equal(payload.alreadyDelivered[0].subject,'Mika');
      delta = call('card',{card:'SuperAgent',do:{create:'来自 deepseek-ai/dsh-superagent-prototype 的测试卡'}});
    } else delta={content:'已完成两张卡。'};
  } else if (directChief && payload.goal === changingCard && names.includes('card')) {
    delta = body.messages.some(m => m.role === 'tool')
      ? {content:'卡片已经交付。'}
      : call('card',{card:changingTitle,do:{create:'提交时已核验的内容'}});
  } else if (directChief && payload.goal === '预览迁移样例' && names.includes('organize_cards')) {
    const outputs = body.messages.filter(m => m.role === 'tool');
    if (!outputs.length) delta = call('read_selected_materials', {index:0, summary:'读取选中快照'});
    else if (outputs.length === 1) {
      assert(outputs[0].content.includes('迁移样例标题'));
      delta = call('organize_cards', {summary:'创建整理预览'});
    } else assert.equal(JSON.parse(outputs[1].content).previewCount, 1);
  } else if (body.model === 'staff-smoke' && payload.goal === '预览迁移样例' && payload.cards) {
    delta = {content:JSON.stringify({cards:[{card:0,changes:[{block:0,style:'h2',reason:'标题'}]}]})};
  } else if (names.includes('send_request') && body.messages.at(-1).content === '请 demo 核对示例') {
    delta = call('send_request', {chief:'demo',message:'核对示例'});
  } else if (process.argv.includes('--workspace') && directChief && payload.goal === '核对示例') {
    const result = body.messages.at(-1);
    if (result.role !== 'tool') delta=call('read',{ref:payload.workspaceOverview.ref});
    else assert(JSON.parse(JSON.parse(result.content).text).some(row=>row.kind==='chief' && row.title.includes('核对示例')));
  } else if (process.argv.includes('--online') && directChief && body.messages.at(-1).role !== 'tool') {
    delta = call('github_repository', {repo:'wangzan101/Mika',summary:'核实 Mika 的 README'});
  } else if (payload.goal === '拆分核对' && names.includes('read')) {
    assert.equal(body.model,'staff-smoke');
    assert.equal(payload.role,'staff');
    if (payload.assignment === '复核结论') assert.equal(payload.upstream.n1,'来源已核对');
    delta = {content:payload.assignment === '核对来源' ? '来源已核对' : '结论已复核'};
  } else if (names.includes('submit_plan')) {
    assert(!('id' in body.tools.find(t=>t.function.name==='submit_plan').function.parameters.properties.nodes.items.properties.deliverables.items.properties));
    const deliverables = payload.goal === twoCards ?
      [{kind:'card',subject:'Mika'},{kind:'card',subject:'SuperAgent'}] :
      [{kind:payload.goal===changingCard?'card':payload.goal==='预览迁移样例'?'preview':'text',
        subject:payload.goal===changingCard?changingTitle:payload.goal}];
    const nodes = payload.goal === '拆分核对' ? [
      {title:'核对来源',task:'核对来源',deliverables:[{kind:'text',subject:'来源'}]},
      {title:'复核结论',task:'复核结论',deps:[1],deliverables:[{kind:'text',subject:'结论'}]}
    ] : [{title:'核对',task:'核对示例',deliverables}];
    delta = call('submit_plan', {nodes});
  } else if (names.includes('submit_report')) {
    if (!firstReportAt) {
      firstReportAt = Date.now();
      response.writeHead(429).end();
      return;
    }
    assert(Date.now() - firstReportAt >= 14500);
    if (payload.goal === changingCard) {
      assert.equal(payload.deliveryProgress.fulfilled.length,1);
      assert.equal(await fixtureCards(bridge).put(changingTitle, '', '用户在汇总期间保存的新版'),true);
    }
    const report = {report:'示例核对完成。'};
    if (payload.goal === twoCards && payload.deliveryProgress?.fulfilled.length === 1) {
      report.question = 'SuperAgent 卡片还缺材料，请补充希望保留的内容？';
    }
    delta = call('submit_report', report);
  }
  response.writeHead(200, { 'Content-Type': 'text/event-stream' });
  for (const choice of [{ delta, finish_reason: null }, { delta: {}, finish_reason: delta.tool_calls ? 'tool_calls' : 'stop' }]) {
    response.write('data: ' + JSON.stringify({ choices: [choice] }) + '\n\n');
  }
  response.end('data: [DONE]\n\n');
});
model.listen(0, '127.0.0.1');
await once(model, 'listening');
const socket = net.createServer().listen(0, '127.0.0.1');
await once(socket, 'listening');
const port = socket.address().port;
await new Promise(resolve => socket.close(resolve));
const config = path.join(home, 'config');
await fs.mkdir(config);
const personal = process.argv.includes('--personal');
if (personal) {
  const workflow = path.join(config, 'workflow');
  await fs.mkdir(workflow);
  await fs.writeFile(path.join(workflow, 'workspaces.json'), JSON.stringify({demo:{profile:'personal',card:['read','deliver','export','edit'],usePersonalCards:true}}));
}
const settings = JSON.parse(await fs.readFile(path.join(root, 'dev/release/config/settings.json'), 'utf8'));
settings.autoSpeak = false;
settings.apiKey = 'fixture-only';
settings.webSearchEnabled = true;
settings.calculatorEnabled = true;
settings.roleModels.assistant.plugin = 'dsh';
settings.roleModels.assistant.dsh = {baseUrl:'http://127.0.0.1:' + model.address().port, model:'assistant-smoke', key:'local-smoke'};
const java = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', process.platform === 'win32' ? 'java.exe' : 'java') : 'java';
let app, exited, logs='';
function startApp() {
app = spawn(java, ['-Dfile.encoding=UTF-8', '-Duser.home=' + home, '-cp', path.join(process.env.REDUCTION_TEST_LIBRARY || path.join(root,'platform/windows/build/install/reduction/lib'),'*'),
  'com.mindtravel.reduction.app.desktop.DesktopEntryKt', String(port)], {
  cwd: root, windowsHide: true, env: { ...process.env, REDUCTION_ROOT: root, REDUCTION_CONFIG_DIR:config, REDUCTION_DATA_DIR:data },
  stdio: ['ignore', 'pipe', 'pipe']
});
exited = once(app, 'exit');
app.stdout.on('data', chunk => { logs += chunk; });
app.stderr.on('data', chunk => { logs += chunk; });
}
startApp();
const bridge = async (method, args) => {
  const response = await fetch('http://127.0.0.1:' + port + '/bridge/' + method,
    { method: 'POST', headers: { 'X-Reduction': '1', Origin: 'http://127.0.0.1:' + port }, body: JSON.stringify(args) });
  assert.equal(response.status, 200);
  return (await response.json()).result;
};
try {
  const until = Date.now() + 60000;
  while (true) {
    if (app.exitCode !== null || Date.now() >= until) throw new Error(logs);
    if ((await fetch('http://127.0.0.1:' + port + '/pet').catch(() => null))?.ok) break;
    await delay(100);
  }
  assert.equal(await settingsFixture.saveSettings(bridge,settings),true);
  assert.equal(await bridge('submitVoice', ['voice-smoke', '请查操作说明', '[]']), true);
  let history;
  do {
    await delay(150);
    history = JSON.parse(await bridge('loadHistory', []));
  } while (history.at(-1)?.role !== 'assistant' && Date.now() < until);
  assert.equal(history.at(-1)?.content, 'voice-chat-ok', logs);
  assert.equal(requests.length, 1);
  assert.deepEqual(requests[0].tools ?? [], []);
  assert(requests[0].messages[0].content.endsWith(await promptFile('chat')), 'ordinary chat prompt');
  assert(!JSON.stringify(requests[0].messages).includes('宿主验收回执'));
  const ledger = agentLedgerFixture.readAgentLedger(path.join(data,'harness.sqlite3'));
  const reviewed = ledger.runs.find(run => run.number === 42);
  assert.equal(reviewed.needsUserCheck, true);
  console.log(process.platform + ': ordinary voice chat cannot approve a pending ticket');
  const project = path.join(home, 'project');
  await fs.mkdir(project);
  settings.opencodeEnabled = true;
  for (const role of ['chief','staff']) {
    settings.roleModels[role].plugin = 'dsh';
    settings.roleModels[role].dsh = {...settings.roleModels.assistant.dsh, model:role+'-smoke'};
  }
  settings.agentDirectories = [{projectId: 'demo', path: project, writable: false}];
  assert.equal(await settingsFixture.saveSettings(bridge,settings), true);
  assert.equal(await bridge('submitVoice', ['chief-smoke', '我有哪些可用操作？', '[]']), true);
  const deadline = Date.now() + 30000;
  while (requests.length < 2 && Date.now() < deadline) await delay(100);
  const next = requests[1];
  assert.deepEqual(Object.fromEntries(next.tools.map(({function: f}) => [f.name, Object.keys(f.parameters.properties).sort()])), {
    send_request: ['chief', 'message'], read_result: ['reply_ref'], read_card: ['card_ref']
  });
  assert(next.messages[0].content.endsWith(await promptFile('assistant-dialogue')), 'delegating Assistant prompt');
  assert(!next.messages[0].content.includes('delegate_task'));
  console.log(process.platform + ': assistant sends the short prompt and three public functions');
  assert.equal(await bridge('submitVoice', ['chief-result-smoke', '请 demo 核对示例', '[]']), true);
  const end = Date.now() + 60000;
  do {
    await delay(150);
    history = JSON.parse(await bridge('loadHistory', []));
  } while (!history.some(row => row.id?.startsWith('chief-result-') && row.role === 'assistant') && Date.now() < end);
  const stages = requests.filter(r => r.model === 'chief-smoke' && r.tool_choice === 'required');
  assert.deepEqual(stages.map(r => r.tools?.[0]?.function.name), ['submit_plan','submit_report','submit_report'], logs);
  assert(!requests.some(r => r.model === 'staff-smoke'), 'single-node task delegated to Staff');
  const chiefWork = requests.filter(r => r.model === 'chief-smoke' && r.tools.some(t => t.function.name === 'read'));
  if (process.argv.includes('--online')) {
    assert.equal(chiefWork.length, 2);
    assert(chiefWork[1].messages.at(-1).content.includes('https://github.com/wangzan101/Mika#readme'));
    assert(chiefWork[1].messages.at(-1).content.includes('# Mika'));
  } else assert.equal(chiefWork.length, process.argv.includes('--workspace') ? 2 : 1);
  const work = await promptFile('work'), cardInstructions = await promptFile('personal-card');
  for (const request of chiefWork) {
    assert.equal(request.messages[0].content, work);
    const card = request.tools.find(t => t.function.name === 'card');
    if (personal) assert(card.function.description.includes(cardInstructions));
    else assert.equal(card, undefined);
  }
  const expected = ['read','shell','web_search','github_repository','calculator','arxiv_pdf','alphaxiv_discover', ...(personal ? ['card','read_selected_materials','organize_cards'] : [])];
  assert.deepEqual(chiefWork[0].tools.map(t => t.function.name).sort(), expected.sort());
  assert.deepEqual(JSON.parse(stages[0].messages.at(-1).content).workspaceTools.sort(), expected);
  console.log('verified capabilities', expected);
  for (const stage of stages) {
    const stageName = stage.tools[0].function.name === 'submit_plan' ? 'plan' : 'report';
    assert.equal(stage.messages[0].content, await promptFile(stageName), stageName);
    assert.equal(stage.tool_choice, 'required');
    assert(!stage.messages[0].content.includes('JSON'));
    assert(!JSON.parse(stage.messages.at(-1).content).readProtocol);
  }
  assert(history.some(row => row.id?.startsWith('chief-result-') && row.role === 'assistant'), logs);
  console.log(process.platform + ': Chief submitted the plan and report and delivery reached the conversation');
  if (personal) {
    const cardName = '迁移样例';
    const original = '<!doctype html><html><body><p>迁移样例标题</p></body></html>';
    assert.equal(await fixtureCards(bridge).put(cardName, '', original), true);
    const cardId = JSON.parse(await bridge('listCards', [])).find(card => card.name === cardName)?.id;
    assert(cardId, 'Saved fixture card must have a stable ID');
    const before = await bridge('readCard', [cardId]);
    async function post(route, data) {
      const auth = (await fs.readFile(path.join(config, 'assistant-'+port+'.header'), 'utf8')).trim().slice('Authorization: '.length);
      const base = 'http://127.0.0.1:'+port;
      const r = await fetch(base+route, {method:'POST', headers:{'X-Reduction':'1',Origin:base,Authorization:auth}, body:JSON.stringify(data)});
      const text = await r.text();
      assert(r.ok, text);
      return JSON.parse(text);
    }
    const split = await post('/assistant/submit',{project:'demo',goal:'拆分核对',files:[],request:crypto.randomUUID()});
    const splitResult = await verifyDelivery({project:'demo',id:split.id},'done',2,2);
    assert.deepEqual(splitResult.nodes.map(n=>[n.id,n.actor,n.model]), [
      ['n1','staff','staff-smoke'], ['n2','staff','staff-smoke']
    ]);
    const {id} = await post('/assistant/submit',{project:'demo',goal:'预览迁移样例',files:[],
      request:crypto.randomUUID(),materials:[{kind:'card',key:cardId}]});
    const ref = {project:'demo',id};
    let detail;
    const deadline = Date.now()+30000;
    do {
      await delay(100);
      detail = await post('/chief/detail',ref);
    } while (!['paused','done'].includes(detail.status) && Date.now()<deadline);
    assert.equal(detail.status,'done',detail.error);
    assert.equal(detail.proposals.length,1);
    assert.equal(await bridge('readCard',[cardId]),before);
    const approve = {...ref,batch:detail.proposalBatch,card:0,revision:detail.proposals[0].revision};
    await post('/chief/approve-organization',approve);
    const changed = await bridge('readCard',[cardId]);
    assert.match(changed,/<h2[^>]*>迁移样例标题<\/h2>/);
    await post('/chief/approve-organization',approve);
    assert.equal(await bridge('readCard',[cardId]),changed);
    console.log('Staff read the selected snapshot, returned a preview and applied it once on confirmation');
    const pdf = await fs.readFile(process.env.REDUCTION_TEST_PDF || path.join(root,'docs/plugin/prompt/versions/verify/samples/source-copy-pdf.pdf'));
    const media = await bridge('stageCardAttachment',['review.pdf','application/pdf',pdf.toString('base64')]);
    assert.match(media,/^[0-9a-f]{32}$/);
    const pdfName = '图表页测试卡';
    const pdfSource = '<html><body><p>阅读提示</p><section data-pdf-group="qa"><p data-pdf-version><a data-attachment="media:'+media+'">原文</a></p></section></body></html>';
    assert(await fixtureCards(bridge).put(pdfName, '', pdfSource));
    const review = await post('/assistant/submit',{project:'demo',goal:'图表页核读',files:[],request:crypto.randomUUID()});
    const pdfReview=await verifyDelivery({project:'demo',id:review.id},'done',1,1);
    assert(pdfReview.toolCalls.every(c=>c.actor==='chief' && c.operationId));
    assert(pdfReview.toolCalls.some(c=>c.tool==='read' && c.status==='ok'));
    const annotated=await bridge('readCard',[pdfName]);
    assert(annotated.includes('data-pdf-note') && annotated.includes('data-card-comment'));
    console.log('Verified a PDF image in the next model request and persisted page and paragraph comments');
    const job = await post('/assistant/submit',{project:'demo',goal:twoCards,files:[],request:crypto.randomUUID()});
    const task = {project:'demo',id:job.id};
    async function verifyDelivery(ref, status, count, total = 2) {
      const deadline = Date.now()+30000;
      let t;
      do { await delay(100); t=await post('/chief/detail',ref); }
      while(!['paused','done'].includes(t.status) && Date.now()<deadline);
      assert.equal(t.status,status,JSON.stringify(t));
      assert.equal(t.deliveryProgress.fulfilled.length,count);
      assert.equal(t.deliveryProgress.missing.length,total-count);
      return t;
    }
    await verifyDelivery(task,'paused',0);
    deliveryPass=1;
    await post('/assistant/resume',task);
    const half=await verifyDelivery(task,'paused',1);
    assert.equal(half.cardDeliveries[0].title,'Mika');
    assert(half.summary.includes('1/2') && half.summary.includes('SuperAgent'));
    assert(half.userQuestion.includes('SuperAgent') && half.userQuestion.endsWith('？'));
    assert(!half.summary.includes('这项工作暂时暂停'));
    assert((await bridge('readCard',['Mika'])).includes('wangzan101/Mika'));
    async function remainingQuestion() {
      const question = (await post('/chief/questions',{})).find(row=>row.order===job.id);
      assert(question, 'The partial delivery should ask what to do about the missing card');
      assert.equal(question.kind,'input');
      assert.equal(question.text,half.userQuestion);
      assert(!question.text.includes(job.id));
      return question;
    }
    const pending = await remainingQuestion();
    assert.equal(await fixtureCards(bridge).put('Mika', '', '用户补充的独立编辑'),true);
    app.kill(); await exited; startApp();
    const ready = Date.now()+30000;
    while(!(await fetch('http://127.0.0.1:'+port+'/pet').catch(()=>null))?.ok) {
      assert(Date.now()<ready,logs); await delay(100);
    }
    await verifyDelivery(task,'paused',1);
    assert.equal((await remainingQuestion()).version,pending.version);
    deliveryPass=2;
    await post('/assistant/resume',task);
    const done=await verifyDelivery(task,'done',2);
    assert((await bridge('readCard',['Mika'])).includes('用户补充的独立编辑'));
    assert((await bridge('readCard',['SuperAgent'])).includes('deepseek-ai/dsh-superagent-prototype'));
    assert.equal(done.toolCalls.filter(c=>c.tool==='card' && c.status==='ok').length,2);
    assert(!JSON.stringify(done.toolCalls).includes('测试卡'));
    assert(!(await post('/chief/questions',{})).some(row=>row.order===job.id));
    console.log('Verified 0/2, 1/2, restart, resume missing item, and 2/2 with distinct readable cards');
    const changedWhileReporting=await post('/assistant/submit',{
      project:'demo',goal:changingCard,files:[],request:crypto.randomUUID()
    });
    const changedTask={project:'demo',id:changedWhileReporting.id};
    const completed=await verifyDelivery(changedTask,'done',1,1);
    const delivered = completed.cardDeliveries.find(card => card.title === changingTitle);
    assert(delivered?.id);
    const revision=completed.deliveryProgress.fulfilled[0].receipt.revision;
    assert((await bridge('readCard',[delivered.id])).includes('用户在汇总期间保存的新版'));
    assert.equal(await fixtureCards(bridge).remove(delivered.id),true);
    assert.equal((await post('/chief/detail',changedTask)).status,'done');
    const snapshot=await post('/assistant/report',{
      project:changedTask.project,ticket:changedTask.id,deliveryCard:delivered.id,revision,cardPage:0
    });
    assert(snapshot.document.includes('提交时已核验的内容'));
    assert.equal(createHash('sha256').update(snapshot.document).digest('hex'),revision);
    console.log('Ticket completion and its saved delivery survived edits and deletion in the live card library');
  }
} finally {
  app.kill();
  await exited;
  model.closeAllConnections();
  await new Promise(resolve => model.close(resolve));
  await fs.rm(home, { recursive: true, force: true, maxRetries: 6, retryDelay: 150 });
}
