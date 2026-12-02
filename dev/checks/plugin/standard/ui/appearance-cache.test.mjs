import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { runInNewContext } from 'node:vm';
import test from 'node:test';
import { decodeAppearance } from '../../../../../build/generated/webAssets/js/core/host-payload.js';
import { checkBridgeArgs, checkBridgeResult } from '../../../../../build/generated/webAssets/js/core/bridge-contract.js';

const source = readFileSync(new URL('../../../../../build/generated/webAssets/js/core/appearance.js', import.meta.url), 'utf8')
  .replace(/^import .*;\r?\n/gm, '').replace(/^export /gm, '') +
  '\nglobalThis.api = {setSkin, setLanguage, restoreAppearance};';

function fixture(saved, accepted = true) {
  const cache = new Map([['reduction.lang','en'],['reduction.skin','black_minimal']]);
  const calls = [];
  const body = {nodeType:1, closest:()=>null, matches:()=>false, getAttribute:()=>null, querySelectorAll:()=>[]};
  const root = {lang:'en', dataset:{skin:'black_minimal'}};
  const context = {
    decodeAppearance,
    callBridge(name,...args) {
      checkBridgeArgs(name,args);
      calls.push([name,...args]);
      const result = name === 'loadAppearance' ? JSON.stringify(saved) : accepted;
      checkBridgeResult(name,result);
      return result;
    },
    ReductionSkinCatalog: {fallback:'white_minimal',skins:[
      {id:'white_minimal',zh:'白色',en:'White',themeColor:'#ffffff'},
      {id:'black_minimal',zh:'黑色',en:'Black',themeColor:'#000000'}]},
    document:{documentElement:root,body,getElementById:()=>null,querySelector:()=>null,
      createTreeWalker:node=>({currentNode:node,nextNode:()=>null})},
    localStorage:{getItem:key=>cache.get(key),setItem:(key,value)=>cache.set(key,value)},
    Node:{ELEMENT_NODE:1,TEXT_NODE:3,DOCUMENT_NODE:9},
    NodeFilter:{SHOW_TEXT:4,SHOW_ELEMENT:1},
    MutationObserver:class {observe(){} disconnect(){}},
  };
  runInNewContext(source,context);
  return {...context,cache,calls,root};
}

test('an empty library replaces stale display cache without seeding it back to storage',()=>{
  const page = fixture({});
  assert.deepEqual(page.calls,[['loadAppearance']]);
  assert.equal(page.root.lang,'zh-CN');
  assert.equal(page.root.dataset.skin,'white_minimal');
  assert.equal(page.cache.get('reduction.lang'),'zh');
  assert.equal(page.cache.get('reduction.skin'),'white_minimal');
});

test('a rejected save changes neither the confirmed appearance nor its first-paint cache',()=>{
  const page = fixture({language:{value:'zh'},skin:{value:'black_minimal'}},false);
  assert.equal(page.api.setSkin('white_minimal'),false);
  assert.equal(page.api.setLanguage('en'),'zh');
  assert.equal(page.root.dataset.skin,'black_minimal');
  assert.equal(page.root.lang,'zh-CN');
  assert.equal(page.cache.get('reduction.skin'),'black_minimal');
  assert.equal(page.cache.get('reduction.lang'),'zh');
  assert.deepEqual(page.calls.slice(1),[['setAppearance','skin','white_minimal'],['setAppearance','language','en']]);
});

test('only a successful host save advances the cache and old seed arguments are rejected',()=>{
  const page = fixture({language:{value:'zh'},skin:{value:'black_minimal'}});
  assert.equal(page.api.setSkin('white_minimal'),true);
  assert.equal(page.api.setLanguage('en'),'en');
  assert.equal(page.root.dataset.skin,'white_minimal');
  assert.equal(page.cache.get('reduction.skin'),'white_minimal');
  assert.equal(page.root.lang,'en');
  assert.equal(page.cache.get('reduction.lang'),'en');
  assert.throws(()=>checkBridgeArgs('setAppearance',['skin','black_minimal',true]),/Invalid arguments/);
});
