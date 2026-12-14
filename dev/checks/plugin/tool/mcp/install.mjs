import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root = new URL('../../../../../', import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md',root),{
  section:'在设置里安装', labels:{
    I01:'点击安装', I02:'安装完成回执成功', I03:'缺少 Node.js 或 npm',
    I04:'下载或安装失败', I05:'重试安装'
  }
});
const xml = await readFile(new URL(
  'app/desktop-host/build/test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.McpInstallTest.xml',root),'utf8');
assert.match(xml,/failures="0"/);
const traces=[...xml.matchAll(/INSTALL_TRACE ([A-Za-z0-9= ]+)/g)].map(([,line])=>
  line.trim().split(' ').map(pair=>{
    const [event,state]=pair.split('=');
    return {event,state};
  }));
machine.verifyCoverage(traces);
assert.throws(()=>machine.verifyTrace([{event:'I03',state:'Installed'}]),/I03/);
const script = await readFile(new URL('plugin/tool/mcp/install.ps1',root),'utf8');
assert.ok(!/\bwsl(?:\.exe)?\b/i.test(script),'install.ps1 must not fall back to WSL');
assert.ok(!/\[string\]\$Home\b/i.test(script),'install.ps1 must not bind the read-only Windows PowerShell $HOME variable');
assert.ok(!/\b1>&2\b/.test(script),'install.ps1 must parse under Windows PowerShell 5.1');
const catalog = JSON.parse(await readFile(new URL(
  'plugin/standard/ui/resources/plugins/tool-catalog.json',root),'utf8'));
assert.ok(catalog.every(item => !Object.hasOwn(item,'optIn')),'catalog keeps no per-plugin opt-in switch');
console.log('I01–I05 passed');
