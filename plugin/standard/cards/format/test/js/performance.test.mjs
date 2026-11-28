import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {arch, availableParallelism, cpus, platform} from 'node:os';
import {dirname} from 'node:path';
import test from 'node:test';
import {withCardPage} from './browser-test.mjs';

const fixture = {paragraphs:900, tableRows:400, tableColumns:6, chartRows:180};
const viewport = {width:1100, height:800};
const samples = {mounts:11, edits:25};

async function benchmarkInputs() {
  const files = [
    'plugin/standard/cards/format/test/js/performance.test.mjs',
    'plugin/standard/cards/format/test/js/browser-test.mjs',
    'build/generated/webAssets/plugins/card/renderer.js',
    'build/generated/webAssets/plugins/card/components.js',
    'build/generated/webAssets/plugins/card/chart-table.js',
    'build/generated/webAssets/js/features/cards/html-fields.js',
  ];
  return Object.fromEntries(await Promise.all(files.map(async file => [
    file, createHash('sha256').update(await readFile(new URL('../../../../../../' + file, import.meta.url))).digest('hex')
  ])));
}

function timings(values) {
  assert.ok(values.length && values.every(Number.isFinite), 'Expected finite performance samples');
  const ordered = values.toSorted((a, b) => a - b);
  const percentile = p => Number(ordered[Math.ceil(p * ordered.length) - 1].toFixed(2));
  return {
    samples:values.length, samplesMs:values,
    medianMs:percentile(.5), p90Ms:percentile(.9), p95Ms:percentile(.95), maxMs:percentile(1)
  };
}

function editBudgets(limits, medianCap = Infinity) {
  return Object.fromEntries(Object.entries(limits).map(([kind, p90Ms]) => [
    kind, {medianMs:Math.min(p90Ms / 2, medianCap), p90Ms}
  ]));
}

test('CARD renders a large document and updates one block within its performance budgets', {timeout:45_000}, async t => {
  const inputSha256 = await benchmarkInputs();
  const startedAt = new Date().toISOString();
  await withCardPage(async page => {
    await page.setViewport(viewport);
    const result = await page.evaluate(async ({fixture, samples}) => {
      const {mountCard, updateCardBlock} = await import('/plugins/card/renderer.js');
      const target = document.querySelector('main');
      const style = document.createElement('style');
      style.textContent = 'main > iframe { border:0; width:100%; height:740px; }';
      document.head.append(style);
      const series = (length, render) => Array.from({length}, (_, index) => render(index)).join('');
      const paragraphs = series(fixture.paragraphs, i =>
        '<p>观测记录 ' + i + ' Water level and station notes. 河道水位与检查记录。</p>');
      const rows = series(fixture.tableRows, row =>
        '<tr>' + series(fixture.tableColumns, col => '<td>采样值 ' + row + ' / ' + col + '</td>') + '</tr>');
      const bars = count => series(count, i => '<tr><th>站点 ' + i + '</th><td>' + (i + 100).toString() + '</td></tr>');
      const chart = (id, count) => '<section id="' + id + '"><table data-chart="bar"><tbody>' + bars(count) + '</tbody></table></section>';
      const id = '0123456789abcdef0123456789abcdef';
      const canvas = document.createElement('canvas');
      canvas.width = canvas.height = 24;
      canvas.getContext('2d').fillRect(0, 0, 24, 24);
      const png = canvas.toDataURL();
      const source = '<!doctype html><html><body><p id="editable">近期观测</p>' +
        '<img id="original" alt="采样图" data-attachment="media:' + id + '">' +
        chart('ordinary-chart', 8) + chart('large-chart', fixture.chartRows) +
        '<table id="measurements"><tbody>' + rows + '</tbody></table>' +
        '<section id="records">' + paragraphs + '</section><p id="end">最后一条记录</p></body></html>';

      let doc;
      let resolved = 0;
      function layout() {
        // Reading geometry includes layout work rather than just measuring DOM mutations.
        return doc.querySelector('#end').getBoundingClientRect().bottom;
      }
      async function measureMount() {
        const started = performance.now();
        doc = await new Promise(ready => mountCard(target, source, {
          resolveAttachment: key => {
            if (key !== id) throw Error('Unexpected attachment ' + key);
            resolved++;
            return png;
          },
          ready
        }));
        await Promise.all([doc.images[0].decode(), doc.fonts.ready]);
        layout();
        return performance.now() - started;
      }

      await measureMount();
      await measureMount();
      const mounts = [];
      for (let sample = 0; sample < samples.mounts; sample++) mounts.push(await measureMount());

      const image = doc.images[0];
      const frame = target.firstElementChild;
      const end = doc.querySelector('#end');
      const staticTable = doc.querySelector('#measurements');
      const paragraph = doc.querySelector('#editable');
      const small = doc.querySelector('#ordinary-chart');
      const large = doc.querySelector('#large-chart');
      const dom = {
        elements:doc.body.querySelectorAll('*').length,
        paragraphs:doc.querySelector('#records').childElementCount,
        rows:staticTable.rows.length,
        largeBars:large.querySelector('.reduction-chart-output')?.childElementCount,
        renderedBottom:Math.round(layout())
      };
      const observer = new MutationObserver(() => {});
      observer.observe(doc.body, {subtree:true, childList:true, attributes:true, characterData:true});

      async function measureEdits(block, affected, nextText, readValue) {
        const measured = [];
        let largestMutation = 0;
        for (let sample = -4; sample < samples.edits; sample++) {
          await new Promise(requestAnimationFrame);
          const text = nextText(sample);
          const started = performance.now();
          updateCardBlock(block, text);
          layout();
          const elapsed = performance.now() - started;
          const mutations = observer.takeRecords();
          if (mutations.some(record => !affected.contains(record.target))) {
            throw Error('Editing ' + (affected.id || affected.localName) + ' mutated unrelated CARD content');
          }
          if (readValue() !== text) throw Error('Rendered value did not change for ' + (affected.id || affected.localName));
          largestMutation = Math.max(largestMutation, mutations.length);
          if (sample >= 0) measured.push(elapsed);
        }
        return {measured, largestMutation};
      }

      const editChart = section => {
        const cell = section.querySelector('td');
        return measureEdits(cell, section, i => String(700 + i), () => {
          const chartLabel = section.querySelector('.reduction-chart-output')?.firstElementChild.textContent;
          return chartLabel?.split(' · ')[1];
        });
      };
      let edits;
      try {
        const cell = staticTable.rows[Math.floor(fixture.tableRows / 2)].cells[2];
        edits = {
          text:await measureEdits(paragraph, paragraph, i => '新观测记录 ' + i, () => paragraph.textContent),
          tableCell:await measureEdits(cell, cell, i => '采样值 ' + i, () => cell.textContent),
          smallChart:await editChart(small),
          largeChart:await editChart(large)
        };
      } finally {
        observer.disconnect();
      }
      if (target.firstElementChild !== frame || frame.contentDocument !== doc || doc.images[0] !== image ||
          doc.querySelector('#end') !== end || doc.querySelector('#measurements') !== staticTable ||
          resolved !== samples.mounts + 2 || doc.body.querySelectorAll('*').length !== dom.elements) {
        throw Error('A local edit replaced stable CARD content, resolved the original again, or grew the DOM');
      }

      // The interactive path also serializes the authored document for the commit callback.
      const {htmlFields} = await import('/js/features/cards/html-fields.js');
      let committed = '';
      let commitCount = 0;
      let commitTime;
      const editor = htmlFields(source, value => {
        committed = value;
        commitCount++;
        commitTime = performance.now();
      }, () => {});
      doc = await new Promise(ready => mountCard(target, editor.html, {resolveAttachment:() => png, ready}));
      await doc.images[0].decode();
      editor.bind(doc);
      const editorFrame = target.firstElementChild;
      const editorImage = doc.images[0];
      const editorText = doc.querySelector('#editable [data-reduction-field]');
      const editorCell = doc.querySelector('#large-chart td [data-reduction-field]');

      async function measureInput(handle, nextText) {
        const inputToCommit = [];
        const inputToLayout = [];
        const inputToNextFrame = [];
        let previousInput;
        if (!handle.isContentEditable) throw Error('CARD editor did not bind the input field');
        handle.focus({preventScroll:true});
        for (let sample = -4; sample < samples.edits; sample++) {
          await new Promise(requestAnimationFrame);
          // Reuse the next iteration's frame callback as the next frame boundary, before paint.
          if (previousInput !== undefined) inputToNextFrame.push(performance.now() - previousInput);
          doc.getSelection().selectAllChildren(handle);
          const text = nextText(sample);
          const before = commitCount;
          const started = performance.now();
          // Chromium dispatches an input event and the production editor handles it.
          const inserted = doc.execCommand('insertText', false, text);
          layout();
          const elapsed = performance.now() - started;
          if (!inserted || commitCount !== before + 1 || handle.innerText !== text || !committed.includes(text)) {
            throw Error('Browser input did not commit the edited CARD value exactly once');
          }
          if (sample < 0) continue;
          inputToCommit.push(commitTime - started);
          inputToLayout.push(elapsed);
          previousInput = started;
        }
        await new Promise(requestAnimationFrame);
        inputToNextFrame.push(performance.now() - previousInput);
        return {inputToCommit, inputToLayout, inputToNextFrame};
      }

      const editorEdits = {
        text:await measureInput(editorText, i => '编辑器观测记录 ' + i),
        largeChart:await measureInput(editorCell, i => String(900 + i))
      };
      const authored = new DOMParser().parseFromString(committed, 'text/html');
      if (target.firstElementChild !== editorFrame || doc.images[0] !== editorImage ||
          authored.querySelector('#large-chart td').textContent !== editorCell.innerText ||
          authored.querySelector('#editable').textContent !== editorText.innerText ||
          authored.querySelector('#original').dataset.attachment !== 'media:' + id ||
          authored.querySelector('[data-reduction-field], .reduction-chart-output') ||
          !doc.querySelector('#large-chart .reduction-chart-output').textContent.includes(' · ' + editorCell.innerText)) {
        throw Error('CARD editor changed the frame, original reference, or saved rendering artifacts');
      }
      return {dom, inputBytes:new TextEncoder().encode(source).byteLength, mounts, edits, editorEdits};
    }, {fixture, samples});

    assert.equal(result.dom.paragraphs, fixture.paragraphs);
    assert.equal(result.dom.rows, fixture.tableRows);
    assert.equal(result.dom.largeBars, fixture.chartRows * 2);
    assert.ok(result.dom.renderedBottom > 10_000, 'The final block must take part in long-document layout');
    const mount = timings(result.mounts);
    const edits = Object.fromEntries(Object.entries(result.edits).map(([kind, detail]) => [
      kind, {...timings(detail.measured), maxMutationRecords:detail.largestMutation}
    ]));
    const editor = Object.fromEntries(Object.entries(result.editorEdits).map(([kind, values]) => [
      kind, {commit:timings(values.inputToCommit), layout:timings(values.inputToLayout),
        nextFrame:timings(values.inputToNextFrame)}
    ]));
    // Mount timing includes iframe scheduling. The relative edit budget also
    // catches accidental remounts on fast CPUs.
    const budgets = {
      mount:{medianMs:600, p90Ms:900},
      edits:editBudgets({text:16, tableCell:32, smallChart:24, largeChart:48}, Math.max(8, mount.medianMs / 4)),
      maxMutationRecords:5,
      editor:editBudgets({text:24, largeChart:64})
    };
    const report = {
      schema:1, startedAt, finishedAt:new Date().toISOString(), inputSha256, viewport,
      system:platform() + '/' + arch(), cpu:cpus()[0]?.model, logicalCpus:availableParallelism(),
      browser:await page.browser().version(), fixture, inputBytes:result.inputBytes,
      dom:result.dom, mount, edits, editor, budgets
    };
    t.diagnostic(JSON.stringify(report));
    if (process.env.CARD_PERF_REPORT) {
      const file = process.env.CARD_PERF_REPORT;
      await mkdir(dirname(file), {recursive:true});
      await writeFile(file, JSON.stringify(report, null, 2) + '\n');
    }

    assert.ok(mount.medianMs <= budgets.mount.medianMs && mount.p90Ms <= budgets.mount.p90Ms,
      'Large CARD mount exceeded its performance budget');
    for (const [kind, budget] of Object.entries(budgets.edits)) {
      const edit = edits[kind];
      assert.ok(edit.medianMs <= budget.medianMs && edit.p90Ms <= budget.p90Ms, kind + ' exceeded its local edit budget');
      assert.ok(edit.maxMutationRecords > 0 && edit.maxMutationRecords <= budgets.maxMutationRecords,
        kind + ' changed unexpected CARD nodes');
    }
    // Interactive chart edits include redraw, whole-source serialization and layout.
    for (const [kind, budget] of Object.entries(budgets.editor)) {
      const {layout: elapsed} = editor[kind];
      assert.ok(elapsed.medianMs <= budget.medianMs && elapsed.p90Ms <= budget.p90Ms,
        kind + ' browser input exceeded its CARD editor commit and layout budget');
    }
  }, {editor:true});
});
