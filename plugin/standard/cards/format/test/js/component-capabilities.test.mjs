import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';
import {componentCapabilities,capabilitySelector} from '../../../../../../build/generated/webAssets/plugins/card/component-capabilities.js';

test('browser capability declarations match the JVM resource and keep distinct operation sets', async () => {
  const source=JSON.parse(await readFile(new URL('../../resources/com/mindtravel/reduction/plugin/standard/cards/format/component-capabilities.json',import.meta.url),'utf8'));
  assert.deepEqual(componentCapabilities,source);
  assert.notEqual(capabilitySelector('copy'),capabilitySelector('privacy'));
  assert.notEqual(capabilitySelector('move'),capabilitySelector('directory'));
  assert.throws(()=>capabilitySelector('all'));
});

test('standalone links can be wrapped and unwrapped by the production privacy control', async () => {
  await withCardPage(async page => {
    const result=await page.evaluate(async () => {
      const {mountCard}=await import('/plugins/card/renderer.js');
      const {preparePrivacyControls,bindPrivacyControls}=await import('/js/features/cards/privacy-controls.js');
      const {supportsComponent}=await import('/plugins/card/component-capabilities.js');
      const source='<html><body><a id="link" href="https://example.test">original link</a><p>after</p></body></html>';
      const doc=new DOMParser().parseFromString(source,'text/html');
      const preview=doc.cloneNode(true);
      const originals=preparePrivacyControls(doc,preview);
      const mounted=await new Promise(ready=>mountCard(document.querySelector('main'),preview.documentElement.outerHTML,{DOMPurify,ready}));
      let saves=0;
      bindPrivacyControls(mounted,originals,()=>saves++);
      const link=mounted.querySelector('#link');
      link.dispatchEvent(new mounted.defaultView.FocusEvent('focusin',{bubbles:true}));
      const control=mounted.querySelector('.card-privacy-control');
      const label=control.textContent;
      control.click();
      const wrapped=doc.querySelector('card-private > a')?.outerHTML;
      link.dispatchEvent(new mounted.defaultView.FocusEvent('focusin',{bubbles:true}));
      const unlabel=control.textContent; control.click();
      return {label,unlabel,wrapped,saves,unwrapped:doc.querySelector('card-private')===null,
        original:doc.querySelector('a').outerHTML,canMove:supportsComponent(link,'move')};
    });
    assert.equal(result.label,'设为私密'); assert.equal(result.unlabel,'解除这组私密');
    assert.equal(result.wrapped,result.original); assert.equal(result.saves,2); assert.equal(result.unwrapped,true);
    assert.equal(result.canMove,false);
    assert.match(result.original,/href="https:\/\/example.test"/);
  },{editor:true});
});
