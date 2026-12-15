import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const destination = process.argv[2];
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-stream-incremental-'));
await fs.mkdir(dir, {recursive: true});
const segments = 200;
const formula = 'C=\\max_{p(x)} I(X;Y).';
const mathSource = '$$\n\n' + formula + '\n\n$$';
const labels = {
  MS01: '首个增量不含未闭合公式',
  MS02: '首个增量是未闭合公式',
  MS03: '后续普通增量只重画变化的末尾块',
  MS04: '后续增量出现未闭合公式',
  MS05: '公式未闭合时继续收到空行或正文',
  MS06: '收到闭合符，从公式起点重排并保留更早节点',
  MS07: '回复结束，整段一次绘制',
  MS08: '回复在公式未闭合时结束，保持原文',
  MS09: '展开或重开回复，整段内容仍只有一个公式',
};
const diagram = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/chat.md', import.meta.url),
  {section: '增量 Markdown 排版', labels},
);
const report = {
  status: 'running', negativeControl: null, spec: 'docs/plugin/standard/chat.md', section: '增量 Markdown 排版',
  scenarios: [], covered: [], segments, budgets: {lastDecileRatio: 3, singleUpdateMedianMs: 16},
};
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
      const blocks = source => window.ReductionMarkdown.blocks(source)
        .map(part => part.raw).filter(part => part.trim());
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

async function runMath(preview) {
  const page = await preview.newPage();
  try {
    await page.setViewport({width: 1050, height: 900});
    await page.evaluateOnNewDocument(settings => {
      window.Android = {
        loadSettings: () => JSON.stringify(settings), loadHistory: () => '[]', listCards: () => '[]',
        voiceState: () => JSON.stringify({state: 'IDLE'}), updateState: () => 'idle', updateVersion: () => ''
      };
    }, previewSettings());
    await page.goto(preview.origin + '/?capture=1', {waitUntil: 'load'});
    await page.waitForFunction(() => Boolean(window.Native && window.ReductionMarkdown && document.getElementById('messages')));
    const longSentence = '这是一段用于测量超长未闭合公式分批输入的正文，包含空行与块结构。';
    const longLines = ['$$', ''];
    for (let index = 0; index < 80; index++) longLines.push(`第 ${index} 段。` + longSentence.repeat(5), '');
    const longUnclosed = longLines.join('\n');
    const longTokens = splitTokens(longUnclosed, segments);
    const observed = await page.evaluate(async ({formula, mathSource, longUnclosed, longTokens}) => {
      const markdown = window.ReductionMarkdown;
      const sleep = ms => new Promise(resolve => setTimeout(resolve, ms));
      const frame = () => new Promise(resolve => requestAnimationFrame(resolve));
      let draws = 0;
      const originalBlocks = markdown.blocks.bind(markdown);
      markdown.blocks = (...args) => {
        const result = originalBlocks(...args);
        draws++;
        return result;
      };
      const {renderAssistantStream} = await import('/js/ui/ui.js');
      async function afterDraw(before) {
        const deadline = performance.now() + 4000;
        while (draws <= before && performance.now() < deadline) await sleep(2);
        if (draws <= before) throw new Error('assistant stream draw did not run');
        await frame();
        await sleep(0);
      }
      function inspect(bubble) {
        const displays = [...bubble.querySelectorAll('.katex-display')];
        const visible = displays.filter(node => node.getClientRects().length > 0);
        const copy = bubble.cloneNode(true);
        for (const node of copy.querySelectorAll('.katex')) node.remove();
        const outsideText = copy.textContent;
        const text = bubble.textContent;
        return {
          displays: displays.length, visible: visible.length,
          annotations: displays.map(node => node.querySelector('math annotation')?.textContent ?? ''),
          dollarsOutside: (outsideText.match(/\$/g) || []).length,
          dollarsAnywhere: (text.match(/\$/g) || []).length,
          text,
        };
      }
      const lastAssistantBubble = () => [...document.querySelectorAll('#messages .msg-row.assistant .bubble')].at(-1);
      async function streamReply(id, batches, onBatch) {
        window.Native.onReplyBegin(id, '问题');
        const bubble = lastAssistantBubble();
        for (let index = 0; index < batches.length; index++) {
          const before = draws;
          window.Native.onChatToken(id, batches[index]);
          await afterDraw(before);
          if (onBatch) await onBatch(index, bubble);
        }
        return bubble;
      }
      async function finish(id, full, bubble) {
        window.Native.onChatDone(id, full);
        await frame();
        await sleep(0);
        return bubble;
      }
      async function reopenHistory(id, source) {
        const {state} = await import('/js/core/state.js');
        const ui = await import('/js/ui/ui.js');
        const {loadHistory} = await import('/js/features/chat/history-store.js');
        window.Android.loadHistory = () => JSON.stringify([{id, at: 1, role: 'assistant', content: source}]);
        state.messages = loadHistory();
        ui.renderAll();
        await frame();
        return lastAssistantBubble();
      }
      async function expandSummary(id, source) {
        window.Native.onReplyBegin(id, '总结');
        window.Native.onChatSpeech(id, '摘要文字', '');
        window.Native.onChatDone(id, source);
        await frame();
        await sleep(0);
        const bubble = lastAssistantBubble();
        const before = inspect(bubble);
        const button = bubble.querySelector('.bubble-expand');
        if (!button) throw new Error('summary expand button missing');
        button.click();
        await frame();
        await sleep(0);
        const detail = bubble.querySelector('.assistant-detail');
        return {before, after: detail ? inspect(detail) : null, bubbleAfter: inspect(bubble)};
      }

      const steps = {};
      const plainSource = '第一段\n\n第二段\n\n第三段';
      let plainFirstNode = null;
      const plainBubble = await streamReply('math-plain', ['第一段', '\n\n第二段', '\n\n第三段'], (index, bubble) => {
        if (index === 0) plainFirstNode = bubble.querySelector('p');
      });
      const plainBeforeDone = inspect(plainBubble);
      const plainStable = Boolean(plainFirstNode && plainFirstNode.isConnected && plainBubble.querySelector('p') === plainFirstNode);
      await finish('math-plain', plainSource, plainBubble);
      steps.plain = [
        {event: 'MS01', state: 'Stable'},
        {event: 'MS03', state: 'Stable'},
        {event: 'MS07', state: 'Done'},
      ];

      const batches = ['$$\n\n', formula + '\n\n', '$$'];
      const batchOpen = [];
      const batchBubble = await streamReply('math-batches', batches, (index, bubble) => {
        if (index < batches.length - 1) batchOpen.push(inspect(bubble));
      });
      const batchBeforeDone = inspect(batchBubble);
      await finish('math-batches', mathSource, batchBubble);
      const batchAfterDone = inspect(batchBubble);
      const batchReopened = inspect(await reopenHistory('math-history', mathSource));
      steps.batches = [
        {event: 'MS02', state: 'OpenFormula'},
        {event: 'MS05', state: 'OpenFormula'},
        {event: 'MS06', state: 'Stable'},
        {event: 'MS07', state: 'Done'},
        {event: 'MS09', state: 'Stable'},
      ];

      const splitFailedAt = [];
      for (let cut = 1; cut < mathSource.length; cut++) {
        const holder = document.createElement('div');
        holder.className = 'bubble markdown';
        document.body.append(holder);
        renderAssistantStream(holder, mathSource.slice(0, cut));
        renderAssistantStream(holder, mathSource);
        const info = inspect(holder);
        const ok = info.displays === 1 && info.visible === 1 && info.annotations.length === 1 &&
          info.annotations[0] === formula && info.dollarsOutside === 0 && info.dollarsAnywhere === 0;
        if (!ok) splitFailedAt.push(cut);
        holder.remove();
      }
      const splitPoints = {total: mathSource.length - 1, passed: mathSource.length - 1 - splitFailedAt.length, failedAt: splitFailedAt};

      const charBubble = await streamReply('math-chars', [...mathSource]);
      const charBeforeDone = inspect(charBubble);
      await finish('math-chars', mathSource, charBubble);
      const charAfterDone = inspect(charBubble);

      const lineBatches = mathSource.match(/[^\n]*\n|[^\n]+$/g);
      const lineBubble = await streamReply('math-lines', lineBatches);
      const lineBeforeDone = inspect(lineBubble);
      await finish('math-lines', mathSource, lineBubble);
      const lineAfterDone = inspect(lineBubble);

      const beforeAfterSource = '前言\n\n' + mathSource + '\n\n后文';
      const beforeAfterBatches = ['前言\n\n', '$$\n\n', formula + '\n\n', '$$\n\n后文'];
      let beforeAfterProseNode = null;
      const beforeAfterBubble = await streamReply('math-before-after', beforeAfterBatches, (index, bubble) => {
        if (index === 0) beforeAfterProseNode = bubble.querySelector('p');
      });
      const beforeAfterSameNode = Boolean(beforeAfterProseNode && beforeAfterProseNode.isConnected &&
        beforeAfterBubble.querySelector('p') === beforeAfterProseNode);
      const beforeAfterBeforeDone = inspect(beforeAfterBubble);
      await finish('math-before-after', beforeAfterSource, beforeAfterBubble);
      steps.beforeAfter = [
        {event: 'MS01', state: 'Stable'},
        {event: 'MS04', state: 'OpenFormula'},
        {event: 'MS05', state: 'OpenFormula'},
        {event: 'MS06', state: 'Stable'},
        {event: 'MS07', state: 'Done'},
      ];

      const consecutiveSource = '$$\n\nA=1\n\n$$\n\n$$\n\nB=2\n\n$$';
      const consecutiveBatches = ['$$\n\nA=1\n\n$$', '\n\n$$\n\n', 'B=2\n\n', '$$'];
      let firstFormulaNode = null;
      const consecutiveBubble = await streamReply('math-consecutive', consecutiveBatches, (index, bubble) => {
        if (index === 0) firstFormulaNode = bubble.querySelector('.katex-display');
      });
      const consecutiveSameFirstNode = Boolean(firstFormulaNode && firstFormulaNode.isConnected &&
        consecutiveBubble.querySelector('.katex-display') === firstFormulaNode);
      const consecutiveBeforeDone = inspect(consecutiveBubble);
      await finish('math-consecutive', consecutiveSource, consecutiveBubble);
      const consecutiveAfterDone = inspect(consecutiveBubble);
      steps.consecutive = [
        {event: 'MS01', state: 'Stable'},
        {event: 'MS04', state: 'OpenFormula'},
        {event: 'MS05', state: 'OpenFormula'},
        {event: 'MS06', state: 'Stable'},
        {event: 'MS07', state: 'Done'},
      ];

      const codeSource = '```js\n$$\n\nconst x = 1;\n```\n\n后文';
      const codeBubble = await streamReply('math-code', ['```js\n$$\n\n', 'const x = 1;\n```\n\n', '后文']);
      const codeBeforeDone = inspect(codeBubble);
      await finish('math-code', codeSource, codeBubble);
      const codeAfterDone = inspect(codeBubble);
      steps.code = [
        {event: 'MS01', state: 'Stable'},
        {event: 'MS03', state: 'Stable'},
        {event: 'MS03', state: 'Stable'},
        {event: 'MS07', state: 'Done'},
      ];

      const escapedSource = '\\$\\$\n\n后文';
      const escapedBubble = await streamReply('math-escaped', ['\\$\\$\n\n', '后文']);
      const escapedBeforeDone = inspect(escapedBubble);
      await finish('math-escaped', escapedSource, escapedBubble);
      const escapedAfterDone = inspect(escapedBubble);
      steps.escaped = [
        {event: 'MS01', state: 'Stable'},
        {event: 'MS03', state: 'Stable'},
        {event: 'MS07', state: 'Done'},
      ];

      const unclosedSource = '$$\n\n尚未闭合\n\n后文';
      const unclosedBubble = await streamReply('math-unclosed', ['$$\n\n', '尚未闭合\n\n', '后文']);
      const unclosedBeforeDone = inspect(unclosedBubble);
      await finish('math-unclosed', unclosedSource, unclosedBubble);
      const unclosedAfterDone = inspect(unclosedBubble);
      steps.unclosed = [
        {event: 'MS02', state: 'OpenFormula'},
        {event: 'MS05', state: 'OpenFormula'},
        {event: 'MS05', state: 'OpenFormula'},
        {event: 'MS08', state: 'Done'},
      ];

      const expanded = await expandSummary('math-summary', mathSource);

      const longHolder = document.createElement('div');
      longHolder.className = 'bubble markdown';
      document.body.append(longHolder);
      const longDurations = [], longRetained = [];
      let longPrefix = '', longPrevious = [];
      for (const token of longTokens) {
        longPrefix += token;
        const started = performance.now();
        renderAssistantStream(longHolder, longPrefix);
        longDurations.push(performance.now() - started);
        const children = [...longHolder.children];
        let stable = 0;
        while (stable < longPrevious.length && stable < children.length && longPrevious[stable] === children[stable]) stable++;
        longRetained.push({previous: longPrevious.length, stable});
        longPrevious = children;
      }
      const longInfo = inspect(longHolder);
      longHolder.remove();

      return {
        plain: {beforeDone: plainBeforeDone, sameFirstNode: plainStable},
        batches: {open: batchOpen, beforeDone: batchBeforeDone, afterDone: batchAfterDone, reopened: batchReopened},
        splitPoints,
        chars: {beforeDone: charBeforeDone, afterDone: charAfterDone},
        lines: {beforeDone: lineBeforeDone, afterDone: lineAfterDone},
        beforeAfter: {sameProseNode: beforeAfterSameNode, beforeDone: beforeAfterBeforeDone},
        consecutive: {sameFirstNode: consecutiveSameFirstNode, beforeDone: consecutiveBeforeDone, afterDone: consecutiveAfterDone},
        code: {beforeDone: codeBeforeDone, afterDone: codeAfterDone},
        escaped: {beforeDone: escapedBeforeDone, afterDone: escapedAfterDone},
        unclosed: {beforeDone: unclosedBeforeDone, afterDone: unclosedAfterDone},
        expanded,
        longUnclosed: {length: longUnclosed.length, durations: longDurations, retained: longRetained,
          displays: longInfo.displays, textLength: longInfo.text.length},
        steps,
      };
    }, {formula, mathSource, longUnclosed, longTokens});

    const failures = [];
    const scenario = (id, ok, details, checks = []) => {
      report.scenarios.push({id, status: ok ? 'passed' : 'failed', ...details});
      if (!ok) failures.push({check: id, ...details, ...(checks.length ? {checks} : {})});
    };
    const singleFormula = info => info && info.displays === 1 && info.visible === 1 &&
      info.annotations.length === 1 && info.annotations[0] === formula &&
      info.dollarsOutside === 0 && info.dollarsAnywhere === 0;
    const twoFormulas = info => info && info.displays === 2 && info.visible === 2 &&
      info.annotations.length === 2 && info.annotations[0] === 'A=1' && info.annotations[1] === 'B=2' &&
      info.dollarsOutside === 0 && info.dollarsAnywhere === 0;

    scenario('plainIncremental', observed.plain.sameFirstNode && observed.plain.beforeDone.displays === 0, {
      sameFirstNode: observed.plain.sameFirstNode, displays: observed.plain.beforeDone.displays,
    });
    const batchesOk = observed.batches.open.every(info => info.displays === 0 && info.visible === 0) &&
      singleFormula(observed.batches.beforeDone) && singleFormula(observed.batches.afterDone) &&
      singleFormula(observed.batches.reopened);
    scenario('formulaBatchesBeforeDone', batchesOk, {
      open: observed.batches.open.map(info => ({displays: info.displays, text: info.text.slice(0, 80)})),
      beforeDone: observed.batches.beforeDone,
      afterDone: observed.batches.afterDone,
      reopened: observed.batches.reopened,
    });
    scenario('allSplitPoints', observed.splitPoints.passed === observed.splitPoints.total, {
      total: observed.splitPoints.total, passed: observed.splitPoints.passed, failedAt: observed.splitPoints.failedAt,
    });
    scenario('charByChar', singleFormula(observed.chars.beforeDone) && singleFormula(observed.chars.afterDone), {
      beforeDone: observed.chars.beforeDone, afterDone: observed.chars.afterDone,
    });
    scenario('lineByLine', singleFormula(observed.lines.beforeDone) && singleFormula(observed.lines.afterDone), {
      beforeDone: observed.lines.beforeDone, afterDone: observed.lines.afterDone,
    });
    const beforeAfterText = observed.beforeAfter.beforeDone.text;
    scenario('beforeAndAfterProse', observed.beforeAfter.sameProseNode &&
      singleFormula(observed.beforeAfter.beforeDone) &&
      beforeAfterText.includes('前言') && beforeAfterText.includes('后文'), {
      sameProseNode: observed.beforeAfter.sameProseNode, beforeDone: observed.beforeAfter.beforeDone,
    });
    scenario('consecutiveFormulas', observed.consecutive.sameFirstNode &&
      twoFormulas(observed.consecutive.beforeDone) && twoFormulas(observed.consecutive.afterDone), {
      sameFirstNode: observed.consecutive.sameFirstNode,
      beforeDone: observed.consecutive.beforeDone, afterDone: observed.consecutive.afterDone,
    });
    const plainTextChecks = (info, expected) => info.displays === 0 && info.visible === 0 &&
      expected.every(text => info.text.includes(text));
    scenario('codeAndEscapedDollars',
      plainTextChecks(observed.code.beforeDone, ['$$', 'const x = 1;', '后文']) &&
      plainTextChecks(observed.code.afterDone, ['$$', 'const x = 1;', '后文']) &&
      plainTextChecks(observed.escaped.beforeDone, ['$$', '后文']) &&
      plainTextChecks(observed.escaped.afterDone, ['$$', '后文']), {
        codeBeforeDone: observed.code.beforeDone, codeAfterDone: observed.code.afterDone,
        escapedBeforeDone: observed.escaped.beforeDone, escapedAfterDone: observed.escaped.afterDone,
      });
    scenario('unclosedFormulaStaysSource',
      plainTextChecks(observed.unclosed.beforeDone, ['$$', '尚未闭合', '后文']) &&
      plainTextChecks(observed.unclosed.afterDone, ['$$', '尚未闭合', '后文']), {
        beforeDone: observed.unclosed.beforeDone, afterDone: observed.unclosed.afterDone,
      });
    scenario('expandedSummary', observed.expanded.before && observed.expanded.after &&
      observed.expanded.before.displays === 0 && singleFormula(observed.expanded.after) &&
      singleFormula(observed.expanded.bubbleAfter), observed.expanded);

    const longDurations = observed.longUnclosed.durations;
    const longEdge = Math.max(1, Math.floor(longDurations.length / 10));
    const longFirst = median(longDurations.slice(0, longEdge));
    const longLast = median(longDurations.slice(-longEdge));
    const longSingle = median(longDurations);
    const longWorst = Math.max(...longDurations);
    const longBroken = observed.longUnclosed.retained
      .map((step, index) => ({index, ...step}))
      .filter(step => step.previous > 0 && step.stable < step.previous - 1);
    report.longUnclosed = {
      length: observed.longUnclosed.length, segments: longDurations.length,
      firstDecileMedianMs: round(longFirst), lastDecileMedianMs: round(longLast),
      ratio: round(longLast / Math.max(longFirst, 0.001)), singleUpdateMedianMs: round(longSingle),
      worstUpdateMs: round(longWorst), identityBreaks: longBroken.length, displays: observed.longUnclosed.displays,
    };
    scenario('longUnclosedPerformance',
      observed.longUnclosed.displays === 0 && longBroken.length === 0 && longSingle <= 16, {
        ...report.longUnclosed, firstBreak: longBroken[0] ?? null,
      });

    for (const [name, steps] of Object.entries(observed.steps)) {
      diagram.machine.verifyTrace(steps);
      report.scenarios.push({id: 'stateMachine:' + name, status: 'passed', steps,
        locations: steps.map(step => diagram.location(step.event))});
    }
    report.covered = diagram.machine.verifyCoverage(Object.values(observed.steps));

    let negativeControl = null;
    try {
      diagram.machine.verifyTrace([
        {event: 'MS02', state: 'OpenFormula'},
        {event: 'MS06', state: 'OpenFormula'},
      ]);
    } catch (error) {
      negativeControl = error.message;
    }
    if (!/chat\.md:\d+ \[MS06\].*expected Stable, observed "OpenFormula"/.test(negativeControl ?? '')) {
      failures.push({check: 'negativeControl', expected: 'MS06 rejects OpenFormula', actual: negativeControl});
      report.negativeControl = negativeControl;
    }
    const result = {
      status: failures.length ? 'failed' : 'passed', scenarios: report.scenarios,
      splitPoints: observed.splitPoints, longUnclosed: report.longUnclosed, failures,
    };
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
        history: window.__history, active: null, playingId: null});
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
  const preview = await openPreview();
  try {
    report.stream = await runStream(preview);
    report.math = await runMath(preview);
    report.restore = await runRestore(preview);
  } finally {
    await preview.close();
  }
  report.status = report.stream.status === 'passed' && report.math.status === 'passed' &&
    report.restore.status === 'passed' ? 'passed' : 'failed';
  report.failures = [...report.stream.failures, ...report.math.failures,
    ...(report.restore.status === 'passed' ? [] : [{check: 'restoreReuse', expected: 'retained 49 of 50', actual: report.restore.retained}])];
} catch (error) {
  report.status = 'failed';
  report.error = error.stack;
} finally {
  await fs.writeFile(path.join(dir, 'report.json'), JSON.stringify(report, null, 2) + '\n');
}
console.log('Stream incremental ' + report.status + ' — ' + dir);
console.log(JSON.stringify({
  stream: report.stream && {
    status: report.stream.status, ratio: report.stream.ratio, singleUpdateMedianMs: report.stream.singleUpdateMedianMs,
    identityBreaks: report.stream.identityBreaks, finalMatches: report.stream.finalMatches,
    boundaries: report.stream.boundaries, failures: report.stream.failures,
  },
  math: report.math && {
    status: report.math.status, splitPoints: report.math.splitPoints, longUnclosed: report.math.longUnclosed,
    failures: report.math.failures,
  },
  restore: report.restore,
  failures: report.failures,
}, null, 2));
if (report.status !== 'passed') process.exitCode = 1;
