import {stat} from 'node:fs/promises';
import path from 'node:path';

// Historical source documents remain byte-for-byte unchanged. Only these six
// document/target pairs follow the reviewed source moves in generated pages.
const historicalTargets = new Map([
  ["docs/dev/verification/card-delivery-links.md", new Map([
    ["platform/windows/test/CardReadReferenceContract.kt", "platform/windows/test/integration/cards/CardReadReferenceContract.kt"],
    ["plugin/harness/agent-company/jvm/src/CardDeliveries.kt", "plugin/harness/agent-company/jvm/src/cards/CardDeliveries.kt"],
    ["plugin/harness/agent-company/jvm/src/ChiefOffice.kt", "plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt"],
    ["plugin/harness/agent-company/jvm/src/ChiefTickets.kt", "plugin/harness/agent-company/jvm/src/chief/ChiefTickets.kt"]
  ])],
  ["docs/dev/verification/card-state-review.md", new Map([
    ["plugin/harness/agent-company/jvm/src/CardTool.kt", "plugin/harness/agent-company/jvm/src/cards/CardTool.kt"],
    ["plugin/harness/agent-company/jvm/src/ChiefOffice.kt", "plugin/harness/agent-company/jvm/src/chief/ChiefOffice.kt"]
  ])]
]);
const slash=value=>value.split(path.sep).join('/');

/** Resolve a repository link; absent targets still return null for the normal broken-link gate. */
export async function sourceLinkTarget(raw,file,root) {
  const [,location,suffix]=/^([^?#]+)([\s\S]*)$/.exec(raw),decoded=decodeURIComponent(location);
  let target=decoded.startsWith('/')?path.resolve(root,'.'+decoded):path.resolve(path.dirname(file),decoded);
  let relative=slash(path.relative(root,target));
  if(relative==='..'||relative.startsWith('../')||path.isAbsolute(relative))throw Error('Link leaves repository: '+raw);
  const mapped=historicalTargets.get(slash(path.relative(root,file)))?.get(relative);
  if(mapped!==undefined){relative=mapped;target=path.resolve(root,mapped);}
  const info=await stat(target).catch(error=>{
    if(!['ENOENT','ENOTDIR'].includes(error.code))throw error;
    return null;
  });
  return {target,relative,suffix,info};
}
