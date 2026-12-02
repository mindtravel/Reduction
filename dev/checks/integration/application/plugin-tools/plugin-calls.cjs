const {saveSettings} = require('../../../support/desktop/settings-fixture.cjs');
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {randomUUID} = require('node:crypto');
const fs = require('node:fs/promises');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');

// Reuse the fixed-version paper named in the historical personal workspace acceptance case.
module.exports = async function verifyCalls(host, profile, java, lib) {
  const toggle = (id,enabled)=>host.post('/chief/tool-plugins',{id,enabled});
  const config = path.join(profile,'config');
  const folder = path.join(profile,'paper');
  await fs.mkdir(folder,{recursive:true});
  const settings = JSON.parse(await host.call('loadSettings',[]));
  settings.opencodeEnabled = true;
  settings.agentDirectories = [{path:folder,projectId:'paper',writable:false}];
  assert(await saveSettings(host.call.bind(host), settings));
  const request = {project:'paper',goal:'获取 Attention Is All You Need 的原文 PDF',arxivId:'1706.03762v7',files:[]};
  await toggle('arxiv',false);
  await assert.rejects(host.post('/assistant/submit',{...request,request:randomUUID()}));
  assert.equal((await host.post('/chief/list',{project:'paper'})).length,0);

  const mcp = (enabled) => {
    const methods = [{id:1,method:'tools/list'}];
    if (!enabled) methods.push({id:2,method:'tools/call',params:{name:'zhihu_cli',arguments:{action:'status'}}});
    const output = execFileSync(java,['-cp',path.join(lib,'*'),
      'com.mindtravel.reduction.app.desktop.integrations.ZhihuStaffMcp',config],{
      input:methods.map(m=>JSON.stringify({jsonrpc:'2.0',...m})).join('\n')+'\n',encoding:'utf8',
      windowsHide:true,timeout:20000
    }).split(/\r?\n/).filter(line=>line.startsWith('{')).map(line=>JSON.parse(line));
    assert.deepEqual(output[0].result.tools.map(t=>t.name),enabled?['zhihu_cli']:[]);
    if (!enabled) assert(output[1].error);
  };
  await toggle('zhihu',false); mcp(false);
  await toggle('zhihu',true); mcp(true);
  await toggle('arxiv',true);
  const {id} = await host.post('/assistant/submit',{...request,request:randomUUID()});
  const deadline = Date.now()+125000;
  let ticket;
  do {
    ticket=await host.post('/chief/detail',{project:'paper',id});
    if(['done','paused','cancelled'].includes(ticket.status)) break;
    await delay(250);
  } while(Date.now()<deadline);
  assert.equal(ticket.status,'done',ticket.error || ticket.phase);
  const receipt=ticket.toolCalls.find(c=>c.tool==='arxiv_pdf' && c.status==='ok')?.receipts.find(r=>r.kind==='pdf');
  assert(receipt && receipt.ref===request.arxivId && /^[a-f0-9]{64}$/.test(receipt.revision));
  console.log('PASS disabled arXiv refused the old paper before enqueue, enabled fetched '+receipt.ref+' SHA-256 '+receipt.revision+
    '; disabled Zhihu rejected a real MCP call and disappeared from tools/list, enabled advertised it again');
};
