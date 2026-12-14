import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {repositoryRoot} from '../../support/repository.cjs';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const root=repositoryRoot(import.meta.url);
const {machine}=await readDocumentedMachine(new URL('../../../../docs/plugin/harness/superagent-delivery.md',import.meta.url),
  {section:'任务里的成品入口',labels:{CL01:'没有完成报告',CL02:'成品通过核验',CL03:'重读同一报告',CL04:'原件已删除或授权收回'}});
const [waiting,...ready]=JSON.parse(await readFile(root+'/app/desktop-superagent-host/build/task-card-links.json','utf8'));
assert.equal(waiting.event,'CL01');
assert.equal(waiting.state,'Hidden');
assert.equal(ready.length,3);
console.log(machine.verifyCoverage([[waiting],ready]));
