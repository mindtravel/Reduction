import assert from 'node:assert/strict';
import {test} from 'node:test';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {repositoryRoot} from '../../../../../dev/checks/support/repository.cjs';
import {verifyUpstream} from '../../../../../dev/build/superagent-client/pin.mjs';
const root=repositoryRoot(import.meta.url),source=path.join(root,'plugin/harness/superagent/panel/ui/upstream');
const hash=bytes=>createHash('sha256').update(bytes).digest('hex');

test('fixed source verifies and rejects changed source, changed pin, and missing source',async()=>{
 const{pin}=await verifyUpstream(source);assert.equal(pin.files.length,116);
 const temporary=await fs.mkdtemp(path.join(os.tmpdir(),'superagent-pin-'));
 await fs.cp(source,temporary,{recursive:true});
 const filename=path.join(temporary,'src/client/app.tsx'),original=await fs.readFile(filename);
 await fs.appendFile(filename,'\n// changed');await assert.rejects(verifyUpstream(temporary),/Pinned upstream changed: src\/client\/app.tsx/);
 const altered=structuredClone(pin);altered.files.find(item=>item.path==='src/client/app.tsx').sha256=hash(await fs.readFile(filename));
 await fs.writeFile(path.join(temporary,'upstream-pin.json'),JSON.stringify(altered));await assert.rejects(verifyUpstream(temporary),/Upstream source pin changed/);
 await fs.copyFile(path.join(source,'upstream-pin.json'),path.join(temporary,'upstream-pin.json'));await fs.rename(filename,filename+'.missing');await assert.rejects(verifyUpstream(temporary),/ENOENT/);
 // The test owns this newly created temporary directory; no production source is changed.
 assert.equal(path.dirname(temporary),path.resolve(os.tmpdir()));await fs.rm(temporary,{recursive:true});
 assert.equal(hash(await fs.readFile(path.join(source,'src/client/app.tsx'))),hash(original));
});

test('two actual builds have identical bytes and contain original App with bundled runtime',async()=>{
 const temporary=await fs.mkdtemp(path.join(os.tmpdir(),'superagent-bundle-'));
 const run=()=>execFileSync(process.execPath,[path.join(root,'dev/build/superagent-client/build.mjs'),temporary],{cwd:root,stdio:'pipe'});
 run();const first=await fs.readFile(path.join(temporary,'build-manifest.json'));
 run();assert.deepEqual(await fs.readFile(path.join(temporary,'build-manifest.json')),first);
 const manifest=JSON.parse(first);
 for(const item of manifest.outputs)assert.equal(hash(await fs.readFile(path.join(temporary,item.path))),item.sha256,item.path);
 for(const name of['app.tsx','draft.tsx','api.ts','locales.ts','client.css?raw'])assert(manifest.modules.some(item=>item.path.endsWith('/src/client/'+name)),name);
 assert.equal(manifest.modules.filter(item=>item.overlay).length,3);
 assert(!manifest.modules.some(item=>item.path.endsWith('/src/client/index.tsx')));
 const text=await fs.readFile(path.join(temporary,'panel.js'),'utf8');assert(!text.includes('__ModuleLoader__'));
 assert.equal(path.dirname(temporary),path.resolve(os.tmpdir()));await fs.rm(temporary,{recursive:true});
});
