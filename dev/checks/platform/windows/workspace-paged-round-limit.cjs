// Exercise the 23+2 material-paging regression through the real desktop host and ticket database.
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {randomUUID} = require('node:crypto');
const {once} = require('node:events');
const {setTimeout: delay} = require('node:timers/promises');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');

const secondPage = 'synthetic frozen second page';
const thirdPage = 'synthetic forbidden third page';
const subject = 'Measured result';
const deliveredText = 'Verified the fixture on both sides of the page request.';
const finalInstruction = '依据全部已取得的回执核对本节点的交付要求';
const readPage = offset => JSON.stringify({_read:'file/0', offset});

function tool(name, args, id) {
  return {type:'function_call', name, arguments:JSON.stringify(args), call_id:id};
}

function message(text) {
  return {type:'message', content:[{type:'output_text', text}]};
}

function staffReply(input, names, attempt) {
  const context = JSON.stringify(input.input);
  assert(!context.includes(thirdPage), 'the host opened a third page');
  if (context.includes(finalInstruction)) {
    assert.deepEqual(names, [], 'the final request must advertise zero tools');
    assert(context.includes(secondPage), 'the final request lost the second page');
    const receipts = input.input.filter(item => item.type === 'function_call_output').map(item => item.call_id);
    assert(receipts.includes('pre-23'), 'the final request lost the last receipt from before paging');
    assert(receipts.includes('post-1'), 'the final request lost the receipt that reached the limit');
    attempt.finals++;
    if (attempt.outcome === 'tool') return tool('calculator', {expression:'123+456'}, 'extra-tool');
    const text = attempt.outcome === 'page' ? readPage(8000) : deliveredText;
    return message(JSON.stringify({status:'complete', text}));
  }

  if (!names.includes('calculator')) return message('Synthetic notification received.');
  const sawPage = context.includes(secondPage);
  if (!attempt.pageRequests) {
    assert(!sawPage, 'the second-page marker was already visible');
    if (attempt.before === 23) {
      attempt.pageRequests++;
      return message(readPage(4000));
    }
    const count = ++attempt.before;
    return tool('calculator', {expression:count + '+101'}, 'pre-' + count);
  }

  assert(sawPage, 'the next model session did not receive the frozen second page');
  // Let the old host finish after its erroneous 25th call so its SQLite counts can be checked.
  if (attempt.after === 2) return message(deliveredText);
  const count = ++attempt.after;
  return tool('calculator', {expression:count + '+201'}, 'post-' + count);
}

async function run() {
  const {DatabaseSync} = require('node:sqlite');
  const tempRoot = await fs.realpath(os.tmpdir());
  const profile = await fs.mkdtemp(path.join(tempRoot, 'reduction-paged-round-'));
  const workspace = path.join(profile, 'alpha');
  const verifiedAttempts = [];
  let host, db, attempt, fixtureError;
  const api = http.createServer(async (req, res) => {
    try {
      assert.equal(req.url, '/v1/responses');
      const parts = [];
      for await (const bytes of req) parts.push(bytes);
      const input = JSON.parse(Buffer.concat(parts));
      if (input.dots_release_tool_lease) {
        res.writeHead(200, {'Content-Type':'application/json'}).end('{}');
        return;
      }
      const names = (input.tools || []).map(spec => spec.name);
      let item;
      if (names.includes('submit_plan')) {
        const nodes = [{title:'Synthetic calculation', task:'Read the fixture', deliverables:[{kind:'text', subject}]}];
        item = tool('submit_plan', {nodes}, 'plan');
      } else if (names.includes('submit_report')) {
        item = tool('submit_report', {report:'Read the synthetic second page.', summary:'Synthetic run.'}, 'report');
      } else {
        item = staffReply(input, names, attempt);
      }
      const response = {output:[item], metadata:input.metadata};
      res.writeHead(200, {'Content-Type':'text/event-stream'});
      res.end('data: ' + JSON.stringify({type:'response.completed', response}) + '\n\n');
    } catch (error) {
      fixtureError ??= error;
      res.writeHead(500).end('{}');
    }
  });

  async function verify(outcome, existing) {
    attempt = {outcome, before:0, after:0, pageRequests:0, finals:0};
    const project = 'alpha';
    const expectedAttempt = existing ? 2 : 1;
    // A distinct request ID alone does not prevent Chief from returning a recent equivalent ticket.
    const goal = outcome === 'page'
      ? 'Decline a third material page after completing the requested arithmetic'
      : 'Synthetic calculation across one page boundary';
    const id = existing || (await host.post('/assistant/submit', {project, goal, files:['sample.md'], request:randomUUID()})).id;
    if (existing) await host.post('/assistant/resume', {project, id});

    const deadline = Date.now() + 45000;
    const completed = outcome === 'complete';
    while (Date.now() < deadline) {
      if (fixtureError) throw fixtureError;
      const detail = await host.post('/chief/detail', {project, id});
      if (['done','paused','cancelled','failed'].includes(detail.status) &&
          detail.nodes?.[0]?.attempts === expectedAttempt) break;
      await delay(100);
    }
    if (fixtureError) throw fixtureError;
    db ??= new DatabaseSync(path.join(profile, 'data', 'workspace-chiefs', 'tickets.sqlite3'), {readOnly:true});
    const ticket = JSON.parse(db.prepare('SELECT body FROM ticket WHERE id=?').get(id).body);
    assert.equal(ticket.nodes.length, 1);
    const [node] = ticket.nodes;
    const calls = db.prepare('SELECT node, attempt, name, status FROM workspace_call WHERE ticket=? ORDER BY attempt').all(id);
    const ledger = Array.from({length:expectedAttempt}, (_, index) =>
      calls.filter(row => row.attempt === index + 1 && row.node === node.id && row.name === 'calculator' && row.status === 'ok').length);
    assert.deepEqual(ledger, Array(expectedAttempt).fill(24), 'persisted calls by attempt');
    assert.equal(calls.length, expectedAttempt * 24, 'no extra tool or paging call should execute');
    assert.deepEqual(attempt, {outcome, before:23, after:1, pageRequests:1, finals:1});
    assert.equal(ticket.status, completed ? 'done' : 'paused');
    assert.equal(node.attempts, expectedAttempt);
    assert.equal(node.status, completed ? 'done' : 'partial');
    assert.equal(node.stopReason, completed ? 'returned' : 'round_limit');
    assert.equal(node.textDelivery || '', completed ? deliveredText : '');
    assert.equal(ticket.deliveryProgress.fulfilled.length, completed ? 1 : 0);
    assert.equal(ticket.deliveryProgress.missing.length, completed ? 0 : 1);
    verifiedAttempts.push({
      ...attempt,
      ticketId:id,
      attemptNumber:node.attempts,
      persistedToolCalls:ledger,
      zeroToolFinal:true,
      finalReceiptIds:['pre-23', 'post-1'],
      status:ticket.status,
      stopReason:node.stopReason,
      fulfilled:ticket.deliveryProgress.fulfilled.length,
      missing:ticket.deliveryProgress.missing.length
    });
    return id;
  }

  try {
    await fs.mkdir(workspace);
    await fs.writeFile(path.join(workspace, 'sample.md'), 'x'.repeat(4670) + secondPage + 'y'.repeat(4200) + thirdPage);
    api.listen(0, '127.0.0.1');
    await once(api, 'listening');
    const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith('REDUCTION_')));
    env.REDUCTION_DOT_RESPONSES_URL = 'http://127.0.0.1:' + api.address().port + '/v1/responses';
    env.REDUCTION_TOOLS_DIR = path.join(profile, 'tools');
    host = await open(profile, undefined, env);
    const settings = JSON.parse(await host.call('loadSettings', []));
    settings.autoSpeak = false;
    settings.calculatorEnabled = true;
    settings.opencodeEnabled = true;
    settings.agentDirectories = [{projectId:'alpha', path:workspace, writable:false}];
    for (const row of Object.values(settings.roleModels)) row.plugin = 'dot-astra';
    assert(await saveSettings(host.call.bind(host), settings));
    const retry = await verify('tool');
    await verify('complete', retry);
    const newTicket = await verify('page');
    assert.notEqual(newTicket, retry, 'the paging scenario reused the other ticket');
    console.log('PASS paging preserved the 24-round limit per attempt, the final response used zero tools, and the resumed attempt had its own budget');
    console.log('PAGED_ROUND_RECEIPT ' + JSON.stringify(verifiedAttempts));
  } finally {
    db?.close();
    try {
      await host?.close();
    } finally {
      api.closeAllConnections();
      await new Promise(resolve => api.close(resolve));
      const target = await fs.realpath(profile);
      if (path.dirname(target) === tempRoot && path.basename(target).startsWith('reduction-paged-round-')) {
        await fs.rm(target, {recursive:true, force:true, maxRetries:4, retryDelay:200});
      }
    }
  }
}

if (require.main === module) run().catch(error => {
  console.error(error);
  process.exitCode = 1;
});
module.exports = run;
