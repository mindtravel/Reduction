import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';

const destination = process.argv[2];
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-stream-incremental-'));
await fs.mkdir(dir, {recursive: true});
const segments = 200;
const report = {status: 'running', segments, budgets: {lastDecileRatio: 3, singleUpdateMedianMs: 16}};
const median = values => {
  const ordered = [...values].sort((a, b) => a - b), middle = ordered.length >> 1;
  return ordered.length % 2 ? ordered[middle] : (ordered[middle - 1] + ordered[middle]) / 2;
};
const round = value => Math.round(value * 1000) / 1000;

function answerSource() {
  const sentence = '这是一段用于测量流式输出的中文长回答，包含标点与列表以及代码公式等块结构。';
  const lines = ['# 长回答标题', ''];
  for (let index = 0; index < 80; index++) lines.push(`第 ${index} 段。` + sentence.repeat(5), '');
  lines.push('- 列表第一项', '  续行说明必须留在同一个列表项里', '- 列表第二项', '');
  lines.push('```js', 'const first = 1;', '', 'const second = first + 1;', 'console.log(second);', '```', '');
  lines.push('$$', 'E = mc^2', '$$', '');
  lines.push('| 项目 | 数量 |', '| --- | --- |', '| 段落 | 80 |', '');
  for (let index = 0; index < 80; index++) lines.push(`后续第 ${index} 段。` + sentence.repeat(5), '');
  lines.push('结尾段落。');
  return lines.join('\n');
}

function splitTokens(text, count) {
  const step = text.length / count, tokens = [];
  for (let index = 0; index < count; index++) tokens.push(text.slice(Math.floor(index * step), Math.floor((index + 1) * step)));
  return tokens;
}

async function runStream(preview) {
  const page = await preview.newPage();
  try {
    await page.setViewport({width: 1050, height: 780});
    await page.evaluateOnNewDocument(settings => {
      window.Android = {
        loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]', listCards: () => '[]',
        voiceState: () => JSON.stringify({state: 'IDLE'}), updateState: () => 'idle', updateVersion: () => ''
      };
    }, previewSettings());
    await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
    await page.waitForFunction(() => Boolean(window.Native && window.ReductionMarkdown && document.getElementById('messages')));
    const full = answerSource(), tokens = splitTokens(full, segments);
    const observed = await page.evaluate(async ({full, tokens}) => {
      const markdown = window.ReductionMarkdown, marks = [];
      const time = method => function (...args) {
        const started = performance.now();
        const result = method.apply(this, args);
        if (window.__streamProbe.active) marks.push(performance.now() - started);
        return result;
      };
      markdown.render = time(markdown.render);
      if (typeof markdown.blocks === 'function') markdown.blocks = time(markdown.blocks);
      window.__streamProbe = {active: false};
      const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
      const id = 'stream-incremental';
      window.Native.onReplyBegin(id, '显示长回答');
      const bubble = document.querySelector('#messages .msg-row.assistant .bubble');
      const durations = [], textLengths = [], retained = [];
      let previous = [];
      window.__streamProbe.active = true;
      for (const token of tokens) {
        marks.length = 0;
        window.Native.onChatToken(id, token);
        const deadline = performance.now() + 200;
        while (!marks.length && performance.now() < deadline) await sleep(4);
        await new Promise(resolve => requestAnimationFrame(resolve));
        const used = marks.splice(0);
        durations.push(used.reduce((sum, value) => sum + value, 0));
        textLengths.push(bubble.textContent.length);
        const children = [...bubble.children];
        let stable = 0;
        while (stable < previous.length && stable < children.length && previous[stable] === children[stable]) stable++;
        retained.push({previous: previous.length, stable});
        previous = children;
      }
      window.__streamProbe.active = false;
      window.Native.onChatDone(id, full);
      const finalHtml = bubble.innerHTML;
      const {renderAssistantContent} = await import('/js/ui/ui.js');
      const reference = document.createElement('div');
      reference.className = 'bubble markdown';
      renderAssistantContent(reference, full);
      return {durations, textLengths, retained, finalMatches: finalHtml === reference.innerHTML,
        finalLength: finalHtml.length, referenceLength: reference.innerHTML.length,
        headings: bubble.querySelectorAll('h1, h2').length, sections: bubble.children.length};
    }, {full, tokens});
    const edge = Math.max(1, Math.floor(segments / 10));
    const first = median(observed.durations.slice(0, edge));
    const last = median(observed.durations.slice(-edge));
    const single = median(observed.durations);
    const worst = Math.max(...observed.durations);
    const brokenIdentity = observed.retained
      .map((step, index) => ({index, ...step}))
      .filter(step => step.previous > 0 && step.stable < step.previous - 1);
    const result = {
      status: 'passed', firstDecileMedianMs: round(first), lastDecileMedianMs: round(last), ratio: round(last / Math.max(first, 0.001)),
      singleUpdateMedianMs: round(single), worstUpdateMs: round(worst), finalMatches: observed.finalMatches,
      finalLength: observed.finalLength, referenceLength: observed.referenceLength,
      identityBreaks: brokenIdentity.length, firstBreak: brokenIdentity[0] ?? null,
      textLength: observed.textLengths.at(-1) ?? 0, blocks: observed.sections,
    };
    const boundaries = await page.evaluate(() => {
      const blocks = source => window.ReductionMarkdown.blocks(source).filter(part => part.trim());
      const code = blocks('```js\nconst a = 1;\n\nconst b = 2;\n```\n\nafter');
      const list = blocks('- one\n  continued\n- two\n\nafter');
      const openFormula = blocks('$$\nE=mc^2');
      const closedFormula = blocks('$$\nE=mc^2\n$$\n\nafter');
      return {codeTokens: code.length, codeKeepsBlankLine: code[0].includes('\n\n'),
        listTokens: list.length, listKeepsContinuation: list[0].includes('continued'),
        openFormulaTokens: openFormula.length, openFormulaStaysText: openFormula[0].includes('$$'),
        closedFormulaTokens: closedFormula.length};
    });
    result.boundaries = boundaries;
    const failures = [];
    if (result.ratio > 3) failures.push({check: 'lastDecileRatio', expected: '<= 3', actual: result.ratio});
    if (result.singleUpdateMedianMs > 16) failures.push({check: 'singleUpdateMedianMs', expected: '<= 16', actual: result.singleUpdateMedianMs});
    if (result.identityBreaks > 0) failures.push({check: 'completedBlocksIdentity', expected: 0, actual: result.identityBreaks, first: result.firstBreak});
    if (!result.finalMatches) failures.push({check: 'finalDomMatchesOneShot', expected: true, actual: false});
    if (boundaries.codeTokens !== 2 || !boundaries.codeKeepsBlankLine)
      failures.push({check: 'codeBlockKeepsBlankLine', expected: '2 tokens, blank line inside fence', actual: boundaries});
    if (boundaries.listTokens !== 2 || !boundaries.listKeepsContinuation)
      failures.push({check: 'listKeepsContinuation', expected: '2 tokens, continuation inside item', actual: boundaries});
    if (boundaries.openFormulaTokens !== 1 || !boundaries.openFormulaStaysText || boundaries.closedFormulaTokens !== 2)
      failures.push({check: 'unclosedFormulaStaysText', expected: 'open 1 token, closed 2 tokens', actual: boundaries});
    result.failures = failures;
    if (failures.length) result.status = 'failed';
    return result;
  } finally {
    await page.browserContext().close();
  }
}

async function runRestore(preview) {
  const page = await preview.newPage();
  try {
    await page.setViewport({width: 1120, height: 900});
    const history = Array.from({length: 50}, (_, index) => ({
      id: 'restore-' + index, at: index + 1, role: index % 2 ? 'assistant' : 'user',
      content: (index % 2 ? '回答 ' : '问题 ') + index,
    }));
    await page.evaluateOnNewDocument(({settings, history}) => {
      window.__history = history;
      window.Android = {loadSettings: () => JSON.stringify(settings), loadHistory: () => JSON.stringify(window.__history), listCards: () => '[]'};
    }, {settings: previewSettings(), history});
    await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
    await page.waitForFunction(() => document.querySelectorAll('#messages > .msg-row').length === 50);
    const observed = await page.evaluate(async history => {
      document.documentElement.classList.add('desktop-client');
      const before = [...document.querySelectorAll('#messages > .msg-row')];
      const next = history.map((row, index) => index === 25 ? {...row, content: row.content + '（已更新）'} : row);
      window.__history = [...next, {id: 'restore-new', at: 999, role: 'user', content: '新消息'}];
      window.ReductionChatStream.applySnapshot({signal: 'chatSnapshot', epoch: 'restore', sequence: 1,
        history: window.__history, active: null, speaking: false});
      await new Promise(resolve => requestAnimationFrame(resolve));
      const after = [...document.querySelectorAll('#messages > .msg-row')];
      return {rows: after.length, retained: after.filter(row => before.includes(row)).length,
        changedReplaced: after[25] !== before[25], changedText: after[25]?.textContent ?? '',
        newShown: after.some(row => row.textContent.includes('新消息'))};
    }, history);
    observed.status = observed.rows === 51 && observed.retained === 49 && observed.changedReplaced &&
      observed.changedText.includes('（已更新）') && observed.newShown ? 'passed' : 'failed';
    return observed;
  } finally {
    await page.browserContext().close();
  }
}

try {
  const preview = await openPreview({sourceAssets: process.env.REDUCTION_TEST_SOURCE_ASSETS !== '0'});
  try {
    report.stream = await runStream(preview);
    report.restore = await runRestore(preview);
  } finally {
    await preview.close();
  }
  report.status = report.stream.status === 'passed' && report.restore.status === 'passed' ? 'passed' : 'failed';
  report.failures = [...report.stream.failures,
    ...(report.restore.status === 'passed' ? [] : [{check: 'restoreReuse', expected: 'retained 49 of 50', actual: report.restore.retained}])];
} catch (error) {
  report.status = 'failed';
  report.error = error.stack;
} finally {
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
console.log('Stream incremental ' + report.status + ' — ' + dir);
console.log(JSON.stringify({stream: report.stream, restore: report.restore, failures: report.failures}, null, 2));
if (report.status !== 'passed') process.exitCode = 1;
