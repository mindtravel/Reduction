const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const assert = require('node:assert/strict');
const http = require('node:http');
const fs = require('node:fs/promises');
const path = require('node:path');
const {once} = require('node:events');
const {randomUUID} = require('node:crypto');
const {setTimeout: delay} = require('node:timers/promises');

module.exports = async function verifyPackages(profile, open) {
  const directory = path.join(profile, 'config', 'workflow');
  await fs.mkdir(directory,{recursive:true});
  await fs.writeFile(path.join(directory,'workspaces.json'),JSON.stringify({blocked:{denyTools:['calculator']}}));
  const projects = ['allowed','blocked'];
  for (const id of projects) await fs.mkdir(path.join(profile,id));
  const calls = [];
  let failure;
  const fixture = http.createServer(async (req,res) => {
    try {
      assert.equal(req.url,'/test/chat/completions');
      assert.equal(req.headers.authorization,'Bearer role-owned-key');
      let body = ''; for await (const bytes of req) body += bytes;
      const request = JSON.parse(body);
      assert.equal(request.model,'test-model');
      const tools = request.tools?.map(t => t.function.name) || [];
      const stage = tools.includes('submit_plan') ? 'plan' : tools.includes('submit_report') ? 'report' : '';
      assert(stage,'packaged Harness should own the node');
      calls.push(stage);
      const output = stage === 'plan' ? {nodes:[{title:'Compute',task:'Compute the requested sum',deps:[],
        deliverables:[{kind:'text',subject:'Sum'}]}]} : {summary:'Sum ready',report:'The sum is 42.'};
      const fn = {name:'submit_' + stage,arguments:JSON.stringify(output)};
      res.writeHead(200,{'Content-Type':'text/event-stream'});
      res.end('data: '+JSON.stringify({choices:[{index:0,delta:{tool_calls:[{index:0,id:'call',type:'function',function:fn}]},finish_reason:'tool_calls'}]})+'\n\ndata: [DONE]\n\n');
    } catch (e) { failure=e; res.writeHead(400); res.end('fixture request failed'); }
  });
  fixture.listen(0,'127.0.0.1'); await once(fixture,'listening');
  let host;
  try {
    host=await open(profile);
    const manage = body => host.post('/chief/tool-plugins',body);
    const manifest = (id,kind,provider) => ({apiVersion:1,id,version:1,kind,name:id,description:'fixture',provider});
    const model=manifest('ext-fixture-model','model',{adapter:'completions'});
    const tool=manifest('ext-fixture-text','tool',{tool:'ext_fixture_text',before:'sum=',after:'',operations:[{op:'trim'}]});
    const harness=manifest('ext-fixture-harness','harness',{steps:[
      {tool:'calculator',arguments:{expression:'40+2'}},
      {tool:'ext_fixture_text',arguments:{text:{input:'lastTool'}}}
    ],result:'lastTool'});
    for (const pkg of [model,tool,harness]) {
      const installed=await manage({action:'install',manifest:pkg});
      assert.equal(installed.plugins.find(p=>p.id===pkg.id).enabled,false);
      await manage({id:pkg.id,enabled:true});
    }
    const settings=JSON.parse(await host.call('loadSettings',[]));
    const api={baseUrl:'http://127.0.0.1:'+fixture.address().port+'/test',model:'test-model',key:'role-owned-key'};
    for (const role of ['chief','staff','assistant']) {
      settings.roleModels[role].plugin=model.id;
      settings.roleModels[role][model.id]=api;
    }
    settings.opencodeEnabled=true;
    settings.calculatorEnabled=true;
    settings.agentDirectories=projects.map(projectId=>({projectId,path:path.join(profile,projectId),writable:false}));
    assert.equal(await saveSettings(host.call.bind(host), settings),true);
    await host.close(); host=await open(profile);
    assert.equal(JSON.parse(await host.call('installedModelProviders',[]))[0].id,model.id);
    for (const project of projects) {
      const submit=await host.post('/assistant/submit',{project,goal:'Compute a numeric sum',request:randomUUID(),files:[]});
      let detail;
      for (let n=0;n<250;n++) {
        if (failure) throw failure;
        detail=await host.post('/chief/detail',{project,id:submit.id});
        if (!['queued','running'].includes(detail.status)) break;
        await delay(100);
      }
      const node=detail.nodes?.[0];
      assert.equal(node?.harness,harness.id,JSON.stringify(detail).slice(0,5000));
      assert.equal(node.harnessVersion,1);
      const receipt=detail.toolCalls.find(row=>row.tool==='calculator' || row.name==='calculator');
      assert(receipt && receipt.node===node.id,JSON.stringify(detail.toolCalls));
      if (project==='allowed') {
        assert.equal(detail.status,'done',JSON.stringify(detail).slice(0,5000));
        assert.equal(node.output,'sum=42');
        assert(detail.toolCalls.some(row=>row.node===node.id && (row.name==='ext_fixture_text' || row.tool==='ext_fixture_text')));
        assert.equal(node.staffResult.fulfilled.length,1);
      } else {
        assert.notEqual(detail.status,'done');
        assert.match(JSON.stringify(receipt),/permission|未启用/);
        assert.equal(node.staffResult.fulfilled.length,0);
        assert(!detail.toolCalls.some(row=>row.name==='ext_fixture_text' || row.tool==='ext_fixture_text'));
      }
    }
    assert(calls.includes('report') && calls.filter(s=>s==='plan').length===2);
    const updated=await manage({action:'update',manifest:{...harness,version:2}});
    assert.equal(updated.plugins.find(p=>p.id===harness.id).enabled,false);
    await manage({action:'uninstall',id:harness.id});
    await manage({id:model.id,enabled:false});
    assert.deepEqual(JSON.parse(await host.call('installedModelProviders',[])),[]);
    assert.equal(JSON.parse(await host.call('loadSettings',[])).roleModels.chief[model.id].key,api.key);
    console.log('PASS installed model transport, persisted role binding, Harness node output, authorized and denied tool receipts, package update/disable/uninstall');
  } finally {
    if (host) await host.close();
    fixture.closeAllConnections(); await new Promise(resolve=>fixture.close(resolve));
  }
};
