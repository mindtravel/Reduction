import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {repositoryRoot} from '../../support/repository.cjs';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
const root=repositoryRoot(import.meta.url);
const {machine}=await readDocumentedMachine(join(root,'docs/plugin/harness/card-delivery-check.md'),{
  section:'核对结果',labels:{CEK01:'论文只有文字卡',CEK02:'演示只有文字卡',CEK03:'未声明要求的卡片',CEK04:'普通卡片',
    CEK05:'双语页与原件对应',CEK06:'演示画面含可编辑文字',CEK07:'原件或译文损坏',CEK08:'缺少可用画面或可编辑文字',
    CEK09:'指定 PaperHelper 中英标注',CEK10:'随演示原件要求卡内直接编辑'}
});
const traces=[];
for(const module of ['app/desktop-superagent-host','plugin/standard/cards/tools']){
  const rows=JSON.parse(await readFile(join(root,module,'build/card-delivery.json'),'utf8'));
  for(const {event,accepted} of rows)traces.push([{event,state:accepted?'Accepted':'Missing'}]);
}
console.log(machine.verifyCoverage(traces));
