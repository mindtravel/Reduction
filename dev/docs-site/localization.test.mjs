import assert from 'node:assert/strict';
import test from 'node:test';
import {canonicalName,digest,headings,localeRoute,missingTranslation,sectionPairs,sharedSectionIds,translationState} from './localization.mjs';
test('language pairs keep one document ID and a locale-specific URL',()=>{
  assert.equal(canonicalName('plugin/README.en.md'),canonicalName('plugin/README.md'));
  assert.equal(localeRoute('plugin/index.md','en'),'/en/plugin');
  assert.equal(localeRoute('index.md','zh-Hans'),'/');
  assert.equal(localeRoute('plugin/harness/harness.md','zh-Hans'),'/plugin/harness');
  assert.equal(localeRoute('plugin/harness/harness.md','en'),'/en/plugin/harness');
});
test('translation status distinguishes missing, unchecked and outdated content',()=>{
  const source='# 源\n\n正文',english='# Source\n\nBody';
  assert.equal(translationState(source,null,digest(source)),'missing');
  assert.equal(translationState(source,english,undefined),'unreviewed');
  assert.equal(translationState(source,english,digest(source)),'synchronized');
  assert.equal(translationState(source+'\nChanged',english,digest(source)),'stale');
});
test('reviewed matching sections retain the same anchors',()=>{
  const zh='# 模型协议\n\n## 声明工具\n\n## 错误\n',en='# Model protocol\n\n## Declaring tools\n\n## Errors\n';
  const pairs=sectionPairs(zh,en,'synchronized');
  assert(pairs.paired);
  assert.deepEqual(headings(sharedSectionIds(en,pairs)).map(h=>h.id),headings(zh).map(h=>h.id));
  assert(!sectionPairs(zh,en,'unreviewed').paired);
  assert(!sectionPairs(zh,en+'\n## Extra\n','synchronized').paired);
});
test('missing translations expose section links without copying the source body',()=>{
  const page=missingTranslation('plugin/test.md','# 测试\n\nUNTRANSLATED_BODY\n\n## 权限\n\nBODY_2\n');
  assert.match(page,/No English translation is available/);
  assert.match(page,/\{#权限\}/);
  assert(!page.includes('UNTRANSLATED_BODY')&&!page.includes('BODY_2'));
  assert(page.includes('href="locale:///plugin/test'));
});
