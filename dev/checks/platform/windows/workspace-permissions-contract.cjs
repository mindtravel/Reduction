// Real Assistant -> Chief -> CARD requests, with synthetic models and disposable libraries.
// Build :platform:windows:installDist, then run: node dev/checks/platform/windows/workspace-permissions-contract.cjs
const assert = require('node:assert/strict');
const {randomUUID, createHash} = require('node:crypto');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {pathToFileURL} = require('node:url');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const submitReply = require('../../support/model/submit-reply-packet.cjs');
const {ticketRows} = require('./workspace-delivery-contract.cjs');

const repo = path.resolve(__dirname, '../../../..');
const allowed = '实验室/原单';
const forbidden = '实验室/越权新卡';
const effects = ['deliver', 'edit', 'read'];
const permissions = {
  lab:{card:effects, cardNames:[allowed], usePersonalCards:true, library:'personal'},
  personal:{card:effects, cardNames:null, usePersonalCards:true, library:'personal'},
};
const labels = {
  WP01:'派单说明保留动作与卡名范围', WP02:'规划输入带当前卡片权限',
  WP03:'校验交付动作和目标', WP04:'将越权目标反馈给规划者',
  WP05:'修正后的目标通过同一校验', WP06:'修正仍越权或授权已撤销',
};
const hash = value => createHash('sha256').update(value).digest('hex');
const call = (name, args, id) => ({tool_calls:[{index:0, id, type:'function',
  function:{name, arguments:JSON.stringify(args)}}]});

function routePermissions(schema) {
  const text = schema?.parameters?.properties?.chief?.description || '';
  const start = text.indexOf('{');
  assert(start >= 0, 'send_request.chief must contain the host workspace grants');
  return JSON.parse(text.slice(start));
}

function validateRoutes(schema, location) {
  assert.deepEqual(routePermissions(schema), permissions, location('WP01'));
}

function validatePlan(input, scenario, location) {
  assert.deepEqual(input.cardPermissions, permissions[scenario.project], location('WP02'));
}

async function main() {
  const {readDocumentedMachine} = await import('../../support/model/documented-machine.mjs');
  const {machine, location} = await readDocumentedMachine(
    pathToFileURL(path.join(repo, 'docs/plugin/harness/harness-loop-contract.md')),
    {section:'工作区权限传递', labels});
  const root = await fs.realpath(os.tmpdir());
  const profile = await fs.mkdtemp(path.join(root, 'reduction-workspace-permissions-'));
  const token = randomUUID();
  const scenarios = [
    {id:'direct', project:'personal', title:'个人/权限回归新卡', mode:'direct'},
    {id:'corrected', project:'lab', title:allowed, mode:'correct'},
    {id:'denied', project:'lab', title:forbidden, mode:'deny'},
  ].map(row => ({...row, goal:'权限传递合成用例 ' + row.id + ' ' + token,
    marker:'SYNTHETIC-PERMISSIONS-' + row.id + '-' + token, trace:[], plans:[], workRequests:0, assistantRequests:0}));
  const evidence = {fixture:'Workspace permission propagation', scenarios:[], negativeControls:[]};
  let host, server, failure;
  const observed = (scenario, event, state) => {
    scenario.trace.push({event,state});
    machine.verifyTrace(scenario.trace);
  };
  function model(body) {
    const specs = (body.tools || []).map(row => row.function);
    const names = new Set(specs.map(row => row.name));
    const userIndex = body.messages.findLastIndex(row => row.role === 'user');
    const user = body.messages[userIndex]?.content || '';
    const outputs = body.messages.slice(userIndex + 1).filter(row => row.role === 'tool');
    if (names.has('send_request')) {
      const scenario = scenarios.find(row => user === row.goal);
      // Result notifications can use the same Assistant while a fixture waits for its ticket.
      if (!scenario) return submitReply.delta('result-notification-' + randomUUID(), '已收到工作区结果。', 'Synthetic result notification received.');
      scenario.assistantRequests++;
      if (!outputs.length) {
        assert.equal(scenario.assistantRequests, 1, location('WP01') + ' Duplicate first Assistant round');
        const schema = specs.find(row => row.name === 'send_request');
        validateRoutes(schema, location);
        assert(!scenario.schema, location('WP01') + ' Duplicate dispatch');
        scenario.schema = schema;
        observed(scenario, 'WP01', 'Routed');
        return call('send_request', {chief:scenario.project, message:scenario.goal, brief:scenario.goal}, 'dispatch-' + scenario.id);
      }
      assert.equal(outputs.length, 1, location('WP01') + ' Unexpected Assistant tool replay');
      assert.equal(scenario.assistantRequests, 2, location('WP01') + ' Expected exactly one extra Assistant round after the hand-over');
      const result = JSON.parse(outputs[0].content);
      assert(result.reply_ref, location('WP01') + ' Missing real dispatch receipt');
      scenario.replyRef = result.reply_ref;
      return submitReply.delta('dispatch-reply-' + randomUUID(), '已交接，正在等待工作区结果。', 'FIXTURE-DISPATCH-' + scenario.id);
    }
    if (!names.size) return {content:'Synthetic workspace result.'};
    const input = JSON.parse(user);
    const scenario = scenarios.find(row => input.goal === row.goal);
    assert(scenario, 'Unexpected model input without this fixture goal');
    if (names.has('submit_plan')) {
      validatePlan(input, scenario, location);
      scenario.plans.push(input);
      assert(scenario.plans.length <= 2, location('WP04') + ' More than one correction');
      if (scenario.plans.length === 1) {
        assert(!input.submissionError, location('WP02'));
        observed(scenario, 'WP02', 'Planned');
      } else {
        assert.notEqual(scenario.mode, 'direct', location('WP03'));
        assert(input.submissionError?.includes(forbidden), location('WP04') + ' Rejected target missing from feedback');
        assert(input.requestedCorrection?.includes('submit_plan'), location('WP04'));
        observed(scenario, 'WP04', 'Correcting');
      }
      const subject = scenario.mode === 'deny' || scenario.mode === 'correct' && scenario.plans.length === 1
        ? forbidden : scenario.title;
      return call('submit_plan', {nodes:[{title:'Permission fixture', task:scenario.marker, deps:[],
        deliverables:[{kind:'card', subject, action:'card.write'}]}]}, 'plan-' + scenario.id + '-' + scenario.plans.length);
    }
    if (names.has('submit_report')) {
      assert.notEqual(scenario.mode, 'deny', location('WP06') + ' Rejected plan reached reporting');
      return call('submit_report', {summary:'Authorized fixture card created.', report:scenario.marker}, 'report-' + scenario.id);
    }
    assert(names.has('card'), 'Expected authorized CARD execution');
    assert.notEqual(scenario.mode, 'deny', location('WP06') + ' Rejected plan reached a worker');
    assert.equal(input.assignment, scenario.marker);
    assert.deepEqual(input.cardPermissions, permissions[scenario.project], location('WP03'));
    const declaration = specs.find(row => row.name === 'card').description;
    const declared = declaration.split('本次卡片权限：')[1]?.split('。')[0];
    assert(declared, 'CARD tool declaration lost its permission projection');
    assert.deepEqual(JSON.parse(declared), permissions[scenario.project]);
    scenario.workRequests++;
    if (!outputs.length) {
      assert.equal(scenario.workRequests, 1, 'Worker repeated the create call');
      observed(scenario, scenario.mode === 'direct' ? 'WP03' : 'WP05', 'Authorized');
      return call('card', {card:scenario.title, deliverable:'item-1',
        do:{create:'<html><body><p>' + scenario.marker + '</p></body></html>'}}, 'create-' + scenario.id);
    }
    assert.equal(outputs.length, 1, 'Unexpected additional CARD effect');
    const result = JSON.parse(outputs[0].content);
    assert.equal(result.status, 'created');
    scenario.created = result;
    return {content:'Created the authorized fixture card: ' + scenario.marker};
  }
  async function wait(check, label) {
    const until = Date.now() + 60000;
    while (Date.now() < until) {
      if (failure) throw failure;
      const result = await check();
      if (result) return result;
      await delay(100);
    }
    throw Error('Timed out ' + label + '; rerun node dev/checks/platform/windows/workspace-permissions-contract.cjs');
  }
  async function directory() {
    return JSON.parse(await host.call('listCards', []));
  }
  try {
    const workflow = path.join(profile, 'config', 'workflow');
    await fs.mkdir(workflow, {recursive:true});
    await fs.writeFile(path.join(workflow, 'workspaces.json'), JSON.stringify({
      lab:{profile:'personal', card:effects, cardNames:[allowed], usePersonalCards:true},
      personal:{profile:'personal', card:effects, usePersonalCards:true},
    }));
    const directories = await Promise.all(Object.keys(permissions).map(async projectId => {
      const folder = path.join(profile, projectId);
      await fs.mkdir(folder);
      return {projectId, path:folder, writable:false};
    }));
    server = http.createServer(async (request, response) => {
      try {
        assert.equal(request.url, '/v1/chat/completions');
        const chunks = [];
        for await (const chunk of request) chunks.push(chunk);
        const delta = model(JSON.parse(Buffer.concat(chunks).toString('utf8')));
        response.writeHead(200, {'Content-Type':'text/event-stream'}).end('data: ' + JSON.stringify({choices:[{
          index:0, delta, finish_reason:delta.tool_calls ? 'tool_calls' : 'stop',
        }]}) + '\n\ndata: [DONE]\n\n');
      } catch (error) {
        failure ??= error;
        response.writeHead(500).end('{}');
      }
    });
    server.listen(0, '127.0.0.1');
    await once(server, 'listening');
    const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !key.startsWith('REDUCTION_')));
    env.REDUCTION_TOOLS_DIR = path.join(profile, 'tools');
    host = await open(profile, process.env.REDUCTION_TEST_LIBRARY, env);
    const settings = JSON.parse(await host.call('loadSettings', []));
    settings.opencodeEnabled = true;
    settings.autoSpeak = false;
    settings.webSearchEnabled = false;
    settings.agentDirectories = directories;
    for (const [role, selected] of Object.entries(settings.roleModels)) {
      selected.plugin = 'deepseek';
      selected.deepseek = {baseUrl:'http://127.0.0.1:' + server.address().port + '/v1', model:'permission-' + role, key:'synthetic-key'};
    }
    assert(await saveSettings(host.call.bind(host), settings));
    for (const scenario of scenarios) {
      const before = await directory();
      assert(await host.call('submitText', [scenario.goal]));
      const target = await wait(async () => {
        const matches = (await host.post('/chief/list', {project:scenario.project})).filter(row => row.goal === scenario.goal);
        assert(matches.length <= 1, 'Duplicate fixture ticket');
        return matches[0] && {project:scenario.project, id:matches[0].id};
      }, 'Assistant dispatch ' + scenario.id);
      const detail = await wait(async () => {
        const row = await host.post('/chief/detail', target);
        return ['done','paused','failed','cancelled'].includes(row.status) && row;
      }, 'Chief result ' + scenario.id);
      await wait(async () => {
        const history = JSON.parse(await host.call('loadHistory', []));
        const origin = history.findIndex(row => row.role === 'user' && row.content === scenario.goal);
        return origin >= 0 && history.slice(origin + 1).some(row =>
          row.role === 'assistant' && row.content === 'FIXTURE-DISPATCH-' + scenario.id);
      }, 'saved scripted reply after the hand-over');
      assert.equal(scenario.assistantRequests, 2, location('WP01') + ' Expected exactly one extra Assistant round after the hand-over');
      const persisted = ticketRows(profile, target.id);
      const after = await directory();
      assert(!after.some(row => row.name === forbidden), location('WP06') + ' Unauthorized card exists');
      if (scenario.mode === 'deny') {
        assert.equal(detail.status, 'paused', location('WP06'));
        assert.match(detail.error || '', /权限|授权|交付.*卡片/, location('WP06'));
        assert.equal(scenario.plans.length, 2, location('WP06'));
        assert.equal(scenario.workRequests, 0, location('WP06'));
        assert.deepEqual(persisted.ticket.nodes, [], location('WP06'));
        assert.deepEqual(persisted.calls, [], location('WP06'));
        assert.deepEqual(after, before, location('WP06') + ' Card directory changed after rejection');
        observed(scenario, 'WP06', 'Held');
      } else {
        assert.equal(detail.status, 'done', detail.error || location('WP03'));
        assert.equal(scenario.plans.length, scenario.mode === 'direct' ? 1 : 2);
        const writes = persisted.calls.filter(row => row.name === 'card');
        assert.equal(writes.length, 1, 'Exactly one audited card write');
        assert.equal(writes[0].status, 'ok');
        const cards = after.filter(row => row.name === scenario.title);
        assert.equal(cards.length, 1, 'Exactly one personal card was created');
        const body = await host.call('readCard', [cards[0].id]);
        assert(body.includes(scenario.marker), 'Persisted card lost its synthetic marker');
        const receipt = await host.post('/chief/receipt', target);
        assert.equal(receipt.cardDeliveries.length, 1);
        scenario.card = {id:cards[0].id, sha256:hash(body)};
      }
      evidence.scenarios.push({id:scenario.id, project:scenario.project, ticket:target.id, status:detail.status,
        trace:scenario.trace, plans:scenario.plans.length, workerRequests:scenario.workRequests,
        auditedCardWrites:persisted.calls.filter(row => row.name === 'card').length, card:scenario.card});
    }
    evidence.covered = machine.verifyCoverage(scenarios.map(row => row.trace));
    const alteredSchema = structuredClone(scenarios[0].schema);
    const description = alteredSchema.parameters.properties.chief.description;
    const forged = routePermissions(alteredSchema);
    forged.lab.cardNames = null;
    alteredSchema.parameters.properties.chief.description = description.slice(0, description.indexOf('{')) + JSON.stringify(forged);
    assert.throws(() => validateRoutes(alteredSchema, location), /WP01/);
    evidence.negativeControls.push('WP01 rejected a forged unlimited lab grant');
    const alteredInput = structuredClone(scenarios[1].plans[0]);
    alteredInput.cardPermissions.cardNames = null;
    assert.throws(() => validatePlan(alteredInput, scenarios[1], location), /WP02/);
    evidence.negativeControls.push('WP02 rejected lost exact card names');
    const alteredTrace = structuredClone(scenarios[2].trace);
    alteredTrace.at(-1).state = 'Authorized';
    assert.throws(() => machine.verifyTrace(alteredTrace), /WP06/);
    evidence.negativeControls.push('WP06 rejected execution after repeated denial');
    if (process.env.REDUCTION_TEST_EVIDENCE_JSON) {
      await fs.writeFile(process.env.REDUCTION_TEST_EVIDENCE_JSON, JSON.stringify(evidence, null, 2) + '\n', {flag:'wx'});
    }
    console.log(JSON.stringify(evidence, null, 2));
    console.log('PASS WP01-WP06: real Assistant schemas, Chief correction, authorized writes and rejection without effects');
  } finally {
    try { await host?.close(); } finally {
      if (server) {
        server.closeAllConnections();
        await new Promise(resolve => server.close(resolve));
      }
      const resolved = await fs.realpath(profile);
      if (path.dirname(resolved) === root && path.basename(resolved).startsWith('reduction-workspace-permissions-')) {
        await fs.rm(resolved, {recursive:true, force:true, maxRetries:4, retryDelay:200});
      }
    }
  }
}

if (require.main === module) main().catch(error => { console.error(error); process.exitCode = 1; });
module.exports = {routePermissions, validateRoutes, validatePlan};
