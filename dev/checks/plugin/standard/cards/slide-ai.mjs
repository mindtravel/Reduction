import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
const {machine}=await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/cards/slide-ai.md',import.meta.url),
  {section:'改字请求',labels:{RW01:'申请改字',RW02:'轮询未完成',RW03:'收到候选文字',RW04:'拒绝无效结果',
    RW05:'取消等待',RW06:'取用后释放',RW07:'失败后释放'}});
const traces=JSON.parse(await readFile(process.argv[2],'utf8'));
console.log(machine.verifyCoverage(traces));
