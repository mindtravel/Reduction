import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';

const {machine} = await readDocumentedMachine(new URL('../../../../docs/platform/windows/relay-supervisor.md', import.meta.url),
  {section:'受限手机检查更新',labels:{RUP01:'读取当前清单',RUP02:'获取完整安装包',RUP03:'续传差分包',
    RUP04:'拒绝额外命令和非更新路径',RUP05:'拒绝未授权读取',RUP06:'拒绝非当前文件和无效范围',RUP07:'拒绝异常桌面响应'}});
const script = fileURLToPath(new URL('../../../../platform/windows/public-sync/test_relay_update.py', import.meta.url));
const results = JSON.parse(execFileSync(process.env.PYTHON || 'python3',['-B',script],{encoding:'utf8'}));
console.log(machine.verifyCoverage(Object.entries(results).map(([event,state])=>[{event,state}])));
