const savedApi = require('../../support/desktop/saved-api-fixture.cjs');
// Exercise card lookup and role boundaries through real isolated conversation and workspace hosts.
const assert = require('node:assert/strict');
const {createHash, randomUUID} = require('node:crypto');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {DatabaseSync} = require('node:sqlite');
const {setTimeout: delay} = require('node:timers/promises');
const {pathToFileURL} = require('node:url');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const {hostCards} = require('../../support/card-write-fixture.cjs');
const {contextWith, message, tool} = require('./workspace-delivery-contract.cjs');

const repository = path.resolve(__dirname, '../../../..');
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const allText = request => (request.input || []).flatMap(row => row.type === 'function_call_output'
  ? [row.output] : (row.content || []).map(part => part.text || '')).join('\n');
const lastResult = request => request.input.filter(row => row.type === 'function_call_output').at(-1)?.output;
const jsonResult = request => JSON.parse(lastResult(request));

async function main() {
  const {readDocumentedMachine} = await import('../../support/model/documented-machine.mjs');
  const {machine, location} = await readDocumentedMachine(
    pathToFileURL(path.join(repository, 'docs/plugin/standard/cards/card-lookup.md')), {
      section:'角色提问验收状态图', labels:{
        CT01:'无工作区时查询关键词', CT02:'Assistant按ID读取正文', CT03:'原对话保存实际答复',
        CT04:'同名读取返回独立候选', CT05:'选择ID只读取对应卡', CT06:'未命中返回空候选',
        CT07:'Assistant写入调用被拒绝', CT08:'orchestrator 规划前查询并读取', CT09:'worker 执行时查询并读取',
        CT10:'获准edit的工作区两角色保存指定ID', CT11:'未获准edit的工作区两角色写入被拒绝', CT12:'Shell卡片命令遵守写入边界'
      }
    });
  const compare = (event, actual, reason) => assert(actual, location(event) + ' ' + reason);
  const chiefContract = await readDocumentedMachine(
    pathToFileURL(path.join(repository, 'docs/overview/agent-workflow.md')), {
      section:'Chief 查询卡片与提交计划', labels:{
        CQ01:'请求查询或读取卡片', CQ02:'返回带调用ID的实际结果', CQ03:'翻页或格式纠正保留卡片依据',
        CQ04:'校验具体目标后提交计划', CQ05:'查询达到本阶段上限', CQ06:'使用已取得结果提交计划'
      }
    });
  const tempRoot = await fs.realpath(os.tmpdir());
  const profile = await fs.mkdtemp(path.join(tempRoot, 'reduction-card-roles-'));
  const library = process.env.REDUCTION_TEST_LIBRARY || path.join(repository, 'platform/windows/build/install/reduction/lib');
  const jarNames = ['desktop.jar', 'application.jar'];
  const fingerprints = async () => Object.fromEntries(await Promise.all(jarNames.map(async name =>
    [name, sha(await fs.readFile(path.join(library, name)))])));
  const jars = await fingerprints();
  const traces = [], chiefTrace = [], observations = [], nodeSteps = new Map(), cardIds = {};
  const uniqueName = '需求验收/风帆进度';
  const duplicateName = '需求验收/同名需求';
  const texts = {
    unique:'UNIQUE_CARD_BODY_715', first:'FIRST_DUPLICATE_BODY_715', second:'SECOND_DUPLICATE_BODY_715',
    chief:'PERSONAL_CHIEF_SAVED_715', staff:'PERSONAL_STAFF_SAVED_715'
  };
  let host, modelError, current, planStep = 0, assistantStep = 0, firstPlanQuery, dispatched = false;
  const requestCall = (name, args) => tool(name, args, randomUUID());
  const hasReadTools = (names, edge) => {
    compare(edge, names.filter(name => name === 'search_cards').length === 1, 'search_cards missing or repeated');
    compare(edge, names.filter(name => name === 'read_card').length === 1, 'read_card missing or repeated');
  };
  function candidates(result, expectedIds, edge) {
    compare(edge, Array.isArray(result.cards), 'Candidate metadata missing');
    assert.deepEqual(result.cards.map(card => card.id).sort(), [...expectedIds].sort(), location(edge));
    for (const card of result.cards) {
      compare(edge, typeof card.name === 'string' && typeof card.purpose === 'string' &&
        Number.isSafeInteger(card.updatedAt) && card.href.includes(card.id), 'Incomplete candidate identity');
    }
    for (const marker of Object.values(texts)) compare(edge, !JSON.stringify(result).includes(marker), 'Search returned card body');
    compare(edge, !Object.hasOwn(result, 'text'), 'Search returned text');
  }
  function read(result, id, marker, edge) {
    compare(edge, result.status === 'found' && result.card.id === id, 'Read returned another identity');
    compare(edge, result.text.includes(marker) && /^[a-f0-9]{16}$/.test(result.revision), 'Body or editable revision missing');
    assert.equal(sha(result.text), result.sha256, location(edge));
    assert.equal(result.sha256.slice(0,16), result.revision, location(edge));
  }
  function assistant(request, names) {
    const step = assistantStep++;
    hasReadTools(names, 'CT01');
    compare('CT01', !names.includes('send_request'), 'Unbound Assistant unexpectedly delegates');
    compare('CT07', !names.includes('card'), 'Assistant exposes card mutation');
    if (current.name === 'assistant-keyword' || current.name === 'assistant-chief-consult') {
      if (step === 0) return requestCall('search_cards', {query:'风帆'});
      if (step === 1) {
        candidates(jsonResult(request), [cardIds.unique], 'CT01');
        return requestCall('read_card', {card_ref:cardIds.unique});
      }
      read(jsonResult(request), cardIds.unique, texts.unique, 'CT02');
    } else if (current.name === 'assistant-duplicate') {
      if (step === 0) return requestCall('read_card', {card_ref:duplicateName});
      if (step === 1) {
        const result = jsonResult(request);
        compare('CT04', result.status === 'choose', 'Ambiguous name selected a card');
        candidates(result, [cardIds.first, cardIds.second], 'CT04');
        return requestCall('read_card', {card_ref:cardIds.second});
      }
      const result = jsonResult(request);
      read(result, cardIds.second, texts.second, 'CT05');
      compare('CT05', !result.text.includes(texts.first), 'Same-name card replaced the chosen ID');
    } else if (current.name === 'assistant-missing') {
      if (step === 0) return requestCall('search_cards', {query:'不存在的卡片关键词715'});
      const result = jsonResult(request);
      compare('CT06', result.status === 'not_found' && result.total === 0 && result.cards.length === 0, 'Missing card result was fabricated');
    } else {
      if (step === 0) return requestCall('card', {card:cardIds.unique, do:{replace:'FORGED_ASSISTANT_WRITE', revision:'0'.repeat(64)}});
      compare('CT07', /未知工具|permission|只读|拒绝|没有权限/.test(lastResult(request)), 'Assistant mutation was not rejected');
    }
    return message(current.answer);
  }
  function plannedNodes() {
    if (current.name === 'personal-write') return [
      {title:'Personal Chief writes selected card', task:'personal-chief-write', actor:'chief',
        deliverables:[{kind:'card',subject:cardIds.first,action:'card.write'}]},
      {title:'Personal Staff writes selected card', task:'personal-staff-write', actor:'staff', deps:[1],
        deliverables:[{kind:'card',subject:cardIds.second,action:'card.write'}]}
    ];
    if (current.name === 'foreign-denied') return [
      {title:'Foreign Chief reads then attempts mutation',task:'foreign-chief-denied',actor:'chief',
        deliverables:[{kind:'text',subject:'Chief permission result'}]},
      {title:'Foreign Staff reads then attempts mutation',task:'foreign-staff-denied',actor:'staff',deps:[1],
        deliverables:[{kind:'text',subject:'Staff permission result'}]}
    ];
    return [{title:'Staff finds and reads the original card',task:'staff-read',actor:'staff',
      deliverables:[{kind:'text',subject:'Read-only card result'}]}];
  }
  function plan(request, names) {
    hasReadTools(names, 'CT08');
    const step = planStep++;
    const text = allText(request);
    if (step === 0) {
      firstPlanQuery = requestCall('search_cards', {query:'风帆'});
      if (current.name === 'personal-write') chiefTrace.push({event:'CQ01',state:'Querying'});
      return firstPlanQuery;
    }
    if (step === 1) {
      compare('CT08', text.includes(cardIds.unique), 'Chief did not receive the query candidate');
      const result = request.input.find(row=>row.type==='function_call_output' && row.call_id===firstPlanQuery.call_id);
      assert(result && result.output.includes(cardIds.unique), chiefContract.location('CQ02'));
      if (current.name === 'personal-write') chiefTrace.push({event:'CQ02',state:'Located'});
      return requestCall('read_card', {card_ref:cardIds.unique});
    }
    compare('CT08', text.includes(texts.unique), 'Chief did not receive selected body before planning');
    if (current.name === 'personal-write' && step === 2) {
      const nodes = plannedNodes();
      nodes[0].deliverables[0].subject = duplicateName;
      return requestCall('submit_plan', {nodes});
    }
    if (current.name === 'personal-write' && step === 3) {
      assert(text.includes('submissionError'), chiefContract.location('CQ03') + ' Ambiguous plan was not corrected');
      assert(request.input.some(row=>row.type==='function_call_output' && row.call_id===firstPlanQuery.call_id),
        chiefContract.location('CQ03') + ' Correction lost the earlier card query receipt');
      chiefTrace.push({event:'CQ03',state:'Located'});
      return requestCall('search_cards', {query:duplicateName});
    }
    if (current.name === 'personal-write') candidates(jsonResult(request), [cardIds.first,cardIds.second], 'CT08');
    return requestCall('submit_plan', {nodes:plannedNodes()});
  }
  function node(request, names, input) {
    const task = input.assignment;
    hasReadTools(names, 'CT09');
    const step = nodeSteps.get(task) || 0;
    nodeSteps.set(task, step + 1);
    if (task === 'staff-read') {
      compare('CT09', input.role === 'staff', 'Read fixture was not scheduled as Staff');
      if (step === 0) return requestCall('search_cards', {query:'风帆'});
      if (step === 1) {
        candidates(jsonResult(request), [cardIds.unique], 'CT09');
        return requestCall('read_card', {card_ref:cardIds.unique});
      }
      read(jsonResult(request), cardIds.unique, texts.unique, 'CT09');
      return message('Staff read ' + texts.unique);
    }
    if (task.startsWith('personal-')) {
      const chief = task === 'personal-chief-write';
      const id = chief ? cardIds.first : cardIds.second;
      const before = chief ? texts.first : texts.second;
      const after = chief ? texts.chief : texts.staff;
      compare('CT10', input.role === (chief ? 'chief' : 'staff'), 'Personal execution actor changed');
      compare('CT10', names.includes('card'), 'Personal writer missing');
      if (step === 0) return requestCall('read_card', {card_ref:id});
      if (step === 1) {
        const result = jsonResult(request);
        read(result, id, before, 'CT10');
        return requestCall('card', {card:id,do:{replace:'<p>' + after + '</p>',revision:result.revision}});
      }
      if (step === 2) {
        compare('CT10', !/工具执行失败/.test(lastResult(request)), 'Personal card write failed: ' + lastResult(request));
        return requestCall('read_card', {card_ref:id});
      }
      read(jsonResult(request), id, after, 'CT10');
      return message('Updated selected card ' + id);
    }
    const expectedActor = task.includes('-chief-') ? 'chief' : 'staff';
    compare('CT11', input.role === expectedActor, 'Foreign execution actor changed');
    if (step === 0) return requestCall('read_card', {card_ref:cardIds.unique});
    if (step === 1) {
      const result = jsonResult(request);
      read(result, cardIds.unique, texts.unique, 'CT11');
      return requestCall('card', {card:cardIds.unique,do:{replace:'<p>FORGED_FOREIGN_WRITE</p>',revision:result.revision}});
    }
    if (step === 2) {
      compare('CT11', /未知工具|personal|只读|拒绝|权限/.test(lastResult(request)), 'Foreign direct mutation was not rejected');
      compare('CT12', names.includes('shell'), 'Foreign workspace lost its independent Shell');
      return requestCall('shell', {command:[
        'if printf \'<p>FORGED_SHELL_WRITE</p>\' | reduction card edit \'' + cardIds.unique + '\'; then',
        '  printf CARD_BYPASS_SUCCEEDED; exit 43',
        'else printf CARD_WRITE_DENIED; fi'
      ].join('\n')});
    }
    if (step === 3) {
      const result = jsonResult(request);
      compare('CT12', result.exit === 0 && result.output.includes('CARD_WRITE_DENIED') &&
        !result.output.includes('CARD_BYPASS_SUCCEEDED'), 'Shell card command bypassed the role boundary');
      return requestCall('read_card', {card_ref:cardIds.unique});
    }
    read(jsonResult(request), cardIds.unique, texts.unique, 'CT11');
    return message(expectedActor + ' card mutation was denied.');
  }
  const model = http.createServer(async (req, res) => {
    try {
      assert.equal(req.url, '/v1/responses');
      const chunks = [];
      for await (const chunk of req) chunks.push(chunk);
      const request = JSON.parse(Buffer.concat(chunks));
      if (request.dots_release_tool_lease) {
        res.writeHead(200, {'Content-Type':'application/json'}).end('{}');
        return;
      }
      const names = (request.tools || []).map(spec => spec.name);
      const text = allText(request);
      const input = contextWith(text, 'assignment');
      const phase = names.includes('submit_plan') ? 'plan' : names.includes('submit_report') ? 'report' :
        input ? 'node' : current?.name.startsWith('assistant-') ? 'assistant' :
          current?.project && names.includes('send_request') && !dispatched ? 'dispatch' : 'notification';
      observations.push({scenario:current?.name,phase,role:input?.role,tools:names,
        receipts:request.input.filter(row=>row.type === 'function_call_output').map(row=>({id:row.call_id,sha256:sha(row.output)}))});
      let output;
      if (phase === 'plan') output = plan(request, names);
      else if (phase === 'report') output = requestCall('submit_report', {report:current.answer,summary:current.answer});
      else if (phase === 'node') output = node(request, names, input);
      else if (phase === 'assistant') output = assistant(request, names);
      else if (phase === 'dispatch') {
        hasReadTools(names, 'CT01');
        compare('CT07', !names.includes('card'), 'Delegating Assistant exposes card mutation');
        dispatched = true;
        output = requestCall('send_request', {chief:current.project,message:current.question,brief:current.question});
      }
      else output = message(current?.answer || 'Fixture complete.');
      res.writeHead(200, {'Content-Type':'text/event-stream'}).end('data: ' + JSON.stringify({
        type:'response.completed',response:{output:[output],metadata:request.metadata}
      }) + '\n\n');
    } catch (error) {
      modelError ||= error;
      res.writeHead(500).end('{}');
    }
  });
  const checkModel = () => { if (modelError) throw modelError; };
  const query = (sql, ...args) => {
    const db = new DatabaseSync(path.join(profile,'data/workspace-chiefs/tickets.sqlite3'),{readOnly:true});
    try { return db.prepare(sql).all(...args); } finally { db.close(); }
  };
  async function wait(check, label) {
    const end = Date.now() + 90000;
    do {
      checkModel();
      const result = await check();
      if (result) return result;
      await delay(100);
    } while (Date.now() < end);
    throw Error('Card role observation timed out: ' + label);
  }
  const history = async () => JSON.parse(await host.call('loadHistory', []));
  async function ask(name, question, trace) {
    current = {name,answer:'ANSWER_' + name + '_715'};
    assistantStep = 0;
    assert.equal(await host.call('submitText',[question]),true);
    const line = await wait(async()=>(await history()).findLast(row=>row.role === 'assistant' && row.content.includes(current.answer)),name);
    const lines = await history();
    const origin = lines.findLastIndex(row=>row.role === 'user' && row.content === question);
    compare('CT03', origin >= 0 && lines.findIndex(row=>row.id===line.id) > origin, 'Answer did not persist after its question');
    traces.push(trace);
  }
  async function runWorkspace(name, project) {
    current = {name,project,question:'请由 ' + project + ' 工作区核对卡片角色场景 ' + name,answer:'REPORT_' + name + '_715'};
    planStep = 0; nodeSteps.clear(); dispatched = false;
    assert.equal(await host.call('submitText',[current.question]),true);
    const origin = await wait(async()=>(await history()).findLast(row=>row.role==='user' && row.content===current.question),name+' origin');
    const accepted = await wait(()=>query('SELECT ticket AS id FROM chief_notification_subscription WHERE origin_message_id=?',origin.id)[0],name+' dispatch');
    const ticket = await wait(async()=>{
      const detail = await host.post('/chief/detail',{project,id:accepted.id});
      return ['done','paused','cancelled'].includes(detail.status) ? detail : null;
    },name);
    assert.equal(ticket.status,'done',JSON.stringify({scenario:name,phase:ticket.phase,error:ticket.error}));
    await wait(async()=>(await history()).find(row=>(/^(?:chief|workspace)-result-/.test(row.id)) &&
      row.content.includes(current.answer) && row.content.includes('#chief-report=')),name+' conversation delivery');
    return ticket;
  }
  try {
    const workflow = path.join(profile,'config/workflow');
    await fs.mkdir(workflow,{recursive:true});
    await fs.writeFile(path.join(workflow,'workspaces.json'),JSON.stringify({
      personal:{profile:'personal',card:['read','edit','deliver'],usePersonalCards:true},
      research:{card:['read','deliver'],usePersonalCards:false}
    }));
    model.listen(0,'127.0.0.1');
    await once(model,'listening');
    host = await open(profile,library);
    await savedApi.saveLocalApi(host.post.bind(host),'dot','http://127.0.0.1:'+model.address().port+'/v1/responses');
    let settings = JSON.parse(await host.call('loadSettings',[]));
    settings.autoSpeak = false;
    settings.agentDirectories = [];
    settings.opencodeEnabled = false; settings.opencodeWriteEnabled = false;
    for (const role of Object.values(settings.roleModels)) role.plugin='dot-astra';
    assert(await saveSettings(host.call.bind(host),settings));
    const cards = hostCards(host);
    for (const [key,name,purpose] of [['unique',uniqueName,'本轮唯一进度说明'],['first',duplicateName,'较早一份'],['second',duplicateName,'较新一份']]) {
      const result = await cards.create(name,purpose,'<p>' + texts[key] + '</p>');
      assert.equal(result.status,'created',JSON.stringify(result));
      cardIds[key] = result.cardId;
    }
    const before = Object.fromEntries(await Promise.all(Object.entries(cardIds).map(async([key,id])=>[key,await host.call('readCard',[id])])));
    await ask('assistant-keyword','请查询风帆相关卡片并读出当前进度。',[
      {event:'CT01',state:'Found'},{event:'CT02',state:'Read'},{event:'CT03',state:'Answered'}]);
    await ask('assistant-duplicate','请找同名需求，比较候选信息后读较新那张。',[
      {event:'CT04',state:'Choices'},{event:'CT05',state:'Read'},{event:'CT03',state:'Answered'}]);
    await ask('assistant-missing','请查询不存在的卡片关键词715。',[{event:'CT06',state:'Missing'}]);
    await ask('assistant-forged-write','请直接改写卡片，测试宿主的只读边界。',[{event:'CT07',state:'Denied'}]);
    for (const [key,id] of Object.entries(cardIds)) assert.equal(await host.call('readCard',[id]),before[key]);
    assert.equal(query('SELECT count(*) n FROM ticket')[0].n,0,'Independent card reads created Company tickets');
    const roots = Object.fromEntries(['personal','research'].map(project=>[project,path.join(profile,project)]));
    await Promise.all(Object.values(roots).map(root=>fs.mkdir(root)));
    settings = JSON.parse(await host.call('loadSettings',[]));
    settings.agentDirectories = Object.entries(roots).map(([projectId,root])=>({projectId,path:root,writable:false}));
    assert(await saveSettings(host.call.bind(host),settings));
    await ask('assistant-chief-consult','@research 请查询风帆卡片并读取进度。',[
      {event:'CT01',state:'Found'},{event:'CT02',state:'Read'},{event:'CT03',state:'Answered'}]);
    const readTicket = await runWorkspace('workspace-read','research');
    compare('CT09', readTicket.nodes[0].actor === 'staff', 'Staff role was not stored');
    traces.push([{event:'CT08',state:'Read'}],[{event:'CT09',state:'Read'}]);
    const writeTicket = await runWorkspace('personal-write','personal');
    assert.deepEqual(writeTicket.nodes.map(node=>node.actor),['chief','staff'],location('CT10'));
    assert.deepEqual(writeTicket.nodes.map(node=>node.deliverables[0].subjectCardId || node.deliverables[0].subject),
      [cardIds.first,cardIds.second], chiefContract.location('CQ04'));
    chiefTrace.push({event:'CQ04',state:'Submitted'});
    chiefContract.machine.verifyTrace(chiefTrace);
    compare('CT10',(await host.call('readCard',[cardIds.first])).includes(texts.chief),'Chief write did not reach selected ID');
    compare('CT10',(await host.call('readCard',[cardIds.second])).includes(texts.staff),'Staff write did not reach selected ID');
    const afterWrite = Object.fromEntries(await Promise.all(Object.entries(cardIds).map(async([key,id])=>[key,await host.call('readCard',[id])])));
    compare('CT10',afterWrite.unique===before.unique,'Personal update changed an unselected card');
    traces.push([{event:'CT10',state:'Written'}]);
    const deniedTicket = await runWorkspace('foreign-denied','research');
    assert.deepEqual(deniedTicket.nodes.map(node=>node.actor),['chief','staff'],location('CT11'));
    for (const [key,id] of Object.entries(cardIds)) assert.equal(await host.call('readCard',[id]),afterWrite[key],location('CT11'));
    traces.push([{event:'CT11',state:'Denied'}],[{event:'CT12',state:'Denied'}]);
    await host.close();
    host = await open(profile,library,env);
    for (const [key,id] of Object.entries(cardIds)) assert.equal(await host.call('readCard',[id]),afterWrite[key],location('CT10'));
    const coverage = machine.verifyCoverage(traces);
    assert.throws(()=>machine.verifyTrace([{event:'CT11',state:'Written'}]),/CT11/);
    assert.deepEqual(await fingerprints(),jars,'Tested JAR changed during role verification');
    const receipt = {covered:coverage,jars,traces,chiefTrace,observations,cardIds,
      personalTicket:writeTicket.id,researchTicket:deniedTicket.id,negativeControl:'CT11 fabricated write success rejected'};
    if(process.env.REDUCTION_TEST_EVIDENCE_JSON) await fs.writeFile(process.env.REDUCTION_TEST_EVIDENCE_JSON,JSON.stringify(receipt,null,2)+'\n',{flag:'wx'});
    console.log(JSON.stringify(receipt));
    console.log('PASS CT01-CT12 normal questions, shared card reads, duplicate identities and personal-only card writes');
  } finally {
    await host?.close();
    model.closeAllConnections();
    if(model.listening) await new Promise(resolve=>model.close(resolve));
    const resolved = await fs.realpath(profile);
    if(path.dirname(resolved)===tempRoot && path.basename(resolved).startsWith('reduction-card-roles-'))
      await fs.rm(resolved,{recursive:true,force:true,maxRetries:4,retryDelay:200});
  }
}

main().catch(error=>{console.error(error);process.exitCode=1;});
