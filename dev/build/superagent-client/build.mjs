import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile,writeFile,mkdir,copyFile} from 'node:fs/promises';
import {readFileSync} from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {createRequire} from 'node:module';
import {build} from 'tsdown';
import {verifyUpstream} from './pin.mjs';

const here=path.dirname(fileURLToPath(import.meta.url));
const root=process.argv[3]?path.resolve(process.argv[3]):path.resolve(here,'../../..');
const buildSources=path.join(root,'dev/build/superagent-client');
const panel=path.join(root,'plugin/harness/superagent/panel/ui');
const upstream=path.join(panel,'upstream');
const output=path.resolve(process.argv[2]??path.join(root,'build/generated/superagent-panel'));
const require=createRequire(import.meta.url);
const digest=bytes=>createHash('sha256').update(bytes).digest('hex');
const slash=value=>value.replaceAll('\\','/');
const relative=value=>slash(path.relative(root,value));
const{pin,bytes:pinBytes}=await verifyUpstream(upstream);

// The only business-file overlay selects the host's role-specific default for display.
// Original files, all editing/rebase behavior, all entries and all API requests stay intact.
const replacements=new Map([
 ['src/client/settings-kit.tsx',[
  ["export function ModelField({ id, value, onChange }: { id: string; value: RoleModel; onChange: (next: RoleModel) => void }) {",
   "export function ModelField({ id, value, onChange, role }: { id: string; value: RoleModel; onChange: (next: RoleModel) => void; role: 'orchestrator' | 'worker' }) {"],
  ['const fallback = catalog?.default',"const fallback = roleDefault(catalog?.default, role)"]
 ]],
 ['src/client/eval.tsx', [['<ModelField id="dt-eval-model"','<ModelField role="orchestrator" id="dt-eval-model"']]],
 ['src/client/execution.tsx', [['<ModelField id="dt-worker-model"','<ModelField role="worker" id="dt-worker-model"']]]
]);
const overlays=new Map(),overlayRecords=[];
for(const [name,edits]of replacements){
  const filename=path.join(upstream,name),original=await readFile(filename,'utf8');let source=original;
  for(const [from,to]of edits){assert.equal(source.split(from).length,2,`Overlay requires exactly one match: ${name}`);source=source.replace(from,to);}
  if(name.endsWith('settings-kit.tsx'))source="import {roleDefault} from '@reduction/superagent-host-model';\n"+source;
  overlays.set(slash(filename),source);
  overlayRecords.push({path:name,originalSha256:digest(original),compiledSha256:digest(source),changes:edits});
}
const raw={name:'upstream-raw',
 resolveId:(source,importer)=>source.endsWith('?raw')&&importer?path.resolve(path.dirname(importer),source):undefined,
 load:id=>id.endsWith('?raw')?{code:`export default ${JSON.stringify(readFileSync(id.slice(0,-4),'utf8'))}`,moduleType:'js'}:undefined};
const display={name:'host-model-default-display',load:id=>{
 const code=overlays.get(slash(id));return code===undefined?undefined:{code,moduleType:'tsx'};
}};
const runtime={name:'pinned-react-runtime',resolveId:source=>/^(?:react|react-dom)(?:\/|$)/.test(source)?require.resolve(source):undefined};
const moduleRecords=new Map();
const audit={name:'record-shipped-source',generateBundle(_options,bundle){
 for(const item of Object.values(bundle))if(item.type==='chunk'){
  assert.equal(item.imports.length,0,'Panel bundle must not depend on an external loader or runtime chunk');
  assert.equal(item.dynamicImports.length,0,'Panel bundle must be self-contained');
  for(const id of Object.keys(item.modules))if(!id.startsWith('\0'))moduleRecords.set(id,true);
 }
}};
await mkdir(output,{recursive:true});
process.chdir(here);
await build({config:false,entry:{panel:path.join(panel,'host-entry.tsx')},outDir:output,format:'esm',platform:'browser',target:'es2022',
 tsconfig:path.join(upstream,'tsconfig.json'),dts:false,clean:false,sourcemap:true,minify:true,
 deps:{alwaysBundle:[/.*/]},alias:{'@reduction/superagent-host-model':path.join(panel,'host-model.ts')},
 define:{'process.env.NODE_ENV':'"production"'},plugins:[runtime,display,raw,audit],
 outputOptions:{entryFileNames:'panel.js',banner:'/*! DeepSeek SuperAgent client, MIT; React and React DOM, MIT. See LICENSES.txt. */',
  sourcemapPathTransform:source=>slash(source)}
});
const assets=['host.js','protocol.js','host.css','theme.css','frame.html'];
for(const name of assets)await copyFile(path.join(panel,name),path.join(output,name));
const licenseNames=['react','react-dom','scheduler'];
let licenses='DeepSeek SuperAgent\n\n'+await readFile(path.join(upstream,'LICENSE'),'utf8');
for(const name of licenseNames){
 const filename=name==='scheduler'?createRequire(require.resolve('react-dom')).resolve(name+'/package.json'):require.resolve(name+'/package.json');
 licenses+='\n\n'+name+'\n\n'+await readFile(path.join(path.dirname(filename),'LICENSE'),'utf8');
}
await writeFile(path.join(output,'LICENSES.txt'),licenses);
const modules=[];
for(const id of [...moduleRecords.keys()].sort()){
 const filename=id.endsWith('?raw')?id.slice(0,-4):id;
 modules.push({path:relative(filename)+(id.endsWith('?raw')?'?raw':''),sha256:digest(await readFile(filename)),overlay:overlays.has(slash(id))});
}
assert.ok(modules.some(item=>item.path.endsWith('/src/client/app.tsx')),'Original App missing from bundle');
assert.ok(modules.some(item=>item.path.endsWith('/src/client/draft.tsx')),'Original draft missing from bundle');
assert.ok(!modules.some(item=>item.path.endsWith('/src/client/index.tsx')),'DSH host entry must not be shipped');
const inputs=[];
for(const filename of ['.gitattributes','build.mjs','pin.mjs','package.json','pnpm-lock.yaml'].map(name=>path.join(buildSources,name)).concat(
 ['.gitattributes','host-entry.tsx','host-model.ts','host-transport.ts',...assets].map(name=>path.join(panel,name)))){
 inputs.push({path:relative(filename),sha256:digest(await readFile(filename))});
}
const outputs=[];
for(const name of ['panel.js','panel.js.map',...assets,'LICENSES.txt']){const bytes=await readFile(path.join(output,name));outputs.push({path:name,bytes:bytes.length,sha256:digest(bytes)});}
const manifest={schema:1,upstream:{commit:pin.commit,archive:pin.archive,pinSha256:digest(pinBytes),verifiedFiles:pin.files.length},
 toolchain:{node:process.version,packageManager:JSON.parse(await readFile(path.join(here,'package.json'),'utf8')).packageManager},
 overlays:overlayRecords,inputs,modules,outputs};
await writeFile(path.join(output,'build-manifest.json'),JSON.stringify(manifest,null,2)+'\n');
console.log(JSON.stringify({output,upstreamFiles:pin.files.length,modules:modules.length,outputs},null,2));
