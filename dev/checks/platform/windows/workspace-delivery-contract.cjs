const savedApi = require('../../support/desktop/saved-api-fixture.cjs');
// Shared isolated-host fixture for workspace checks. It starts a real host with a disposable
// home and an in-process model gateway; each check supplies its own model responses.
const assert = require('node:assert/strict');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');

const message = text => ({type:'message', content:[{type:'output_text', text}]});
const tool = (name, args, id) => ({type:'function_call', name, arguments:JSON.stringify(args), call_id:id});

async function gateway(respond) {
  let fixtureError;
  const server = http.createServer(async (req, res) => {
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
      const text = (input.input || []).flatMap(row => row.type === 'function_call_output'
        ? [row.output]
        : (row.content || []).map(part => part.text || '')).join('\n');
      const output = await respond(names, text);
      res.writeHead(200, {'Content-Type':'text/event-stream'});
      res.end('data: ' + JSON.stringify({type:'response.completed', response:{output:[output], metadata:input.metadata}}) + '\n\n');
    } catch (error) {
      fixtureError ??= error;
      res.writeHead(500).end('{}');
    }
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  return {
    url:'http://127.0.0.1:' + server.address().port + '/v1/responses',
    check() { if (fixtureError) throw fixtureError; },
    async close() {
      server.closeAllConnections();
      await new Promise(resolve => server.close(resolve));
    }
  };
}

async function terminal(host, model, ref) {
  const deadline = Date.now() + 60000;
  while (Date.now() < deadline) {
    model.check();
    const detail = await host.post('/chief/detail', ref);
    if (['done','paused','failed','cancelled'].includes(detail.status)) return detail.status;
    await delay(100);
  }
  throw Error('The isolated workspace did not reach a terminal status');
}

async function configure(host, workspace, writable) {
  const settings = JSON.parse(await host.call('loadSettings', []));
  // Model readiness changes when this fixture switches the configured provider.
  delete settings.modelSettings;
  settings.autoSpeak = false;
  settings.calculatorEnabled = true;
  settings.opencodeEnabled = true;
  settings.agentDirectories = [{projectId:'alpha', path:workspace, access: writable ? 'write' : 'read'}];
  for (const row of Object.values(settings.roleModels)) row.plugin = 'dot-astra';
  assert(await saveSettings(host.call.bind(host), settings));
}

async function withWorkspace(fixture, respond, exercise, {library, writable=false, cards=false} = {}) {
  const tempRoot = await fs.realpath(os.tmpdir());
  const profile = await fs.mkdtemp(path.join(tempRoot, 'reduction-delivery-replay-'));
  const workspace = path.join(profile, 'alpha');
  let host, model;
  try {
    await fs.mkdir(workspace);
    await fs.writeFile(path.join(workspace, fixture.filename), fixture.source);
    if (cards) {
      const config = path.join(profile, 'config', 'workflow');
      await fs.mkdir(config, {recursive:true});
      await fs.writeFile(path.join(config, 'workspaces.json'), JSON.stringify({
        alpha:{profile:'personal', card:['read','edit','deliver']}
      }));
    }
    model = await gateway((names, text) => respond(names, text, workspace));
    const env = Object.fromEntries(Object.entries(process.env).filter(([name]) => !name.startsWith('REDUCTION_')));
    env.REDUCTION_TOOLS_DIR = path.join(profile, 'tools');
    host = await open(profile, library, env);
    await savedApi.saveLocalApi(host.post.bind(host),'dot',model.url);
    await configure(host, workspace, writable);
    return await exercise({host, model, profile, workspace, async restart(nextLibrary) {
      await host.close();
      host = await open(profile, nextLibrary, env);
      return host;
    }});
  } finally {
    try {
      try { await host?.close(); } finally { await model?.close(); }
    } finally {
      const resolved = await fs.realpath(profile);
      if (path.dirname(resolved) === tempRoot && path.basename(resolved).startsWith('reduction-delivery-replay-')) {
        await fs.rm(resolved,{recursive:true,force:true,maxRetries:4,retryDelay:200});
      }
    }
  }
}

function ticketRows(profile, id) {
  const {DatabaseSync} = require('node:sqlite');
  const file = path.join(profile, 'data', 'workspace-chiefs', 'tickets.sqlite3');
  const db = new DatabaseSync(file, {readOnly:true});
  try {
    return {
      ticket:JSON.parse(db.prepare('SELECT body FROM ticket WHERE id=?').get(id).body),
      calls:db.prepare('SELECT id, node, epoch, attempt, name, status, error, ended FROM workspace_call WHERE ticket=? ORDER BY started').all(id)
    };
  } finally {
    db.close();
  }
}

function contextWith(text, key) {
  for (const line of text.split('\n').reverse()) {
    if (!line.startsWith('{')) continue;
    try {
      const row = JSON.parse(line);
      if (row?.[key] !== undefined) return row;
    } catch {
      // A recorded response or prompt may also contain a JSON example.
    }
  }
}

module.exports = {withWorkspace, terminal, ticketRows, contextWith, message, tool};
