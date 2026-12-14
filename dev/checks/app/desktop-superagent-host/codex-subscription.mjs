import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const {machine} = await readDocumentedMachine(
  new URL('../../../../docs/plugin/harness/codex-subscription.md', import.meta.url),
  {section:'登录检查', labels:{CS01:'请求检查',CS02:'确认订阅登录',CS03:'尚未登录',CS04:'其他登录方式',CS05:'检查失败'}});
const events = {Ready:'CS02',SignedOut:'CS03',WrongAuth:'CS04',Unavailable:'CS05'};
const states = JSON.parse(await readFile(process.argv[2], 'utf8'));
console.log(machine.verifyCoverage(states.map(state => [
  {event:'CS01',state:'Checking'}, {event:events[state],state}
])));
