import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {pathToFileURL,fileURLToPath} from 'node:url';
const root=path.dirname(fileURLToPath(import.meta.url));
const repository=fs.realpathSync(path.resolve(root,'../../../../..'));
assert(process.env.SUPERAGENT_POLICY_REFERENCE_ROOT,'SUPERAGENT_POLICY_REFERENCE_ROOT must name the external pinned source with its locked Zod dependency');
const referenceRoot=fs.realpathSync(process.env.SUPERAGENT_POLICY_REFERENCE_ROOT);
assert(!referenceRoot.toLowerCase().startsWith(repository.toLowerCase()+path.sep),'Upstream references must be outside the repository');
const lockPath=path.join(root,'policy-reference-lock.json');
const provenance=JSON.parse(fs.readFileSync(lockPath,'utf8'));
assert.equal(provenance.commit,'8c32a9dc5d72c033816c6a8110b37f40cf94fba4');
assert(Number(process.versions.node.split('.')[0])>=24);
assert(process.execArgv.includes('--experimental-transform-types'));
const verify=()=>{for(const file of [...provenance.sourceFiles,...provenance.zod.files])assert.equal(createHash('sha256').update(fs.readFileSync(path.join(referenceRoot,file.path))).digest('hex'),file.sha256,'Reference hash mismatch before/after import: '+file.path)};
verify();
const p=await import(pathToFileURL(path.join(referenceRoot,'src/policy.ts')).href);
const copy=x=>JSON.parse(JSON.stringify(x));
const fixture=(mode='auto',listed=true,grant='ignore',rule=true)=>({
 eval:{mode},policy:{rules:[{id:'copy',name:'Copy',enabled:rule,instruction:'Fix typos.'}],
 sources:{chat:{allowed:listed?[{id:'ALICE',name:'Alice'}]:[],admission:{room:{listedUnaddressed:grant==='explicit'?'inferred':grant,unlistedAddressed:grant,unlistedUnaddressed:grant==='explicit'?'inferred':grant}}}}}});
const scopes=[{listened:false,reason:'disabled'},{listened:true,observed:false,row:'room'},{listened:true,observed:true,row:'room'}];
const source=scope=>({scope:()=>copy(scope)});
const trigger=(human=true,actor='alice',addressed)=>({id:'trigger',source:'chat',threads:[{source:'chat',id:'main'}],actor:{source:'chat',id:actor},human,at:'2026-12-01T00:00:00.000Z',text:'Request',meta:{room:'room'},...(addressed?{addressed}:{})});
const thread=participation=>({key:'chat:main',ref:{source:'chat',id:'main'},createdAt:'2026-12-01T00:00:00.000Z',subscriptions:participation==='none'?[]:['ticket'],correlated:[],pending:[],meta:{},...(participation==='context'?{context:['ticket']}:{})});
const gates=[];
for(const mode of ['off','observe','auto'])for(const listed of [false,true])for(const grant of ['ignore','inferred','explicit'])for(const addressed of [undefined,'mention','direct'])for(const scope of scopes)for(const part of ['none','own','context']){
 const settings=fixture(mode,listed,grant);const t=trigger(true,'alice',addressed),th=thread(part);
 gates.push({id:'gate-'+gates.length,settings,scope,trigger:t,thread:th,tickets:[],expected:p.settingsPolicy(p.SettingsSchema.parse(settings),source(scope)).gate(t,th,[])});
}
for(const mode of ['off','observe','auto'])for(const bot of ['listed','unknown','senderless','malformed-list'])for(const addressed of [undefined,'mention'])for(const scope of scopes){
 const settings=fixture(mode,false,'inferred');settings.policy.sources.chat.bots=bot==='malformed-list'?[{id:'robot'},{id:12}]:[{id:'robot',name:'Robot'}];
 const t=trigger(false,bot==='senderless'?'':bot==='unknown'?'other':'robot',addressed),th=thread('own');
 gates.push({id:'machine-'+gates.length,settings,scope,trigger:t,thread:th,tickets:[],expected:p.settingsPolicy(p.SettingsSchema.parse(settings),source(scope)).gate(t,th,[])});
}
const mandates=[];
const origins=[['listedUnaddressed','inferred'],['unlistedAddressed','explicit'],['unlistedAddressed','inferred'],['unlistedUnaddressed','inferred']];
for(const [cell,strength] of origins)for(const listed of [false,true])for(const mode of ['off','observe','auto'])for(const rule of [false,true])for(const scope of scopes)for(const holds of [false,true]){
 const settings=fixture(mode,listed,holds?strength:'ignore',rule);
 const mandate={strength,policyVersion:'old',actor:{source:'chat',id:'alice'},scope:'Fix',basis:{via:'admission',source:'chat',scope:{room:'room'},cell,...(strength==='inferred'?{observation:{mode:'auto'},rules:['copy']}:{})}};
 mandates.push({id:'mandate-'+mandates.length,settings,scope,mandate,expected:p.settingsPolicy(p.SettingsSchema.parse(settings),source(scope)).revalidate(mandate)});
}
for(const via of ['followup','listed','addressed','bot'])for(const strength of ['explicit','inferred'])for(const mode of ['off','observe','auto'])for(const listed of [false,true])for(const scope of scopes){
 const settings=fixture(mode,listed,'inferred');settings.policy.sources.chat.bots=listed?[{id:'alice'}]:[];
 const mandate={strength,policyVersion:'old',actor:{source:'chat',id:'alice'},scope:'Fix',basis:{via,source:'chat',scope:{room:'room'},rules:['copy'],...(via==='listed'||via==='bot'?{observation:{mode:'auto'}}:{})}};
 mandates.push({id:'legacy-'+mandates.length,settings,scope,mandate,expected:p.settingsPolicy(p.SettingsSchema.parse(settings),source(scope)).revalidate(mandate)});
}
const schemas=[];
const valid=[{},fixture(),{eval:{mode:'off'},executor:{maxWorkers:16,directory:'/workspace',blockedCommands:['curl']}},
 {policy:{rules:[{id:'r',name:' Name ',enabled:true,instruction:' Fix '}],sources:{zeta:{foo:{'10':1,'2':2,alpha:'x'},bots:[{id:'robot'}]},alpha:{allowed:[]}}}},
 {policy:{rules:[],sources:{chat:{numbers:[-0,1e-7,1e-6,1e20,1e21,1e23,Number.MIN_VALUE,1.2345678901234567],escaped:'\u0000\ud800🔬/'}}}}];
const invalid=[{extra:1},{paused:'true'},{eval:null},{eval:{mode:'bogus'}},{eval:{timeoutSeconds:29}},{eval:{timeoutSeconds:601}},{eval:{timeoutSeconds:30.5}},
 {executor:{maxWorkers:0}},{executor:{maxWorkers:17}},{executor:{directory:'relative'}},{executor:{directory:'C:/work'}},{executor:{blockedCommands:['git']}},
 {executor:{blockedCommands:['..']}},{executor:{blockedCommands:['has space']}},{executor:{prepare:'x'.repeat(4001)}},{sources:{'Bad':{}}},{sources:{chat:{enabled:1}}},
 {sources:{chat:{config:[]}}},{policy:{rules:[{id:'r',name:'n',instruction:'i',enabled:true},{id:'r',name:'n',instruction:'i',enabled:true}]}},
 {policy:{sources:{chat:{allowed:[{id:''}]}}}},{policy:{sources:{chat:{allowed:[{id:'a',extra:true}]}}}},
 {policy:{sources:{chat:{admission:{room:{listedUnaddressed:'explicit'}}}}}},{policy:{sources:{chat:{admission:{room:{unknown:'ignore'}}}}}},
 {eval:{model:{provider:' p ',model:' m ',unknown:1}}},{executor:{model:{provider:'p',model:'m',reasoningEffort:null}}}];
for(const input of [...valid,...invalid]){
 const parsed=p.SettingsSchema.safeParse(input);
 schemas.push({id:'schema-'+schemas.length,input,valid:parsed.success,...(parsed.success?{expected:parsed.data,version:p.policyVersion(parsed.data)}:{})});
}
const assessments=[];
const standard={decision:'accept',rule_assessments:[{rule_id:'copy',reason:'Requested',matched:true}],direction:{implementation_requested:true,target_basis:'specified',requires_design_decision:false,evidence:'Asked for it'},title:'Fix',scope:'Only typo',reason:'Requested',intent_evidence:'Please fix',acknowledgement:'Fixing typo',worktree_name:'fix-typo'};
for(const mode of ['off','observe','auto'])for(const strength of ['explicit','inferred'])for(const variant of ['valid','ignored','unavailable','unsettled','blank-evidence','no-match','no-intent','duplicate','unknown','extra-direction','space-intent']){
 const settings=fixture(mode);const assessment=copy(standard);
 if(variant==='ignored')assessment.decision='ignore';if(variant==='unavailable')assessment.decision='unavailable';
 if(variant==='unsettled')assessment.direction.target_basis='undetermined';if(variant==='blank-evidence')assessment.direction.evidence='  ';
 if(variant==='no-match')assessment.rule_assessments[0].matched=false;if(variant==='no-intent')delete assessment.intent_evidence;
 if(variant==='duplicate')assessment.rule_assessments.push(copy(assessment.rule_assessments[0]));if(variant==='unknown')assessment.rule_assessments[0].rule_id='missing';
 if(variant==='extra-direction')assessment.direction.extra=true;if(variant==='space-intent')assessment.intent_evidence=' ';
 let expected,error;try{expected=p.assessmentOutcome(assessment,p.SettingsSchema.parse(settings),strength)}catch(e){error=e.message}
 assessments.push({id:'assessment-'+assessments.length,settings,strength,assessment,...(error?{error}:{expected})});
}
const ticket=mandate=>({id:'ticket',mandate});
const base=fixture('auto',true,'inferred');
const basis={via:'admission',source:'chat',scope:{room:'room'},cell:'listedUnaddressed',rules:['copy'],observation:{mode:'auto'}};
const effectCases=[];
for(const change of ['none','other-sender','remove-sender','disable-rule','delete-rule','changed-rule','mode-observe','weaker-cell','scope-off','mode-and-sender']){
 const old=copy(base),now=copy(base);const oldScope=scopes[2],newScope=change==='scope-off'?scopes[0]:scopes[2];
 if(change==='other-sender')now.policy.sources.chat.allowed.push({id:'Bob'});
 if(change==='remove-sender'||change==='mode-and-sender')now.policy.sources.chat.allowed=[];
 if(change==='disable-rule')now.policy.rules[0].enabled=false;if(change==='delete-rule')now.policy.rules=[];
 if(change==='changed-rule')now.policy.rules[0].instruction='Correct punctuation only.';
 if(change==='mode-observe'||change==='mode-and-sender')now.eval.mode='observe';
 if(change==='weaker-cell')now.policy.sources.chat.admission.room.listedUnaddressed='ignore';
 const mandate={strength:'inferred',policyVersion:'old',actor:{source:'chat',id:'alice'},scope:'Fix',basis};
 const parsedOld=p.SettingsSchema.parse(old),parsedNow=p.SettingsSchema.parse(now);
 const expected=Object.fromEntries(p.policyEffects([ticket(mandate)],parsedOld,parsedNow,s=>source(s===parsedOld?oldScope:newScope)));
 effectCases.push({id:change,old,now,oldScope,newScope,mandate,expected});
}
const result={schemaVersion:1,commit:provenance.commit,sourceFiles:provenance.sourceFiles,scope:'actual-pinned-upstream-policy',gates,mandates,schemas,assessments,effects:effectCases};
const destination=path.join(repository,'tests/plugin/harness/superagent/runtime/resources/superagent/policy-conformance.json');
verify();
const update=process.env.SUPERAGENT_UPDATE_GOLDEN==='1';
if(update)fs.writeFileSync(destination,JSON.stringify(result,null,2)+'\n');
else assert.deepEqual(JSON.parse(fs.readFileSync(destination,'utf8')),copy(result),'Actual upstream policy observations differ from the golden fixture');
const summary={status:update?'generated-from-actual-upstream':'matched-actual-upstream',referenceRoot,lockPath,sourceFiles:provenance.sourceFiles.length,zodFiles:provenance.zod.files.length,gates:gates.length,mandates:mandates.length,schemas:schemas.length,assessments:assessments.length,effects:effectCases.length,sha256:createHash('sha256').update(fs.readFileSync(destination)).digest('hex')};
if(process.env.SUPERAGENT_POLICY_REPORT_PATH)fs.writeFileSync(process.env.SUPERAGENT_POLICY_REPORT_PATH,JSON.stringify(summary,null,2));
console.log(JSON.stringify(summary));
