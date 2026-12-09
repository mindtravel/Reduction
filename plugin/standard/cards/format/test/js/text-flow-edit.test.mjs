import assert from 'node:assert/strict';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';

const markup = '<!doctype html><html><body>' +
  '<p id="first">普通 <strong id="bold">加粗</strong><em id="italic">斜体</em> 尾</p>' +
  '<p id="second">第二段</p>' +
  '<ul><li id="item">列表项</li></ul>' +
  '</body></html>';

async function install(page, source = markup) {
  return page.evaluate(async source => {
    const {mountCard} = await import('/plugins/card/renderer.js');
    const {htmlFields} = await import('/js/features/cards/html-fields.js');
    const commits = [];
    const editor = htmlFields(source, text => commits.push(text), () => {});
    const mount = value => new Promise(ready => mountCard(document.querySelector('main'), value, {
      DOMPurify: window.DOMPurify, ready
    }));
    const doc = await mount(editor.html);
    editor.bind(doc);
    window.flow = {doc, editor, commits, mount, source};
    return {
      editable: doc.body.isContentEditable,
      editableDepth: doc.querySelector('#first')?.isContentEditable ?? true,
      saved: commits.length,
    };
  }, source);
}

function select(page, startSelector, startText, startOffset, endSelector, endText, endOffset) {
  return page.evaluate(({startSelector, startText, startOffset, endSelector, endText, endOffset}) => {
    const doc = window.flow.doc;
    const text = (selector, value) => {
      const walker = doc.createTreeWalker(doc.querySelector(selector), NodeFilter.SHOW_TEXT);
      while (walker.nextNode()) if (walker.currentNode.data.includes(value)) return walker.currentNode;
      throw Error('text not found: ' + value);
    };
    const a = text(startSelector, startText), b = text(endSelector, endText);
    const range = doc.createRange();
    range.setStart(a, a.data.indexOf(startText) + startOffset);
    range.setEnd(b, b.data.indexOf(endText) + endOffset);
    const selection = doc.getSelection();
    doc.body.focus();
    selection.removeAllRanges();
    selection.addRange(range);
    doc.dispatchEvent(new doc.defaultView.Event('selectionchange', {bubbles:true}));
    return range.toString();
  }, {startSelector, startText, startOffset, endSelector, endText, endOffset});
}

function clipboard(page, action) {
  return page.evaluate(action => {
    const doc = window.flow.doc;
    const data = new doc.defaultView.DataTransfer();
    const event = new doc.defaultView.ClipboardEvent(action, {bubbles:true, cancelable:true, clipboardData:data});
    doc.body.dispatchEvent(event);
    return {
      defaultPrevented: event.defaultPrevented,
      text: data.getData('text/plain'),
      html: data.getData('text/html'),
    };
  }, action);
}

test('the flow is one editable root and copy crosses bold and italic nodes', async () => {
  await withCardPage(async page => {
    const installed = await install(page);
    assert.equal(installed.editable, true);
    assert.equal(installed.editableDepth, true);
    assert.equal(await select(page, '#first', '普通', 0, '#first', '尾', 1), '普通 加粗斜体 尾');
    const copied = await clipboard(page, 'copy');
    assert.equal(copied.defaultPrevented, true);
    assert.equal(copied.text, '普通 加粗斜体 尾');
    assert.match(copied.html, /普通/);
    assert.match(copied.html, /<strong[^>]*>加粗<\/strong>/);
    assert.match(copied.html, /<em[^>]*>斜体<\/em>/);
    assert.equal(await page.evaluate(() => window.flow.commits.length), 0);
  }, {editor:true});
});

test('bold and italic can be applied together to a mixed selection and removed independently', async () => {
  await withCardPage(async page => {
    await install(page);
    await select(page, '#first', '普通', 0, '#first', '尾', 1);
    await page.evaluate(() => window.flow.doc.querySelector('.card-text-format button[aria-label="加粗"]').click());
    let marks = await page.evaluate(() => {
      const doc = window.flow.doc;
      const mark = value => {
        const walker = doc.createTreeWalker(doc.querySelector('#first'), NodeFilter.SHOW_TEXT);
        while (walker.nextNode()) if (walker.currentNode.data.includes(value)) {
          const element = walker.currentNode.parentElement;
          return { bold:Boolean(element.closest('strong')), italic:Boolean(element.closest('em')) };
        }
        return null;
      };
      return {ordinary:mark('普通'), bold:mark('加粗'), italic:mark('斜体'), tail:mark('尾')};
    });
    assert.deepEqual(marks, {ordinary:{bold:true,italic:false},bold:{bold:true,italic:false},
      italic:{bold:true,italic:true},tail:{bold:true,italic:false}});

    await page.evaluate(() => window.flow.doc.querySelector('.card-text-format button[aria-label="斜体"]').click());
    marks = await page.evaluate(() => {
      const doc = window.flow.doc;
      const mark = value => {
        const walker = doc.createTreeWalker(doc.querySelector('#first'), NodeFilter.SHOW_TEXT);
        while (walker.nextNode()) if (walker.currentNode.data.includes(value)) {
          const element = walker.currentNode.parentElement;
          return { bold:Boolean(element.closest('strong')), italic:Boolean(element.closest('em')) };
        }
        return null;
      };
      return {ordinary:mark('普通'), bold:mark('加粗'), italic:mark('斜体'), tail:mark('尾')};
    });
    assert.deepEqual(marks, {ordinary:{bold:true,italic:true},bold:{bold:true,italic:true},
      italic:{bold:true,italic:true},tail:{bold:true,italic:true}});

    await page.evaluate(() => window.flow.doc.querySelector('.card-text-format button[aria-label="加粗"]').click());
    const remaining = await page.evaluate(() => {
      const doc = window.flow.doc;
      const mark = value => {
        const walker = doc.createTreeWalker(doc.querySelector('#first'), NodeFilter.SHOW_TEXT);
        while (walker.nextNode()) if (walker.currentNode.data.includes(value)) {
          const element = walker.currentNode.parentElement;
          return { bold:Boolean(element.closest('strong')), italic:Boolean(element.closest('em')) };
        }
        return null;
      };
      return {ordinary:mark('普通'), bold:mark('加粗'), italic:mark('斜体'), tail:mark('尾')};
    });
    assert.deepEqual(remaining, {ordinary:{bold:false,italic:true},bold:{bold:false,italic:true},
      italic:{bold:false,italic:true},tail:{bold:false,italic:true}});
  }, {editor:true});
});

test('cut removes exactly one cross-paragraph selection and keeps both block boundaries', async () => {
  await withCardPage(async page => {
    await install(page);
    await select(page, '#first', '普通', 2, '#second', '第二段', 2);
    const cut = await clipboard(page, 'cut');
    assert.equal(cut.defaultPrevented, true);
    assert.equal(cut.text, ' 加粗斜体 尾第二');
    const state = await page.evaluate(() => {
      const doc = window.flow.doc;
      return {
        first: doc.querySelector('#first').textContent,
        second: doc.querySelector('#second').textContent,
        item: doc.querySelector('#item').textContent,
        commits: window.flow.commits.length,
        saved: window.flow.commits.at(-1),
      };
    });
    assert.equal(state.first, '普通');
    assert.equal(state.second, '段');
    assert.equal(state.item, '列表项');
    assert.equal(state.commits, 1);
    assert.match(state.saved, /<p id="first">普通<\/p>/);
    assert.match(state.saved, /<p id="second">段<\/p>/);
  }, {editor:true});
});

test('removing bold from part of a bold run keeps the rest bold', async () => {
  await withCardPage(async page => {
    await install(page, '<!doctype html><html><body><p id="partial">甲<strong>乙丙丁</strong>戊</p></body></html>');
    await select(page, '#partial', '乙丙', 0, '#partial', '乙丙', 2);
    await page.evaluate(() => window.flow.doc.querySelector('.card-text-format button[aria-label="加粗"]').click());
    const marks = await page.evaluate(() => {
      const doc = window.flow.doc;
      const state = value => {
        const walker = doc.createTreeWalker(doc.querySelector('#partial'), NodeFilter.SHOW_TEXT);
        while (walker.nextNode()) if (walker.currentNode.data.includes(value)) {
          return Boolean(walker.currentNode.parentElement.closest('strong'));
        }
        return null;
      };
      return {before:state('甲'), removed:state('乙'), kept:state('丁'), after:state('戊')};
    });
    assert.deepEqual(marks, {before:false,removed:false,kept:true,after:false});
    assert.match(await page.evaluate(() => window.flow.commits.at(-1)), /甲.*乙丙.*丁.*戊/);
  }, {editor:true});
});

test('keyboard bold works across paragraphs and keeps the list structure', async () => {
  await withCardPage(async page => {
    await install(page);
    await select(page, '#first', '尾', 0, '#item', '列表项', 3);
    await page.evaluate(() => {
      const doc = window.flow.doc;
      doc.body.dispatchEvent(new doc.defaultView.KeyboardEvent('keydown', {
        key:'b', ctrlKey:true, bubbles:true, cancelable:true,
      }));
    });
    const state = await page.evaluate(() => {
      const doc = window.flow.doc;
      const marked = value => {
        const walker = doc.createTreeWalker(doc.body, NodeFilter.SHOW_TEXT);
        while (walker.nextNode()) if (walker.currentNode.data.includes(value)) {
          return Boolean(walker.currentNode.parentElement.closest('strong'));
        }
        return null;
      };
      return {tail:marked('尾'), first:marked('第二段'), item:marked('列表项'),
        saved:window.flow.commits.at(-1),
        itemCount:doc.querySelectorAll('li').length};
    });
    assert.deepEqual({tail:state.tail, first:state.first, item:state.item, itemCount:state.itemCount},
      {tail:true, first:true, item:true, itemCount:1});
    assert.match(state.saved, /<strong[^>]*>尾/);
    assert.match(state.saved, /<strong[^>]*>第二段/);
    assert.match(state.saved, /<strong[^>]*>列表项/);
  }, {editor:true});
});

test('typing over a mixed inline selection replaces it and commits one clean block', async () => {
  await withCardPage(async page => {
    await install(page);
    await select(page, '#first', '普通', 3, '#first', '尾', 1);
    const input = await page.createCDPSession();
    try {
      await input.send('Input.insertText', {text:'替换'});
    } finally { await input.detach(); }
    const state = await page.evaluate(() => ({
      first: window.flow.doc.querySelector('#first').textContent,
      bold: Boolean(window.flow.doc.querySelector('#bold')),
      italic: Boolean(window.flow.doc.querySelector('#italic')),
      saves: window.flow.commits.length,
      saved: window.flow.commits.at(-1),
    }));
    assert.equal(state.first, '普通 替换');
    assert.equal(state.bold, false);
    assert.equal(state.italic, false);
    assert.equal(state.saves, 1);
    assert.match(state.saved, /<p id="first">普通 替换<\/p>/);
  }, {editor:true});
});
