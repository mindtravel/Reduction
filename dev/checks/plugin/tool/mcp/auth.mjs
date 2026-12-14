import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import assert from 'node:assert/strict';
const root = new URL('../../../../../', import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp-auth.md',root),{
  section:'认证状态机', labels:{
    AU01:'服务报告已登录且连接正常',AU02:'服务报告需要本人登录',AU03:'服务报告离线或状态不明',
    AU04:'前台本人发起登录',AU05:'后台请求或本轮已发起过',AU06:'同一连接加入等待',
    AU07:'服务完成登录并核验通过',AU08:'登录启动失败或核验失败',AU09:'取消、超时、撤权或仍需本人授权'
  }
});
const report=await readFile(new URL('app/desktop-host/build/test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.McpAccountsTest.xml',root),'utf8');
assert.match(report,/failures="0"/);
const traces=[...report.matchAll(/AUTH_TRACE ([A-Za-z0-9= ]+)/g)].map(([,line])=>line.trim().split(' ').map(pair=>{
  const [event,state]=pair.split('=');
  return {event,state};
}));
machine.verifyCoverage(traces);
assert.throws(()=>machine.verifyTrace([{event:'AU01',state:'Fault'}]),/AU01/);
console.log('AU01–AU09 verified');
