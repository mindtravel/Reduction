import test from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, readdirSync } from 'node:fs';
const policy=new URL('../../../../runtime/permissions/resources/workflow/',import.meta.url);
const repository=new URL('../../../../',import.meta.url);
const sourceManifest=JSON.parse(readFileSync(new URL('plugin/skill/prompt-pack.json',repository),'utf8'));
const prompts=new Map(sourceManifest.workflowPrompts.map(entry=>[entry.name,new URL(entry.source,repository)]));
const promptDirectories=[...new Set([...prompts.values()].map(file=>new URL('./',file).href))].map(value=>new URL(value));
const skills=new URL('../../../../plugin/skill/',import.meta.url);
test('packaged role capabilities match the intended trust boundaries',()=>{
  const roles=JSON.parse(readFileSync(new URL('tools.json',policy),'utf8'));
  assert.deepEqual(roles.assistant,['delegate_task']);
  assert.deepEqual(roles.orchestrator,['web_search']);
  assert.deepEqual(roles.worker,['web_search','github_repository','calculator','arxiv_pdf','alphaxiv_discover',
    'read','shell','bash','card','workspace_summary','subagent','list_agents','send_message','interrupt_agent',
    'job_list','job_output','job_kill','search_cards','read_card','orchestrator_report','orchestrator_ack',
    'orchestrator_trigger_handback','orchestrator_thread_unrelated']);
  assert.deepEqual(roles.windowsCodexStaff,['zhihu_cli']);
  assert.deepEqual(roles.windowsApiStaff,['zhihu_cli']);
  assert.deepEqual(roles.personal,['card','arxiv_pdf','alphaxiv_discover','organize_cards']);
});
test('all model roles have portable nonempty default prompts',()=>{
  for(const name of ['assistant','chat','delegate','plan','work','report']){
    const text=readFileSync(prompts.get(name),'utf8');
    assert(text.trim().length>0);
    assert(!/(?:[A-Za-z]:[\\/]+Users[\\/]+|\/home\/)[^\s{}<>/\\]+[\\/]/i.test(text));
  }
  for(const directory of [policy,...promptDirectories,skills]){
    assert(!readdirSync(directory,{recursive:true}).some(name=>/\.(sqlite3?|log|db)$/i.test(name)));
  }
});
// Prompt wording belongs to the user. Keep the structural contract only: the role must be
// declared in the manifest, bound to its source file, and packaged as non-empty text.
test('the workspace selection prompt is declared and packaged as workflow data',()=>{
  const entry=sourceManifest.workflowPrompts.find(entry=>entry.name==='delegate');
  assert(entry,'delegate prompt must be declared in the workflow manifest');
  assert.equal(entry.source,'plugin/skill/prompts/workflow/delegate.txt');
  assert(readFileSync(prompts.get('delegate'),'utf8').trim().length>0);
});
