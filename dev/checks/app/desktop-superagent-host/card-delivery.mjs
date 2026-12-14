import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {repositoryRoot} from '../../support/repository.cjs';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const root=repositoryRoot(import.meta.url);
const {machine}=await readDocumentedMachine(join(root,'docs/plugin/harness/card-delivery-check.md'),{
  section:'核对结果',labels:{CEK01:'声明演示却只交普通卡',CEK02:'未声明时普通卡通过',
    CEK03:'原话提到中英对照但未声明',CEK04:'清单里的卡不存在',CEK05:'声明演示并交合格演示',
    CEK06:'声明演示但缺画面或文字',CEK07:'声明中英对照并交合格双语页',
    CEK08:'声明中英对照但版面损坏',CEK09:'单页演示也符合格式'}
});
const traces=[];
for(const module of ['app/desktop-superagent-host','plugin/standard/cards/format']){
  const rows=JSON.parse(await readFile(join(root,module,'build/card-delivery.json'),'utf8'));
  for(const {event,accepted} of rows)traces.push([{event,state:accepted?'Accepted':'Missing'}]);
}
console.log(machine.verifyCoverage(traces));
