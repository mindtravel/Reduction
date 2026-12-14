import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const root = new URL('../../../../../',import.meta.url);
const {machine} = await readDocumentedMachine(new URL('docs/plugin/tool/mcp.md',root), {
  section:'语音选工具', labels:{
    V01:'插件已安装且本机有工具',V02:'插件尚未安装',V03:'同组调用得到正文',
    V04:'保留的工具已撤权',V05:'服务未连接'
  }
});
const receipt = await readFile(process.argv[2] || new URL(
  'app/desktop-host/build/test-results/test/TEST-com.mindtravel.reduction.app.desktophost.host.DesktopMcpTest.xml',root),'utf8');
if (!receipt.includes('failures="0"') || !receipt.includes('MCP_TRACE')) throw Error('Missing passing desktop MCP test');
const states = Object.fromEntries([...receipt.matchAll(/(V\d+)=(\w+)/g)].map(([,id,state])=>[id,state]));
const step = event => ({event,state:states[event]});
machine.verifyCoverage([['V02'],['V01','V03'],['V01','V04'],['V01','V05']].map(trace=>trace.map(step)));
console.log('V01–V05 passed');
