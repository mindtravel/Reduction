const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const http = require('node:http');
const os = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {DatabaseSync} = require('node:sqlite');
const {open} = require('../../support/desktop/isolated-host.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const submitReply = require('../../support/model/submit-reply-packet.cjs');

async function main() {
  const tempRoot = await fs.realpath(os.tmpdir());
  const profile = await fs.mkdtemp(path.join(tempRoot, 'reduction-opencode-entry-'));
  const workspace = path.join(profile, 'data/opencode/workspace');
  const executable = path.join(profile, 'opencode-fixture');
  const runs = new Map();
  const actions = [];
  const declarations = [];
  const events = [];
  const eventAbort = new AbortController();
  let eventReader;
  let eventFailure;
  let host;
  let modelError;
  let phase = '';
  let stage = '';
  async function failureEvidence() {
    const read = async file => {
      try { return (await fs.readFile(file, 'utf8')).slice(-12000); }
      catch (error) { return {unavailable:error.code || error.message}; }
    };
    const records = [];
    for (const [runPhase, run] of runs) {
      const folder = path.join(profile, 'data/opencode/runs', run);
      records.push({phase:runPhase, run, state:await read(path.join(folder, 'state.json')),
        stderr:await read(path.join(folder, 'stderr.txt')), events:await read(path.join(folder, 'events.jsonl'))});
    }
    let history;
    try { history = host && JSON.parse(await host.call('loadHistory', [])); }
    catch (error) { history = {unavailable:error.message}; }
    return {phase, stage, actions, declarations, events, history, records, host:host?.diagnostics(),
      modelError:modelError?.stack, eventFailure:eventFailure?.message};
  }
  const model = http.createServer(async (req, res) => {
    try {
      assert(req.url.endsWith('/chat/completions'));
      const chunks = [];
      for await (const chunk of req) chunks.push(chunk);
      const request = JSON.parse(Buffer.concat(chunks));
      const names = (request.tools || []).map(tool => tool.function.name);
      declarations.push({phase, names, opencode:request.tools?.find(tool => tool.function.name === 'opencode')});
      assert(!names.includes('send_request'), 'A Company workspace was unexpectedly required');
      let delta;
      const call = args => {
        actions.push({phase, action:args.action});
        const summary = {start:'启动内部工作区任务', status:'查看执行结果', stop:'停止执行'}[args.action];
        return {tool_calls:[{index:0, id:randomUUID(), type:'function',
          function:{name:'opencode', arguments:JSON.stringify({...args, summary})}}]};
      };
      if (phase.startsWith('disabled')) {
        assert(!names.includes('opencode'), 'Disabled OpenCode remained exposed');
        delta = submitReply.delta(randomUUID(), '内部工作区已完成。', phase + '-verified');
      } else {
        assert(names.includes('opencode'), 'OpenCode was hidden while the plugin was enabled');
        const user = request.messages.findLastIndex(row => row.role === 'user');
        const results = request.messages.slice(user + 1).filter(row => row.role === 'tool');
        const result = results.length ? JSON.parse(results.at(-1).content) : null;
        if (!result) {
          assert.equal(stage, '');
          const run = randomUUID();
          runs.set(phase, run);
          stage = 'waiting';
          delta = call({action:'start', request:run, prompt:'entry-' + phase, write:true, timeout:30});
        } else if (stage === 'waiting') {
          assert.equal(result.workspace, 'internal');
          assert(!Object.hasOwn(result, 'directory'), 'Managed workspace leaked its internal path');
          assert.equal(result.run, runs.get(phase), JSON.stringify(result));
          assert(['starting', 'running'].includes(result.status), JSON.stringify(result));
          if (!result.output?.includes('OPENCODE_ENTRY_READY')) {
            await delay(150);
            delta = call({action:'status', run:result.run});
          } else if (phase === 'hold-for-disable') {
            delta = submitReply.delta(randomUUID(), '内部工作区已完成。', phase + '-verified');
          } else {
            stage = 'stopping';
            delta = call({action:'stop', run:result.run});
          }
        } else if (stage === 'stopping') {
          assert.equal(result.workspace, 'internal');
          assert(!Object.hasOwn(result, 'directory'));
          assert.equal(result.status, 'cancelled', JSON.stringify(result));
          stage = 'stopped';
          delta = call({action:'status', run:result.run});
        } else {
          assert.equal(stage, 'stopped');
          assert.equal(result.workspace, 'internal');
          assert(!Object.hasOwn(result, 'directory'));
          assert.equal(result.status, 'cancelled');
          assert(result.output.includes('OPENCODE_ENTRY_READY'));
          delta = submitReply.delta(randomUUID(), '内部工作区已完成。', phase + '-verified');
        }
      }
      res.writeHead(200, {'Content-Type':'text/event-stream'});
      res.end('data: ' + JSON.stringify({choices:[{index:0, delta,
        finish_reason:delta.tool_calls ? 'tool_calls' : 'stop'}]}) + '\n\ndata: [DONE]\n\n');
    } catch (error) {
      modelError ||= error;
      res.writeHead(500).end('{}');
    }
  });
  try {
    await fs.writeFile(executable, [
      '#!/usr/bin/python3',
      'import json, os, sys, time',
      'from pathlib import Path',
      'prompt = sys.stdin.read()',
      'Path("entry-started.txt").write_text(prompt)',
      'print(json.dumps({"type":"text","sessionID":"ses_entry","part":{"text":"OPENCODE_ENTRY_READY"}}), flush=True)',
      'time.sleep(120)',
      ''
    ].join('\n'));
    const env = {...process.env};
    if (process.platform === 'win32') {
      const linuxFile = execFileSync('wsl.exe', ['--exec', '/usr/bin/wslpath', '-a', executable],
        {encoding:'utf8', windowsHide:true}).trim();
      execFileSync('wsl.exe', ['--exec', '/usr/bin/chmod', '700', linuxFile], {windowsHide:true});
      env.REDUCTION_OPENCODE_EXECUTABLE = linuxFile;
      const mapped = ['XDG_CONFIG_HOME', 'XDG_DATA_HOME', 'XDG_CACHE_HOME', 'XDG_STATE_HOME'];
      env.WSLENV = [...(env.WSLENV || '').split(':').filter(value => value &&
        !mapped.includes(value.split('/')[0])), ...mapped.map(value => value + '/p')].join(':');
    } else {
      await fs.chmod(executable, 0o700);
      env.REDUCTION_OPENCODE_EXECUTABLE = executable;
    }
    for (const key of ['XDG_CONFIG_HOME', 'XDG_DATA_HOME', 'XDG_CACHE_HOME', 'XDG_STATE_HOME']) {
      env[key] = path.join(profile, key.toLowerCase());
      await fs.mkdir(env[key]);
    }
    model.listen(0, '127.0.0.1');
    await once(model, 'listening');
    host = await open(profile, undefined, env);
    const eventStream = await fetch(host.base + '/events', {signal:eventAbort.signal});
    assert(eventStream.ok);
    eventReader = (async () => {
      const decoder = new TextDecoder();
      let pending = '';
      for await (const chunk of eventStream.body) {
        pending += decoder.decode(chunk, {stream:true});
        const lines = pending.split('\n');
        pending = lines.pop();
        for (const line of lines) if (line.startsWith('data: '))
          events.push({phase, ...JSON.parse(line.slice(6))});
      }
    })().catch(error => { if (!eventAbort.signal.aborted) eventFailure = error; });
    const settings = JSON.parse(await host.call('loadSettings', []));
    settings.autoSpeak = false;
    settings.opencodeEnabled = false;
    settings.opencodeWriteEnabled = false;
    settings.opencodeSessionId = '';
    settings.agentDirectories = [];
    settings.roleModels.assistant.plugin = 'deepseek';
    settings.roleModels.assistant.deepseek = {baseUrl:'http://127.0.0.1:' + model.address().port,
      model:'opencode-entry-fixture', key:'fixture-only'};
    assert(await saveSettings(host.call.bind(host), settings));
    assert.deepEqual(await host.post('/chief/workspaces', {}), []);
    const original = JSON.parse(await host.call('loadSettings', []));
    async function chat(nextPhase) {
      phase = nextPhase;
      stage = '';
      assert.equal(await host.call('submitText', [phase]), true);
      const deadline = Date.now() + 45000;
      while (Date.now() < deadline) {
        if (modelError) throw modelError;
        if (eventFailure) throw eventFailure;
        const failed = events.find(event => event.phase === phase && ['onChatError', 'onChatAborted'].includes(event.fn));
        if (failed) throw Error('Assistant failed in ' + phase + ': ' + JSON.stringify(failed));
        const lines = JSON.parse(await host.call('loadHistory', []));
        if (lines.some(row => row.role === 'assistant' &&
          String(row.content).includes(phase + '-verified'))) return;
        await delay(100);
      }
      throw Error('Assistant did not complete ' + phase);
    }
    const catalog = () => host.post('/chief/tool-plugins', {});
    const choice = payload => payload.plugins.find(item => item.id === 'opencode');
    assert.equal(choice(await catalog()).enabled, false);
    await chat('disabled-before');
    assert.equal(choice(await host.post('/chief/tool-plugins', {id:'opencode', enabled:true})).enabled, true);
    await chat('independent-run');
    assert.equal(await fs.readFile(path.join(workspace, 'entry-started.txt'), 'utf8'), 'entry-independent-run');
    await chat('hold-for-disable');
    assert.equal(await fs.readFile(path.join(workspace, 'entry-started.txt'), 'utf8'), 'entry-hold-for-disable');
    const running = JSON.parse(await fs.readFile(path.join(profile, 'data/opencode/runs', runs.get(phase), 'state.json'), 'utf8'));
    assert.equal(running.status, 'running');
    assert.equal(choice(await host.post('/chief/tool-plugins', {id:'opencode', enabled:false})).enabled, false);
    const stopped = JSON.parse(await fs.readFile(path.join(profile, 'data/opencode/runs', runs.get(phase), 'state.json'), 'utf8'));
    assert.equal(stopped.status, 'cancelled');
    assert(Number.isInteger(stopped.exit));
    await chat('disabled-after');
    assert.deepEqual(JSON.parse(await host.call('loadSettings', [])), original);
    const db = new DatabaseSync(path.join(profile, 'data/workspace-chiefs/tickets.sqlite3'), {readOnly:true});
    let count;
    try { count = db.prepare('SELECT count(*) AS count FROM ticket').get().count; } finally { db.close(); }
    assert.equal(count, 0, 'OpenCode unexpectedly created a Company work order');
    assert(actions.some(row => row.action === 'start') && actions.some(row => row.action === 'status') &&
      actions.some(row => row.action === 'stop'));
    console.log(JSON.stringify({opencodeEntry:'passed', nativeHost:process.platform, companyTickets:count,
      oldOpenCodeSwitches:false, companyBindings:0, disableStoppedRunningSession:true,
      actions, declarations:declarations.map(({phase, names}) => ({phase, tools:names}))}));
  } catch (error) {
    console.error(JSON.stringify({opencodeEntry:'failed', evidence:await failureEvidence()}));
    throw error;
  } finally {
    eventAbort.abort();
    await eventReader;
    if (host) {
      try { await host.post('/chief/tool-plugins', {id:'opencode', enabled:false}); } catch {}
      await host.close();
    }
    model.closeAllConnections();
    if (model.listening) await new Promise(resolve => model.close(resolve));
    const resolved = await fs.realpath(profile);
    if (path.dirname(resolved) === tempRoot && path.basename(resolved).startsWith('reduction-opencode-entry-'))
      await fs.rm(resolved, {recursive:true, force:true, maxRetries:4, retryDelay:200});
  }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
