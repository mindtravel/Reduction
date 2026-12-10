import assert from 'node:assert/strict';
import { test } from 'node:test';
import { cardLinkMarkdown, appendCardLinkText, stripBareCardReferences } from '../../../../../build/generated/webAssets/js/features/cards/card-link-text.js';

function render(text, formatText) {
  const nodes = [];
  const parent = {
    ownerDocument: { createElement(tag) {
      assert.equal(tag, 'a');
      return { dataset: {}, setAttribute(name, value) { assert.equal(name, 'href'); this.href = value; } };
    } },
    append(node) { nodes.push(typeof node === 'string' ? node : [node.textContent, node.href]); }
  };
  appendCardLinkText(parent, text, formatText);
  return nodes;
}

test('labels and visible text may be formatted while each target keeps its original ID', () => {
  const title = '工程/[甲] <图> *表* \\图';
  const first = cardLinkMarkdown(title, '甲 (1)/工程');
  const second = cardLinkMarkdown(title, '工程-2');
  assert.deepEqual(render('工程\n' + first + second, part => part.replaceAll('工程', '项目')), [
    '项目\n', [title.replace('工程', '项目'), '#card=%E7%94%B2%20%281%29%2F%E5%B7%A5%E7%A8%8B'],
    [title.replace('工程', '项目'), '#card=%E5%B7%A5%E7%A8%8B-2']
  ]);
});

test('ordinary markup, external URLs, code samples and malformed targets stay literal', () => {
  const plain = '<img src=x> **字面** [外](https://example.test) [脚本](javascript:noop) '
    + '![图片](#card=1) \\[转义](#card=2) `[示例](#card=3)` '
    + '[错误编码](#card=%zz) [换行](#card=%0A)';
  assert.deepEqual(render(plain), [plain]);
  assert.deepEqual(render(plain + '[实际](#card=4)'), [plain, ['实际', '#card=4']]);
  assert.deepEqual(render('单个 ` [实际](#card=4)'), ['单个 ` ', ['实际', '#card=4']]);
});

test('a bare card target disappears and its name stays in plain text', () => {
  const text = '已按要求在 personal 卡片「InSunday/智能调货」'
    + '（#card=16294234-15bb-3df8-b3aa-474cd6ce7cb2）末尾追加一节';
  assert.deepEqual(render(text), ['已按要求在 personal 卡片「InSunday/智能调货」末尾追加一节']);
  assert.equal(stripBareCardReferences(text).includes('#card='), false);
});

test('a target someone typed inside square brackets stays literal', () => {
  assert.deepEqual(render('普通文字 [#card=卡片]'), ['普通文字 [#card=卡片]']);
});
