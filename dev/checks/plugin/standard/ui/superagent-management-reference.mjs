import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import vm from 'node:vm';
import {createRequire} from 'node:module';
import {createHash} from 'node:crypto';
import {repositoryRoot} from '../../../support/repository.cjs';
import {createDraft,merge3,draftReducer} from '../../../../../plugin/standard/tasks/ui/workspace/superagent-management-draft.js';
import {lineDiff} from '../../../../../plugin/standard/tasks/ui/workspace/superagent-management-fields.js';

const root=repositoryRoot(import.meta.url),args=process.argv.slice(2),option=name=>args[args.indexOf(name)+1];
assert(args.includes('--upstream')&&args.includes('--evidence'),'Use --upstream <pinned archive> --evidence <new directory>');
const upstream=path.resolve(option('--upstream')),out=path.resolve(option('--evidence'));
await fs.mkdir(path.dirname(out),{recursive:true});
await fs.mkdir(out,{recursive:false});
const sha=value=>createHash('sha256').update(value).digest('hex'),lock=JSON.parse(await fs.readFile(path.join(root,'tests/plugin/harness/superagent/core/reference-lock.json'),'utf8'));
assert.equal(sha(await fs.readFile(path.join(upstream,'src/core/index.ts'))),lock.files.find(file=>file.path==='src/core/index.ts').sha256,'Pinned archive core entry differs');
const filename=path.join(upstream,'src/client/draft.tsx'),source=await fs.readFile(filename,'utf8');
const require=createRequire(path.join(root,'dev/docs-site/package.json')),babel=require('@babel/core');
const ast=babel.parseSync(source,{filename,configFile:false,babelrc:false,parserOpts:{plugins:['typescript','jsx']}});
const selected=new Set(['same','isRecord','LIST_KEYS','named','FAILURES','merge3','mergeList','draftReducer']);
// Evaluate the actual pinned pure declarations. No rewritten expected reducer or DOM replacement.
ast.program.body=ast.program.body.filter(node=>{
 const value=node.type==='ExportNamedDeclaration'?node.declaration:node;
 return value?.type==='FunctionDeclaration'?selected.has(value.id.name):value?.type==='VariableDeclaration'&&value.declarations.every(item=>selected.has(item.id.name));
});
const transformed=babel.transformFromAstSync(ast,source,{filename,configFile:false,babelrc:false,plugins:[
 [require('@babel/plugin-transform-typescript'),{isTSX:true}],require('@babel/plugin-transform-modules-commonjs')]}).code;
await fs.writeFile(path.join(out,'pinned-draft-pure.cjs'),transformed);
const exports={},context={exports,module:{exports}};vm.runInNewContext(transformed,context,{filename:'pinned-draft-pure.cjs'});
const reference=context.exports,clone=value=>JSON.parse(JSON.stringify(value));
const memory=()=>{const entries=new Map();return {getItem:key=>entries.get(key)??null,setItem:(key,value)=>entries.set(key,value),removeItem:key=>entries.delete(key)};};
const cases=[];
function projection(state,saved,revision){return clone({value:state.sent?.value??state.draft?.value??saved,revision:state.draft?.revision??revision,
 dirty:!!state.draft,busy:['saving','awaitingRevision'].includes(state.phase),canSubmit:state.phase==='editing'&&!!state.draft,conflicts:state.notice?.kind==='conflict'?state.notice.paths:[]});}
function nativeProjection(draft){const state=draft.state;return clone({value:state.value,revision:state.revision,dirty:state.dirty,busy:state.busy,canSubmit:state.phase==='editing'&&state.dirty,conflicts:state.conflicts});}
function run(name,base,mine,theirs,events=[]){
 let saved=base,version=1,state={phase:'clean'};
 state=reference.draftReducer(state,{type:'edit',value:mine,saved,revision:version});
 const actual=createDraft(name,base,version,memory());actual.edit(mine);
 if(theirs){saved=theirs;version=2;state=reference.draftReducer(state,{type:'revisionArrived',saved,revision:version});actual.receive(saved,version);}
 for(const event of events){
  state=reference.draftReducer(state,event);
  if(event.type==='submit')actual.begin();
  if(event.type==='refused')actual.fail(event.notice.error);
 }
 const expected=projection(state,saved,version),observed=nativeProjection(actual);
 cases.push({name,expected,observed,pass:JSON.stringify(expected)===JSON.stringify(observed)});
}
run('disjoint-field-rebase',{prepare:'old',maxWorkers:'3'},{prepare:'mine',maxWorkers:'3'},{prepare:'old',maxWorkers:'4'});
run('conflict-remains-submittable-with-notice',{prepare:'old'},{prepare:'mine'},{prepare:'theirs'});
run('failed-save-keeps-original-input',{prepare:'old'},{prepare:'printf "raw text"'},null,[{type:'submit'},{type:'refused',notice:{kind:'failed',error:'read unavailable'}}]);
{
 const base={rules:[{id:'one',text:'old'},{id:'two',text:'same'}]},mine={rules:[{id:'one',text:'mine'},{id:'two',text:'same'},{id:'three',text:'new'}]},theirs={rules:[{id:'two',text:'remote'}]},expectedConflicts=[],actualConflicts=[];
 const expected=clone({value:reference.merge3(base,mine,theirs,expectedConflicts),conflicts:expectedConflicts}),observed=clone({value:merge3(base,mine,theirs,actualConflicts),conflicts:actualConflicts});
 cases.push({name:'keyed-removal-versus-edit',expected,observed,pass:JSON.stringify(expected)===JSON.stringify(observed)});
}
const localFile='plugin/standard/tasks/ui/workspace/superagent-management-draft.js';
const sequences=[
 [{type:'revisionArrived',saved:{text:'old'},revision:1},{type:'edit',value:{text:'mine'},saved:{text:'old'},revision:1},
  {type:'revisionArrived',saved:{text:'theirs'},revision:2},{type:'submit'},
  {type:'refused',notice:{kind:'failed',error:'failed'}},{type:'edit',value:{text:'theirs'},saved:{text:'theirs'},revision:2}],
 [{type:'revisionArrived',saved:{text:'old'},revision:1},{type:'edit',value:{text:'mine'},saved:{text:'old'},revision:1},{type:'submit'},
  {type:'edit',value:{text:'ignored'},saved:{text:'old'},revision:1},{type:'discard'},{type:'saved',revision:2,restarting:true},
  {type:'revisionArrived',saved:{text:'old'},revision:1},{type:'refused',notice:{kind:'failed',error:'read unavailable'}},
  {type:'revisionArrived',saved:{text:'newest'},revision:3}],
 [{type:'revisionArrived',saved:{raw:'curl wget'},revision:1},{type:'edit',value:{raw:'curl, wget'},saved:{raw:'curl wget'},revision:1},
  {type:'submit'},{type:'saved',revision:1,restarting:false},{type:'revisionArrived',saved:{raw:'curl wget'},revision:1}]
];
for(const [index,actions]of sequences.entries()){
 let expected={phase:'clean'},observed={phase:'clean'};
 for(const [step,action]of actions.entries()){
  expected=reference.draftReducer(expected,clone(action));observed=draftReducer(observed,clone(action));
  cases.push({name:'reducer-sequence-'+index+'-step-'+step,action,expected:clone(expected),observed:clone(observed),pass:JSON.stringify(expected)===JSON.stringify(observed)});
 }
}
const promptSource=await fs.readFile(path.join(upstream,'src/client/prompt-config.ts'),'utf8');
const promptAst=babel.parseSync(promptSource,{filename:'prompt-config.ts',configFile:false,babelrc:false,parserOpts:{plugins:['typescript']}});
promptAst.program.body=promptAst.program.body.filter(node=>node.type==='ExportNamedDeclaration'&&node.declaration?.id?.name==='lineDiff');
const promptPure=babel.transformFromAstSync(promptAst,promptSource,{filename:'prompt-config.ts',configFile:false,babelrc:false,plugins:[require('@babel/plugin-transform-typescript'),require('@babel/plugin-transform-modules-commonjs')]}).code;
await fs.writeFile(path.join(out,'pinned-line-diff.cjs'),promptPure);const promptExports={};vm.runInNewContext(promptPure,{exports:promptExports,module:{exports:promptExports}});
for(const [index,[before,after]]of [['a\nb\nc','a\nx\nc'],['一\n二\n三\n四\n五\n六','一\n二\n三\n四\n五\n六'],['<script>literal</script>','<img src=x>\n中文😀']].entries()){
 const expected=clone(promptExports.lineDiff(before,after)),observed=lineDiff(before,after);cases.push({name:'line-diff-'+index,expected,observed,pass:JSON.stringify(expected)===JSON.stringify(observed)});
}
const result={status:cases.every(row=>row.pass)?'PASS':'DIFFERENCE',commit:lock.commit,archiveCoreEntryVerified:true,reference:filename,
 referenceSha256:sha(source),evaluatedSha256:sha(transformed),promptReferenceSha256:sha(promptSource),localFile,localSha256:sha(await fs.readFile(path.join(root,localFile))),compiler:require('@babel/core/package.json').version,cases};
await fs.writeFile(path.join(out,'result.json'),JSON.stringify(result,null,2)+'\n');
console.log(JSON.stringify({status:result.status,out,cases:cases.map(({name,pass})=>({name,pass}))},null,2));
if(result.status!=='PASS')process.exitCode=1;
