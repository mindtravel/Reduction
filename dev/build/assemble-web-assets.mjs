import assert from 'node:assert/strict';
import {readFile,writeFile,mkdir,readdir,lstat,realpath} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const defaultRoot=fileURLToPath(new URL('../../',import.meta.url));
const defaultManifest='dev/build/web-layout.json';
const includePattern=/<!-- reduction:include ([a-z][a-z0-9.-]*) -->/g;

function relativeName(value,label){
  assert.equal(typeof value,'string',label+' must be a string');
  assert(value.length>0&&!value.includes('\\')&&!value.includes(':')&&!value.includes('\0')&&
    !value.includes('?')&&!value.includes('#')&&!value.startsWith('/')&&
    value.split('/').every(part=>part!==''&&part!=='.'&&part!=='..'),label+' must be a canonical relative path: '+value);
  return value;
}
async function sourceBytes(root,source){
  relativeName(source,'Source');
  const filename=await realpath(path.join(root,source));
  assert(filename.startsWith(root+path.sep),'Source escapes repository: '+source);
  assert((await lstat(filename)).isFile(),'Source is not a regular file: '+source);
  return readFile(filename);
}

/** Collect the exact packaged bytes before writing. The same URL may never have two owners. */
export async function collectWebAssets({root=defaultRoot,manifest}={}){
  root=await realpath(root);
  const layout=manifest??JSON.parse(await readFile(path.join(root,defaultManifest),'utf8'));
  assert.equal(layout.schemaVersion,1,'Unsupported Web layout');
  assert(Array.isArray(layout.assets)&&Array.isArray(layout.fragments),'Assets and fragments must be arrays');
  const destinations=new Set(),partials=new Map(),inputs=new Set([defaultManifest]);
  for(const asset of layout.assets){
    const url=relativeName(asset.url,'Package URL'),key=url.toLowerCase();
    assert(!destinations.has(key),'Duplicate package URL: '+url);
    destinations.add(key);relativeName(asset.source,'Asset source');inputs.add(asset.source);
    assert(asset.template===undefined||asset.template===true,'Unknown template declaration');
  }
  for(const fragment of layout.fragments){
    assert(typeof fragment.id==='string'&&/^[a-z][a-z0-9.-]*$/.test(fragment.id),'Invalid fragment identity');
    assert(!partials.has(fragment.id),'Duplicate fragment identity: '+fragment.id);
    relativeName(fragment.source,'Fragment source');inputs.add(fragment.source);
    partials.set(fragment.id,fragment.source);
  }
  const used=new Set(),cache=new Map();
  async function load(source){
    if(!cache.has(source))cache.set(source,await sourceBytes(root,source));
    return cache.get(source);
  }
  async function render(source,stack=[]){
    const bytes=await load(source),text=bytes.toString('utf8');
    assert(Buffer.from(text).equals(bytes),'Template is not exact UTF-8: '+source);
    const chunks=[];let cursor=0;
    for(const match of text.matchAll(includePattern)){
      const id=match[1];
      assert(partials.has(id),'Unknown page fragment: '+id);
      assert(!stack.includes(id),'Cyclic page fragment: '+[...stack,id].join(' -> '));
      used.add(id);
      chunks.push(Buffer.from(text.slice(cursor,match.index)),await render(partials.get(id),[...stack,id]));
      cursor=match.index+match[0].length;
    }
    chunks.push(Buffer.from(text.slice(cursor)));
    const result=Buffer.concat(chunks);
    assert(!result.includes(Buffer.from('<!-- reduction:include')),'Unresolved page fragment marker in '+source);
    return result;
  }
  const assets=new Map();
  for(const entry of layout.assets){
    assets.set(entry.url,entry.template?await render(entry.source):await load(entry.source));
  }
  for(const id of partials.keys())assert(used.has(id),'Unused page fragment: '+id);
  return {root,assets,inputs:[...inputs].sort()};
}
async function existingFiles(directory,prefix=''){
  let rows;
  try{rows=await readdir(path.join(directory,prefix),{withFileTypes:true});}
  catch(error){if(error.code==='ENOENT')return [];throw error;}
  const result=[];
  for(const row of rows){
    const name=prefix?prefix+'/'+row.name:row.name;
    assert(!row.isSymbolicLink(),'Output must not contain symbolic links: '+name);
    if(row.isDirectory())result.push(...await existingFiles(directory,name));
    else{assert(row.isFile(),'Unexpected output entry: '+name);result.push(name);}
  }
  return result;
}

/** Writes only the declared URL tree. Unexpected old output is rejected rather than silently packaged. */
export async function assembleWebAssets(output,options={}){
  assert(output,'An explicit output directory is required');
  const collected=await collectWebAssets(options);
  output=path.resolve(output);
  assert(output!==collected.root&&!collected.root.startsWith(output+path.sep),'Output cannot contain the repository');
  for(const source of collected.inputs){
    assert(!path.resolve(collected.root,source).startsWith(output+path.sep),'Output would overlap input: '+source);
  }
  for(const name of await existingFiles(output)){
    assert(collected.assets.has(name),'Unexpected stale output: '+name);
  }
  await mkdir(output,{recursive:true});
  const actualOutput=await realpath(output);
  for(const [url,bytes] of collected.assets){
    const target=path.resolve(actualOutput,url);
    assert(target.startsWith(actualOutput+path.sep),'Output escaped its directory');
    await mkdir(path.dirname(target),{recursive:true});
    assert((await realpath(path.dirname(target))).startsWith(actualOutput+path.sep)||path.dirname(target)===actualOutput,
      'Output parent escapes through a symbolic link');
    await writeFile(target,bytes);
  }
  return {output:actualOutput,assetCount:collected.assets.size,bytes:[...collected.assets.values()].reduce((sum,value)=>sum+value.length,0)};
}
if(process.argv[1]&&path.resolve(process.argv[1])===fileURLToPath(import.meta.url)){
  const args=process.argv.slice(2);
  if(args.length!==1)throw Error('Usage: node dev/build/assemble-web-assets.mjs <output-directory>');
  console.log(JSON.stringify(await assembleWebAssets(args[0])));
}

