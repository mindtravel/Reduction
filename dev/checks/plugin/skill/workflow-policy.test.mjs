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
  assert.deepEqual(roles.chief,['web_search']);
  assert.deepEqual(roles.staff,['web_search','github_repository','calculator','arxiv_pdf','alphaxiv_discover']);
  assert.deepEqual(roles.windowsCodexStaff,['zhihu_cli']);
  assert.deepEqual(roles.windowsApiStaff,['powershell','zhihu_cli']);
  assert.deepEqual(roles.personal,['card','arxiv_pdf','alphaxiv_discover','read_selected_materials','organize_cards']);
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
test('the workspace selection prompt uses the approved sentence',()=>{
  assert.equal(readFileSync(prompts.get('delegate'),'utf8').trim(),'先根据用户的目标选择负责的工作区。');
});
