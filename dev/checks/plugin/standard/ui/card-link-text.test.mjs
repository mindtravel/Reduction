import assert from 'node:assert/strict';
import { test } from 'node:test';
import { cardLinkMarkdown, appendCardLinkText } from '../../../../../build/generated/webAssets/js/features/cards/card-link-text.js';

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

test('a target someone typed inside square brackets stays literal', () => {
  assert.deepEqual(render('普通文字 [#card=卡片]'), ['普通文字 [#card=卡片]']);
});

test('a bare card target is not displayed', () => {
  assert.deepEqual(render('普通文字 #card=卡片 结束'), ['普通文字 结束']);
  assert.deepEqual(render('链接[卡片](#card=abc) 和 #card=abc'), ['链接', ['卡片', '#card=abc'], ' 和']);
  assert.deepEqual(render('（#card=abc）已更新'), ['已更新']);
});

test('a bare card target inside code stays literal', () => {
  assert.deepEqual(render('`#card=abc` 和 #card=abc'), ['`#card=abc` 和']);
  assert.deepEqual(render('```\n#card=abc\n```\n#card=abc'), ['```\n#card=abc\n```\n']);
});
