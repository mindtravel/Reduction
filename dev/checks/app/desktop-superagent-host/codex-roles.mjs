import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine}=await readDocumentedMachine(
  new URL('../../../../docs/plugin/harness/codex-subscription.md',import.meta.url),
  {section:'请求状态',labels:{CR01:'请求角色推理',CR02:'拒绝不符环境或答复',CR03:'收到文字',
    CR04:'返回已声明工具',CR05:'取消请求'}});
console.log(machine.verifyCoverage(JSON.parse(await readFile(process.argv[2],'utf8'))));
