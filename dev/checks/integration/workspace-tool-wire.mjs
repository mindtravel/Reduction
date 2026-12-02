import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';

const controls = {
  superagent: new Set(`orchestrator_read orchestrator_route orchestrator_ticket_retry orchestrator_ticket_request_status
    orchestrator_ticket_note orchestrator_trigger_requeue orchestrator_eval orchestrator_eval_read orchestrator_eval_decide
    orchestrator_reply orchestrator_thread_unsubscribe orchestrator_settings_save orchestrator_policy_sync orchestrator_prompts_save
    orchestrator_ack orchestrator_thread_unrelated orchestrator_thread_follow orchestrator_trigger_handback orchestrator_report
    job_list job_output job_kill subagent list_agents send_message interrupt_agent`.split(/\s+/)),
  legacy: new Set('submit_plan supervise_node submit_report read_material task_list task_read task_manage task_operation'.split(' ')),
};

export const requiredBusiness = ['arxiv_pdf', 'alphaxiv_discover', 'organize_cards', 'read_selected_materials',
  'read_card', 'search_cards', 'card', 'read', 'shell', 'web_search', 'github_repository', 'calculator'];

function agentRole(kind, refs) {
  if (kind === 'legacy') return ['chief', 'staff'].includes(refs.actor) ? refs.actor : null;
  if (!refs.sessionId || !refs.workspaceBinding) return null;
  for (const prefix of ['orchestrator', 'worker', 'subagent'])
    if (refs.sessionId.startsWith(prefix + '-')) return prefix;
  throw Error('Unknown workspace session ' + refs.sessionId);
}

function* eventFiles(root) {
  for (const entry of fs.readdirSync(root, {withFileTypes:true})) {
    const name = path.join(root, entry.name);
    if (entry.isDirectory()) yield* eventFiles(name);
    else if (entry.isFile() && name.endsWith('.jsonl')) yield name;
  }
}

export function readWireRounds(root, kind) {
  const rounds = [], prepared = new Set(), sent = new Set();
  for (const file of eventFiles(path.join(root,'traces'))) {
    for (const line of fs.readFileSync(file, 'utf8').split(/\r?\n/).filter(Boolean)) {
      const event = JSON.parse(line);
      if (!['model.request','model.wire.request'].includes(event.eventType)) continue;
      const refs = event.businessRefs ?? {}, role = agentRole(kind, refs);
      if (!role) continue;
      const id = refs.requestId;
      assert(id, 'Missing request identity in ' + file);
      if (event.eventType === 'model.request') { prepared.add(id); continue; }
      const sha = event.dataRef.sha256;
      assert.match(sha, /^[0-9a-f]{64}$/);
      const bytes = fs.readFileSync(path.join(root,'evidence',sha.slice(0,2),sha));
      assert.equal(createHash('sha256').update(bytes).digest('hex'), sha);
      const wire = JSON.parse(bytes);
      assert.equal(wire.url, 'https://api.deepseek.com/chat/completions', id);
      assert.equal(wire.boundary, 'http.send', id);
      assert.equal(wire.body.model, 'deepseek-flash', id);
      const replies = [];
      const calls = new Map();
      for (const message of wire.body.messages) {
        for (const call of message.tool_calls ?? []) calls.set(call.id, call.function);
        if (message.role === 'tool') {
          const call = calls.get(message.tool_call_id);
          assert(call, id + ' has an unpaired tool reply ' + message.tool_call_id);
          replies.push({id:message.tool_call_id, name:call.name, arguments:call.arguments, content:message.content});
        }
      }
      rounds.push({kind,role,id,sha,tools:wire.body.tools ?? [],replies});
      sent.add(id);
    }
  }
  for (const id of prepared) assert(sent.has(id), kind + ' has no wire request for ' + id);
  return rounds;
}

export function compareRounds(rounds, required = requiredBusiness) {
  const seen = new Set();
  let baseline;
  for (const {kind,role,id,tools} of rounds) {
    seen.add(kind + '/' + role);
    const names = new Set(), business = {};
    for (const declaration of tools) {
      assert.equal(declaration.type, 'function', id);
      const {name,parameters} = declaration.function;
      assert(!names.has(name), id + ' duplicates ' + name);
      names.add(name);
      if (controls[kind].has(name)) continue;
      assert(parameters && typeof parameters === 'object', id + ' lacks schema for ' + name);
      business[name] = parameters;
    }
    for (const name of required) assert(Object.hasOwn(business,name), id + ' omits ' + name);
    baseline ??= business;
    assert.deepEqual(business, baseline, kind + '/' + role + ' schema drift on ' + id);
  }
  assert.deepEqual([...seen].sort(), ['legacy/chief','legacy/staff','superagent/orchestrator','superagent/subagent','superagent/worker']);
  return baseline;
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  const [legacy, superagent, output] = process.argv.slice(2);
  assert(legacy && superagent && output, 'Expected Legacy and SuperAgent diagnostics/v2 directories and an output path');
  const rounds = [...readWireRounds(legacy,'legacy'), ...readWireRounds(superagent,'superagent')];
  const schemas = compareRounds(rounds);
  fs.writeFileSync(output, JSON.stringify({schemas, rounds}, null, 2) + '\n');
  console.log('Verified ' + rounds.length + ' DeepSeek wire requests across five workspace roles');
}
