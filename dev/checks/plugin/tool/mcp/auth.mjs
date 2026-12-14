import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import assert from 'node:assert/strict';
const root = new URL('../../../../../', import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp-auth.md',root),{
  section:'认证状态机', labels:{
    AU01:'无需登录或已验证',AU02:'确认未登录或已过期',AU03:'服务不可用或状态不明',
    AU04:'前台本人发起登录',AU05:'后台提示或本轮已取消过',AU06:'窗口启动失败',
    AU07:'同一连接加入等待',AU08:'收到本次完成信号',AU09:'取消超时或撤权',
    AU10:'身份范围和代次一致',AU11:'换号撤权或回调过时',AU12:'无法验证',AU13:'仍需要本人授权'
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
console.log('AU01–AU13 verified');
