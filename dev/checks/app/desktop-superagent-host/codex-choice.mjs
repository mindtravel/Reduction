import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const {machine}=await readDocumentedMachine(new URL('../../../../docs/plugin/harness/codex-subscription.md',import.meta.url),
  {section:'选定模型和查看状态',labels:{CM01:'创建指定模型的线程',CM02:'返回另一模型',CM03:'没有回传模型'}});
const file=new URL('../../../../app/desktop-superagent-host/build/codex-choice.json',import.meta.url);
console.log(machine.verifyCoverage(JSON.parse(await readFile(file,'utf8'))));
