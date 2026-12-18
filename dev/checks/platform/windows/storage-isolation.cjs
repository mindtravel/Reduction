const { hostCards } = require('../../support/card-write-fixture.cjs');
const {seedMemos,blockWrite} = require('../../support/desktop/personal-fixture.cjs');
const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
// Exercise two installations of the same distribution with independent config and data roots.
const assert = require('node:assert/strict');
const {open,java} = require('../../support/desktop/isolated-host.cjs');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const http = require('node:http');
const {createHash, randomUUID} = require('node:crypto');
const {DatabaseSync} = require('node:sqlite');
const os = require('node:os');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const submitReply = require('../../support/model/submit-reply-packet.cjs');

const repo = path.resolve(__dirname, '../../../..');

async function main(){
  const temp=await fs.mkdtemp(path.join(os.tmpdir(),'reduction-storage-'));
  const names=['first','second'];
  let hosts=[],failure;
  const witnessed=Object.fromEntries(names.map(name=>[name,new Set()]));
  const model=http.createServer(async(req,res)=>{
    try{
      const [,name]=req.url.split('/');
      assert(names.includes(name));
      let text='';for await(const bytes of req)text+=bytes;
      const body=JSON.parse(text),system=body.messages[0].content,other=names.find(n=>n!==name);
      assert(!text.includes('profile-marker-'+other+'-'));
      const roles=['assistant','plan','work','report'].filter(role=>system.includes('profile-marker-'+name+'-'+role));
      assert.equal(roles.length,1,'Expected exactly one profile-specific role prompt');
      const role=roles[0];witnessed[name].add(role);
      const latest=body.messages.at(-1).content;
      if(role==='assistant' && latest==='fixture greeting' && name==='first')assert(system.includes('human-edit-one'));
      if(role==='assistant' && latest==='check live card edit'){
        assert(system.includes('human-edit-two') && !system.includes('human-edit-one'));
      }
      if(role==='assistant' && latest==='check assistant after card deletion'){
        assert(!system.includes('human-edit-one') && !system.includes('human-edit-two'));
      }
      const tools=(body.tools || []).map(t=>t.function.name);
      const phoneTools = name === names[0] ? ['mika_phone_task','mika_phone_status','mika_phone_reply','mika_phone_cancel'] : [];
      let delta;
      if(role==='assistant'){
        assert.deepEqual(tools,name===names[0]?['send_request','read_result','read_card',...phoneTools,'submit_reply']:['submit_reply']);
        delta=submitReply.delta('chat-reply-'+name,'已回复。','chat-'+name);
      }else if(role==='work'){
        assert.deepEqual(tools,['github_repository',...phoneTools.filter(tool=>tool!=='mika_phone_reply'),
          'arxiv_pdf','alphaxiv_discover','shell','read']);
        const input = JSON.parse(body.messages.find(m=>m.role==='user').content);
        assert.deepEqual(input.files,[]);
        const result = body.messages.filter(m=>m.role==='tool').map(m=>JSON.parse(m.content));
        let ref;
        if (result.length === 0) {
          assert.equal(input.projectSource.tool,'read');
          ref = input.projectSource.ref;
        } else if (result.length === 1) {
          assert.equal(result[0].kind,'directory');
          ref = result[0].entries.find(file=>file.name==='Player.kt').ref;
        } else {
          assert.equal(result.length,2);
          const source = 'data class Player(val '+name+'Score: Int)';
          assert.equal(result[1].text,source);
          assert.equal(result[1].sha256,createHash('sha256').update(source).digest('hex'));
          delta={content:'staff-'+name};
        }
        if(ref)delta={tool_calls:[{index:0,id:'source-'+result.length,type:'function',
          function:{name:'read',arguments:JSON.stringify({ref})}}]};
      }else{
        const input=JSON.parse(latest);
        assert.deepEqual(tools,['submit_'+role,...(input.readState?['read_material']:[])]);
        const delivery=role==='plan'?{nodes:[{title:'Check',task:'Check this profile',deps:[],
          deliverables:[{kind:'text',subject:'Profile isolation'}]}]}
          :{summary:'summary-'+name,report:'completed-'+name};
        delta={tool_calls:[{index:0,id:'fixture-'+role,type:'function',
          function:{name:'submit_'+role,arguments:JSON.stringify(delivery)}}]};
      }
      res.writeHead(200,{'Content-Type':'text/event-stream'});
      res.end('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason:delta.tool_calls?'tool_calls':'stop'}]})+'\n\ndata: [DONE]\n\n');
    }catch(e){failure=e;res.writeHead(400);res.end('fixture error');}
  });
  model.listen(0,'127.0.0.1');await once(model,'listening');
  const wait=async(fn)=>{
    for(let n=0;n<150;n++){if(failure)throw failure;if(await fn())return;await delay(100);}
    throw Error('Profile fixture timeout');
  };
  const closeHosts=async()=>{await Promise.all(hosts.map(h=>h.close()));hosts=[];};
  try{
    if (process.argv.includes('--card-presentation')) {
      const profile=path.join(temp,'card-presentation');
      const host=await open(profile);hosts.push(host);
      await require('./card-presentation.cjs')(host,profile);
      return;
    }
    if (process.argv.includes('--audio-cache')) {
      const profile=path.join(temp,'audio-cache');
      const reopen=async()=>{const h=await open(profile);hosts.push(h);return h;};
      await require('./retention-boundaries.cjs')(await reopen(),reopen,profile);
      return;
    }
    if (process.argv.includes('--card-save-journal')) {
      const profile = path.join(temp, 'card-save-journal');
      const reopen = async () => {
        const host = await open(profile);
        hosts.push(host);
        return host;
      };
      await require('./card-save-journal.cjs')(await reopen(), reopen);
      return;
    }
    if (process.argv.includes('--directory-overrides')) {
      await require('./directory-overrides.cjs')(path.join(temp, 'directory-overrides'), open);
      return;
    }
    if (process.argv.includes('--workspace-dot-budget')) {
      const profile = path.join(temp, 'workspace-dot-budget');
      await require('./workspace-dot-budget.cjs')(async () => {
        const host = await open(profile);
        hosts.push(host);
        return host;
      }, profile);
      return;
    }
    if (process.argv.includes('--chat-scroll')) {
      const host = await open(path.join(temp, 'chat-scroll'));
      hosts.push(host);
      await require('./chat-scroll-ui.cjs')(host);
      return;
    }
    if (process.argv.includes('--chat-journal')) {
      const profile = path.join(temp, 'chat-journal');
      await require('./chat-journal.cjs')(async () => {
        const host = await open(profile);
        hosts.push(host);
        return host;
      }, profile);
      return;
    }
    if (process.argv.includes('--card-cli')) {
      await require('./card-cli.cjs')(temp, open);
      return;
    }
    if (process.argv.includes('--synced-providers')) {
      const host=await open(path.join(temp,'desktop'));
      hosts.push(host);
      const library=process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
      const classpath=[path.join(repo,'dev/checks/integration/desktop-windows/build/classes/kotlin/test'),process.env.REDUCTION_TEST_CLASSES,path.join(library,'*')]
        .filter(Boolean).join(path.delimiter);
      const {verifySyncedProviders}=await import('./synced-providers.mjs');
      await verifySyncedProviders(host,path.join(temp,'peer'),java,classpath);
      return;
    }
    if (process.argv.includes('--plugin-calls')) {
      const profile = path.join(temp,'plugin-calls');
      const host = await open(profile);
      hosts.push(host);
      await require('../../integration/application/plugin-tools/plugin-calls.cjs')(host,profile,java,process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib'));
      return;
    }
    if (process.argv.includes('--card-lifecycle-ui')) {
      const host = await open(path.join(temp, 'lifecycle-ui'));
      hosts.push(host);
      const {verifyCardLifecycle} = await import('./card-lifecycle-ui.mjs');
      await verifyCardLifecycle(host);
      return;
    }
    if (process.argv.includes('--tool-plugins')) {
      const profile = path.join(temp,'tool-plugins');
      const first = await open(profile);
      hosts.push(first);
      const {verifyToolPlugins} = await import('./tool-plugins-ui.mjs');
      await verifyToolPlugins(first,async()=>{
        await closeHosts();
        const next=await open(profile);
        hosts.push(next);
        return next;
      });
      return;
    }
    if (process.argv.includes('--mika-jar')) {
      const {verifyMikaJarLifecycle} = await import('./tool-plugins-ui.mjs');
      const lib = process.env.REDUCTION_TEST_LIBRARY || path.join(repo,'platform/windows/build/install/reduction/lib');
      await verifyMikaJarLifecycle(path.join(temp,'mika-jar'),lib,open);
      return;
    }
    if (process.argv.includes('--source-ui')) {
      const profile = path.join(temp, 'source-ui');
      const config = path.join(profile, 'config');
      const writable = path.join(profile, 'writable');
      const readonly = path.join(profile, 'readonly');
      const nested = path.join(writable, 'restricted');
      for (const directory of [config, nested, readonly]) await fs.mkdir(directory, {recursive:true});
      await fs.writeFile(path.join(config, 'card-sources.json'), JSON.stringify({Writable:writable,Readonly:readonly}));
      const workflow = path.join(config,'workflow');
      await fs.mkdir(workflow);
      await fs.writeFile(path.join(workflow,'workspaces.json'),JSON.stringify({paper:{profile:'personal',card:['read','deliver','export','edit']}}));
      let host = await open(profile);
      hosts.push(host);
      const settings = JSON.parse(await host.call('loadSettings', []));
      settings.roleModels.assistant.deepseek.key = 'fixture-key';
      // Folder access comes from agentDirectories alone; the retired opencodeEnabled switch is dropped on save.
      settings.agentDirectories = [
        {path:writable,access:'write'}, {path:readonly,access:'read',projectId:'paper'}, {path:nested,access:'read'},
      ];
      assert(await saveSettings(host.call.bind(host), settings));
      const {verifySourceDocuments} = await import('./source-documents-ui.mjs');
      // Reopen so the grants are read back from disk, as after a restart.
      await closeHosts();
      host = await open(profile);
      hosts.push(host);
      await verifySourceDocuments(host, writable, readonly);
      return;
    }
    if (process.argv.includes('--source-html')) {
      const profile = path.join(temp, 'source-html');
      const config = path.join(profile, 'config');
      const pages = path.join(temp, 'source-html-pages');
      // A real large page may be timed too; its folder is mounted read-only and never written.
      const sample = process.env.REDUCTION_SOURCE_HTML_SAMPLE;
      for (const directory of [config, pages]) await fs.mkdir(directory, {recursive:true});
      await fs.writeFile(path.join(config, 'card-sources.json'),
        JSON.stringify({Pages:pages, ...(sample ? {Sample:path.dirname(sample)} : {})}));
      const host = await open(profile);
      hosts.push(host);
      const settings = JSON.parse(await host.call('loadSettings', []));
      settings.agentDirectories = [pages, ...(sample ? [path.dirname(sample)] : [])].map(folder => ({path:folder,access:'read'}));
      assert(await saveSettings(host.call.bind(host), settings));
      const {verifySourceHtml} = await import('./source-html-ui.mjs');
      await verifySourceHtml(host, profile, pages, sample ? path.basename(sample) : '');
      return;
    }
    if(process.argv.includes('--settings-ui')){
      const screenshot=process.env.REDUCTION_ROLE_MODEL_SCREENSHOT;
      assert(screenshot,'Set REDUCTION_ROLE_MODEL_SCREENSHOT to a PNG path for the browser captures');
      await fs.mkdir(path.dirname(screenshot),{recursive:true});
      const host=await open(path.join(temp,'settings-ui'));
      hosts.push(host);
      const settings=JSON.parse(await host.call('loadSettings',[]));
      settings.roleModels.assistant.plugin='dot-astra';
      assert(await saveSettings(host.call.bind(host), settings));
      const {verifyRoleModelSettings}=await import('./role-model-ui.mjs');
      await verifyRoleModelSettings(host.base,async()=>JSON.parse(await host.call('loadSettings',[])),screenshot);
      return;
    }
    for(const name of names)hosts.push(await open(path.join(temp,name)));
    for(const [i,h] of hosts.entries()){
      const name=names[i],settings=JSON.parse(await h.call('loadSettings',[]));
      const workspace=path.join(temp,name,'workspace');await fs.mkdir(workspace);
      await fs.writeFile(path.join(workspace,'Player.kt'),'data class Player(val '+name+'Score: Int)');
      Object.assign(settings,{assistantName:name,autoSpeak:false,opencodeEnabled:true,agentDirectories:[{projectId:'fixture',path:workspace,access:'read'}]});
      for (const role of Object.values(settings.roleModels)) {
        role.plugin='deepseek';
        role.deepseek={model:'fixture-model',baseUrl:'http://127.0.0.1:'+model.address().port+'/'+name+'/v1',key:'fixture-key'};
      }
      assert(await saveSettings(h.call.bind(h), settings));
      await h.call('voiceStart',['fixture-'+name]);
      assert(await hostCards(h).put('card-'+name, 'test', 'fixture body '+name));
    }
    await closeHosts();
    for(const name of names){
      const workflow=path.join(temp,name,'config','workflow');
      const policy=path.join(repo,'runtime/permissions/resources/workflow');
      const prompts=JSON.parse(await fs.readFile(path.join(repo,'plugin/skill/prompt-pack.json'),'utf8')).workflowPrompts;
      const files=[
        ...['tools.json','workspaces.json'].map(file=>[file,path.join(policy,file)]),
        ['skills/alphaxiv-research/SKILL.md',path.join(repo,'plugin/skill/alphaxiv-research/SKILL.md')],
        ...prompts.map(({name,source})=>['prompts/'+name+'.txt',path.join(repo,source)])
      ];
      const normalize=s=>s.replace(/\r\n/g,'\n');
      for(const [file,shipped] of files){
        assert.equal(normalize(await fs.readFile(path.join(workflow,file),'utf8')),normalize(await fs.readFile(shipped,'utf8')),file);
      }
      for(const role of ['assistant','plan','work','report']){
        await fs.appendFile(path.join(workflow,'prompts',role+'.txt'),'\nprofile-marker-'+name+'-'+role+'\n');
      }
      const target=path.join(workflow,'tools.json'), profilePolicy=JSON.parse(await fs.readFile(target,'utf8'));
      if(name===names[1])profilePolicy.assistant=[];
      await fs.writeFile(target,JSON.stringify(profilePolicy));
      if (name===names[0]) await fs.writeFile(path.join(workflow,'workspaces.json'),
        JSON.stringify({fixture:{denyTools:['mika_phone_reply']}}));
      const savedQuestions=new DatabaseSync(path.join(temp,name,'data','workspace-chiefs','work-orders.sqlite3'));
      try {
        savedQuestions.prepare('INSERT INTO super_question(id,project,root,prompt,choices,recipient) VALUES(?,?,?,?,?,?)')
          .run(randomUUID(),'','','待确认资料 '+name,'[]','super');
      }finally{savedQuestions.close();}
    }
    for(const name of names)hosts.push(await open(path.join(temp,name)));
    for(const [i,h] of hosts.entries()){
      const name=names[i],other=names[1-i];
      assert.equal(JSON.parse(await h.call('loadSettings',[])).assistantName,name);
      assert.equal(JSON.parse(await h.call('loadSettings',[])).roleModels.assistant.plugin,'deepseek');
      assert((await h.post('/chief/questions',{})).some(q=>q.text==='待确认资料 '+name && q.subject==='chat'));
      assert((await h.call('readCard',['card-'+name])).includes('fixture body '+name));
      assert.equal(await h.call('readCard',['card-'+other]),'');
      const events=JSON.parse(await h.call('personalLog',['*'])).entries;
      assert(events.some(e=>e.session==='fixture-'+name));assert(!events.some(e=>e.session==='fixture-'+other));
      await fs.access(path.join(temp,name,'config','settings-key.v1'));
      await assert.rejects(fs.access(path.join(temp,name,'config','settings.json')));
      const promptName='提示词/工作流/assistant';
      const promptCard=edit=>'<!doctype html><html><body><pre data-workflow-prompt="1">'+edit+' profile-marker-'+name+'-assistant</pre></body></html>';
      if(i===0)assert(await hostCards(h).put(promptName, '', promptCard('human-edit-one')));
      assert(await h.call('submitText',['fixture greeting']));
      await wait(async()=>JSON.parse(await h.call('loadHistory',[])).some(m=>m.role==='assistant' && m.content==='chat-'+name));
      if(i===0){
        assert(await hostCards(h).put(promptName, '', promptCard('human-edit-two')));
        assert(await h.call('submitText',['check live card edit']));
        await wait(async()=>JSON.parse(await h.call('loadHistory',[])).filter(m=>m.role==='assistant' && m.content==='chat-'+name).length>=2);
        assert(await hostCards(h).remove(promptName));
        assert(await h.call('submitText',['check assistant after card deletion']));
        await wait(async()=>JSON.parse(await h.call('loadHistory',[])).filter(m=>m.role==='assistant' && m.content==='chat-'+name).length>=3);
      }
      const submitted=await h.post('/assistant/submit',{project:'fixture',goal:'ticket-'+name,request:randomUUID(),files:[]});
      await wait(async()=>{const ticket=await h.post('/chief/detail',{project:'fixture',id:submitted.id});assert.notEqual(ticket.status,'paused',ticket.error);return ticket.status==='done';});
      assert.deepEqual([...witnessed[name]].sort(),['assistant','plan','report','work']);
      const db=new DatabaseSync(path.join(temp,name,'data','workspace-chiefs','tickets.sqlite3'),{readOnly:true});
      try{
        db.exec('PRAGMA busy_timeout=5000');
        const rows=db.prepare('SELECT body FROM ticket').all().map(r=>JSON.parse(r.body));
        const reads=db.prepare("SELECT actor,status,receipts FROM workspace_call WHERE ticket=? AND name='read' ORDER BY rowid").all(submitted.id);
        assert.deepEqual(reads.map(r=>[r.actor,r.status]),[['chief','ok'],['chief','ok']]);
        const [source]=JSON.parse(reads[1].receipts);
        assert.equal(source.kind,'source');
        assert.equal(source.revision,createHash('sha256').update('data class Player(val '+name+'Score: Int)').digest('hex'));
        assert.equal(source.ref,'workspace/source/version/'+source.revision+'/Player.kt');
        assert.deepEqual(rows.map(t=>[t.goal,t.nodes[0].output,t.result]),[['ticket-'+name,'staff-'+name,'completed-'+name]]);
      }finally{db.close();}
    }
    console.log('PASS both Chief work items independently browsed their own unattached source and recorded its exact revision');
    if (process.argv.includes('--project-sources')) return;
    console.log('PASS two hosts retained independent settings, cards and session logs across restart');
    console.log('PASS every shipped prompt, role and skill config was installed; actual Assistant, Chief and Staff requests used their own four prompt overrides, tool lists and SQLite records');
    console.log('PASS the next Assistant request reread the current card after edit and returned to the configured prompt after deletion');
    const historyDatabase=path.join(temp,names[1],'data','personal.sqlite3');
    const visibleHistory=await hosts[1].call('loadHistory',[]);
    const unblockHistory=blockWrite(historyDatabase,'DELETE','message');
    try{
      const failedClear=await hosts[1].call('clearHistory',[]);
      assert.equal(await hosts[1].call('loadHistory',[]),visibleHistory);
      assert.equal(failedClear,false);
    }finally{unblockHistory();}
    assert.equal(await hosts[1].call('clearHistory',[]),true);
    await closeHosts();
    for(const name of names)hosts.push(await open(path.join(temp,name)));
    assert.deepEqual(JSON.parse(await hosts[1].call('loadHistory',[])),[]);
    assert(JSON.parse(await hosts[0].call('loadHistory',[])).some(row=>row.content==='chat-first'));
    console.log('PASS a failed clear preserved history, and a successful clear survived restart in its own profile');
    const memoProfile=path.join(temp,'memo-write');
    const memoDatabase=path.join(memoProfile,'data','personal.sqlite3');
    const memo={id:1,uid:randomUUID(),text:'Storage fixture',due:null,part:null,done:false,createdAt:1};
    const memoHost=await open(memoProfile);
    hosts.push(memoHost);
    seedMemos(memoDatabase,[memo]);
    const unblockMemo=blockWrite(memoDatabase,'INSERT','memo');
    try{
      assert.equal(await memoHost.call('setMemoDone',[1,true]),false);
      assert.equal(JSON.parse(await memoHost.call('memoView',[])).undated[0].done,false);
    }finally{unblockMemo();}
    assert.equal(await memoHost.call('setMemoDone',[1,true]),true);
    await memoHost.close();
    const reopenedMemos=await open(memoProfile);
    hosts.push(reopenedMemos);
    assert.equal(JSON.parse(await reopenedMemos.call('memoView',[])).undated[0].done,true);
    console.log('PASS failed SQLite to-do completion preserved the record and retry survived restart');
    const reconfigure = path.join(temp,'reconfigure');
    const invalidSettings = path.join(reconfigure,'config','settings.json');
    const previousSnapshot = '{"assistantName":"previous-format"}\n';
    await fs.mkdir(path.dirname(invalidSettings),{recursive:true});
    await fs.writeFile(invalidSettings,previousSnapshot);
    await assert.rejects(open(reconfigure),/Host exited before startup/);
    assert.equal(await fs.readFile(invalidSettings,'utf8'),previousSnapshot);
    console.log('PASS old settings were rejected without being replaced or loaded as defaults');
    if (process.env.REDUCTION_ROLE_MODEL_SCREENSHOT) {
      const {verifyRoleModelSettings} = await import('./role-model-ui.mjs');
      const host = hosts[0];
      await verifyRoleModelSettings(host.base, async () => JSON.parse(await host.call('loadSettings', [])),
        process.env.REDUCTION_ROLE_MODEL_SCREENSHOT);
    }
  } finally{
    await closeHosts();model.closeAllConnections();await new Promise(resolve=>model.close(resolve));
    const target=await fs.realpath(temp),parent=await fs.realpath(os.tmpdir());
    if(path.dirname(target)===parent && path.basename(target).startsWith('reduction-storage-'))await fs.rm(target,{recursive:true,force:true});
  }
}
main().catch(e=>{console.error(e);process.exitCode=1;});
