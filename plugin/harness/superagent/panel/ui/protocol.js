export const PANEL_PROTOCOL='reduction-superagent-panel-v1';
export const API_PREFIX='/orchestrator/api/';
const routes=[
 ['GET',/^state$/],['GET',/^overview$/],['GET',/^search$/],['GET',/^sources$/],['GET',/^settings$/],
 ['POST',/^sources\/[^/]+\/labels$/],['GET',/^threads$/],['GET',/^threads\/[^/]+$/],['POST',/^threads\/[^/]+\/unsubscribe$/],
 ['POST',/^triggers\/[^/]+\/requeue$/],['GET',/^decisions$/],['POST',/^decisions\/[^/]+\/dismiss$/],
 ['GET',/^tickets$/],['GET',/^tickets\/[^/]+$/],['POST',/^tickets\/[^/]+\/(?:retry|stop)$/],['POST',/^executor\/pause$/],
 ['PUT',/^settings\/[^/]+$/],['GET',/^policy\/history$/],['POST',/^policy-sync\/[^/]+$/],['POST',/^setup\/check$/],
 ['GET',/^models$/],['GET',/^prompts$/],['PUT',/^prompts$/],['POST',/^prompts\/preview$/]
];
export function validateRequest(value){
 if(!value||typeof value!=='object'||!['GET','POST','PUT'].includes(value.method)||typeof value.path!=='string')throw Error('Invalid panel request');
 if(Object.keys(value).some(key=>!['method','path','body'].includes(key))||value.body!==undefined&&typeof value.body!=='string')throw Error('Invalid panel request fields');
 if(value.path.startsWith('/')||value.path.includes('\\')||value.path.includes('#')||/[\u0000-\u001f\u007f]/.test(value.path))throw Error('Invalid panel path');
 const pathname=value.path.split('?')[0];
 for(const part of pathname.split('/')){const decoded=decodeURIComponent(part);if(!decoded||decoded==='.'||decoded==='..')throw Error('Invalid panel path segment');}
 if(!routes.some(([method,pattern])=>method===value.method&&pattern.test(pathname)))throw Error('Unsupported panel method or path');
 if(value.method==='GET'&&value.body!==undefined)throw Error('GET panel requests cannot carry a body');
 return value;
}
export function validateReply(value,scope){
 if(!value||value.workspaceId!==scope.workspaceId||value.workspaceBinding!==scope.workspaceBinding)throw Error('Panel reply belongs to a different workspace authority');
 if(!Number.isInteger(value.status)||value.status<200||value.status>599||typeof value.body!=='string')throw Error('Invalid panel response');
 return value;
}
