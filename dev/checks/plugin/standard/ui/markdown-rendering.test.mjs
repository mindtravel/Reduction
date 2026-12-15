import assert from 'node:assert/strict';
import { execFileSync, spawnSync } from 'node:child_process';
import { createHash } from 'node:crypto';
import { mkdtemp, mkdir, readdir, readFile, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import path from 'node:path';
import { fileURLToPath, pathToFileURL } from 'node:url';
import test from 'node:test';
import { openPreview } from '../../../support/browser/browser-fixture.mjs';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';

test('the reader, article preview and standalone CLI page assemble the same CARD components', async () => {
  const preview = await openPreview();
  const dir = await mkdtemp(path.join(tmpdir(), 'reduction-article-'));
  try {
    const legacy = 'm0123456789ab.png', picture = '3'.repeat(32), code = '4'.repeat(32), unused = '5'.repeat(32);
    const png = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+aA6kAAAAASUVORK5CYII=', 'base64');
    const contents = 'const answer = 2;';
    const manifest = [], media = {};
    for (const [id, name, type, bytes] of [[legacy,legacy,'image/png',png], [picture,'图片.png','image/png',png],
      [code,'demo.js','text/javascript',Buffer.from(contents)], [unused,'draft.bin','application/octet-stream',Buffer.from('private original')]]) {
      const file = 'attachments/' + id + '/' + name;
      await mkdir(path.join(dir, 'attachments', id), {recursive:true});
      await writeFile(path.join(dir, file), bytes);
      manifest.push({id,name,type,path:file,size:bytes.length,sha256:createHash('sha256').update(bytes).digest('hex')});
      media[id] = 'data:' + type + ';base64,' + bytes.toString('base64');
    }
    const source = '<!doctype html><html><body><h1>组件样张</h1>' +
      '<table data-chart="bar"><tbody><tr><td>一月</td><td>9</td></tr></tbody></table>' +
      '<figure data-card-derived-from="' + code + '"><pre data-card-source="demo.js" data-language="js"><code>' +
      contents + '</code></pre><figcaption><a data-asset="a_' + code + '">原件</a></figcaption></figure>' +
      '<img alt="旧图" data-asset="a_' + legacy + '"><img alt="新图" data-asset="a_' + picture + '">' +
      '<figure><video controls></video><figcaption>录像</figcaption></figure>' +
      '<pre> data-attachment="media:' + unused + '" &lt;img src="media:' + unused + '"&gt;</pre>' +
      '<!-- <a data-attachment="media:' + unused + '">unused</a> --></body></html>';
    const card = path.join(dir, 'card.html'), builder = path.join(dir, 'standalone.html');
    const cli = fileURLToPath(new URL('../../../../build/article/render.mjs', import.meta.url));
    await writeFile(card, source);
    await writeFile(path.join(dir, 'manifest.json'), JSON.stringify(manifest));
    execFileSync(process.execPath, [cli, card, '--html', builder, '--html-only']);
    const packed = await readFile(builder, 'utf8');
    const data = JSON.parse(Buffer.from(/id="article-data" type="text\/plain">([^<]+)/.exec(packed)[1], 'base64'));
    assert.deepEqual(Object.keys(data.media).sort(), [legacy,picture,code].sort());
    const page = await preview.newPage();
    await page.evaluateOnNewDocument(settings => {
      window.Android = {loadSettings:() => JSON.stringify(settings), projectPublicCard:source => source};
    }, previewSettings());
    await page.goto(preview.origin);
    const output = await page.evaluate(async (source, media) => {
      const {mountCard} = await import('/plugins/card/renderer.js');
      const {page} = await import('/js/features/article/article.js');
      const target = document.createElement('div');
      document.body.append(target);
      const resolveAttachment = id => media[id];
      const doc = await new Promise(ready => mountCard(target, source, {ready, resolveAttachment}));
      const reader = doc.body.innerHTML;
      const preview = (await page(source, resolveAttachment)).html;
      return {reader, preview};
    }, source, media);
    const offline = await preview.browser.newPage();
    const requests = [], errors = [];
    offline.on('pageerror', e => errors.push(String(e)));
    offline.on('request', req => requests.push(req.url()));
    await offline.goto(pathToFileURL(builder).href + '#article-image');
    await offline.waitForSelector('html[data-article-height]', {timeout:8000});
    const result = await offline.content();
    const compare = html => page.evaluate(html => {
      const doc = new DOMParser().parseFromString(html, 'text/html');
      return {
        chart:doc.querySelector('.reduction-chart-output')?.textContent, file:doc.querySelector('.card-source-path')?.textContent,
        source:doc.querySelector('[data-card-source] code')?.textContent, download:doc.querySelector('a[download]')?.download,
        original:doc.querySelector('a[download]')?.getAttribute('href'),
        images:Array.from(doc.images, node => [node.alt,node.getAttribute('src')]),
      };
    }, html);
    const expected = {chart:'一月 · 9',file:'demo.js · js',source:contents,download:'demo.js',original:media[code],
      images:[['旧图',media[legacy]], ['新图',media[picture]]]};
    for (const html of [output.reader,output.preview,result]) assert.deepEqual(await compare(html), expected);
    assert.match(output.reader, /<video/);
    for (const html of [output.preview,result]) {
      assert.doesNotMatch(html, /<video/);
      assert.match(html, /<span>录像<\/span>/);
    }
    assert.deepEqual(errors, []);
    assert.deepEqual(requests.filter(url => !url.startsWith('data:') && !url.startsWith(pathToFileURL(builder).href)), []);
    await writeFile(card, source.replace(contents, contents + '<card-private>隐藏</card-private>'));
    const denied = spawnSync(process.execPath, [cli, card, '--html', builder, '--html-only'], {encoding:'utf8'});
    assert.notEqual(denied.status, 0);
    assert.match(denied.stderr, /隐私/);
    assert.equal(await readFile(builder, 'utf8'), packed);
  } finally {
    await preview.close();
    await rm(dir, {recursive:true,force:true});
  }
});

test('the original article preview sample keeps its complete document semantics through article.page', async () => {
  const preview = await openPreview();
  try {
    const source = '# 标题在这里\n\n第一段，**重点**。\n\n## 小节\n\n- 一\n- 二';
    const page = await preview.newPage();
    await page.evaluateOnNewDocument(settings => {
      window.articleProjectionInputs = [];
      window.Android = {
        loadSettings:() => JSON.stringify(settings),
        projectPublicCard(source) { window.articleProjectionInputs.push(source); return source; },
      };
    }, previewSettings());
    await page.goto(preview.origin, {waitUntil:'load'});
    const result = await page.evaluate(async source => {
      const {page:articlePage} = await import('/js/features/article/article.js');
      const {html} = await articlePage(source);
      const document = new DOMParser().parseFromString(html, 'text/html');
      const body = document.querySelector('.article-body');
      body.querySelectorAll('[data-card-copy]').forEach(node => node.remove());
      return {
        projectedInputs:window.articleProjectionInputs,
        title:document.title,
        headings:[...document.querySelectorAll('.article-title')].map(node => node.textContent),
        bodyOrder:[...body.children].map(node => node.tagName),
        paragraphs:[...body.querySelectorAll('p')].map(node => node.textContent),
        subheadings:[...body.querySelectorAll('h2')].map(node => node.textContent),
        strong:[...body.querySelectorAll('strong')].map(node => node.textContent),
        lists:[...body.querySelectorAll('ul')].map(list =>
          [...list.children].map(node => ({tag:node.tagName, text:node.textContent}))),
      };
    }, source);
    // The former cardPreview/cardArticleFrame toggle and its 540px viewport are retired.
    assert.deepEqual(result, {
      projectedInputs:[source], title:'标题在这里', headings:['标题在这里'],
      bodyOrder:['P', 'H2', 'UL'], paragraphs:['第一段，重点。'], subheadings:['小节'],
      strong:['重点'], lists:[[{tag:'LI', text:'一'}, {tag:'LI', text:'二'}]],
    });
    assert.deepEqual(page.previewErrors, []);
  } finally { await preview.close(); }
});

test('chat, Markdown files and article previews preserve the same document structure', async () => {
  const preview = await openPreview();
  try {
    const page = await preview.newPage();
    await page.setViewport({width:390, height:844, deviceScaleFactor:1, isMobile:true});
    await page.evaluateOnNewDocument(settings => {
      window.Android = {loadSettings: () => JSON.stringify(settings), projectPublicCard: source => source};
    }, previewSettings());
    await page.goto(preview.origin, {waitUntil:'load'});
    const source = [
      '    first = "$x+y$"', '', '## 观测记录', '',
      '请键入 `$x+y$`，再计算 \\(x+y\\)。', '',
      '~~~text', '<svg><text>literal drawing</text></svg>', '~~~', '',
      '```js', 'print("$x+y$");', '```', '',
      '```svg', '<svg viewBox="0 0 16 16"><circle cx="8" cy="8" r="7"/></svg>', '```', '',
      '| 项目 | 数量 |', '| --- | ---: |', '| 观测 | 12 |', '',
      '$$\\frac{a}{b}$$', '',
      '[资料](https://example.test/reference)',
    ].join('\n');
    const results = await page.evaluate(async source => {
      const {renderAssistantContent} = await import('/js/ui/ui.js');
      const {default:reader} = await import('/js/features/cards/source-markdown-reader.js');
      const article = await import('/js/features/article/article.js');
      const bubble = document.createElement('div');
      bubble.className = 'bubble markdown';
      renderAssistantContent(bubble, source);
      const target = document.createElement('div');
      document.body.append(target);
      reader.mount(target, {text:source});
      const frame = target.querySelector('iframe');
      await new Promise(resolve => frame.addEventListener('load', resolve, {once:true}));
      const doc = frame.contentDocument;
      const articleDoc = new DOMParser().parseFromString((await article.page(source)).html, 'text/html');
      function structure(root) {
        const clean = root.cloneNode(true);
        clean.querySelectorAll('[data-card-copy]').forEach(el => el.remove());
        return {
          heading: clean.querySelector('h2')?.textContent,
          literal: clean.querySelector('p code')?.textContent,
          code: [...clean.querySelectorAll('pre code')].map(el => el.textContent.trimEnd()),
          formulas: [...clean.querySelectorAll('.katex math annotation')].map(el => el.textContent),
          drawings: clean.querySelectorAll('figure.drawing svg circle').length,
          cells: [...clean.querySelectorAll('tbody td')].map(el => el.textContent),
          url: clean.querySelector('a')?.getAttribute('href'),
        };
      }
      const result = [structure(bubble), structure(doc.body), structure(articleDoc.querySelector('.article-body'))];
      await doc.fonts.ready;
      const fonts = [...doc.fonts].some(font => font.family.includes('KaTeX') && font.status === 'loaded');
      const css = [...doc.styleSheets].map(sheet => sheet.href).filter(Boolean);
      const viewports = doc.querySelectorAll('.text-table-scroll').length;
      const align = doc.defaultView.getComputedStyle(doc.querySelector('td:last-child')).textAlign;
      return {result, fonts, css, viewports, align};
    }, source);
    const expected = {
      heading:'观测记录', literal:'$x+y$',
      code:['first = "$x+y$"', '<svg><text>literal drawing</text></svg>', 'print("$x+y$");'],
      formulas:['x+y', '\\frac{a}{b}'], drawings:1, cells:['观测','12'], url:'https://example.test/reference',
    };
    for (const result of results.result) assert.deepEqual(result, expected);
    assert(results.fonts, 'the sandboxed file reader should load the local KaTeX fonts');
    assert.equal(results.viewports, 1);
    assert.equal(results.align, 'right');
    assert(results.css.some(url => url.endsWith('/css/markdown.css')));
    assert(results.css.some(url => url.endsWith('/vendor/katex/katex.min.css')));
    const scroll = await page.evaluate(async () => {
      const {renderAssistantContent} = await import('/js/ui/ui.js');
      const bubble = document.createElement('div');
      bubble.className = 'markdown';
      bubble.style.width = '230px';
      document.body.append(bubble);
      const table = ['中文说明内容'.repeat(8), '继续记录内容'.repeat(8)];
      const row = values => '| ' + values.join(' | ') + ' |';
      const source = [row(table),row(['---','---']),row(table)].join('\n');
      renderAssistantContent(bubble, source);
      const viewport = bubble.querySelector('.text-table-scroll');
      viewport.scrollLeft = 40;
      const before = viewport.scrollLeft;
      renderAssistantContent(bubble, source + '\n\n还在写。');
      return [before, bubble.querySelector('.text-table-scroll').scrollLeft];
    });
    assert(scroll[0] > 0, 'the fixture must overflow locally');
    assert.equal(scroll[1], scroll[0]);

    const title = await page.evaluate(async () => {
      const {page} = await import('/js/features/article/article.js');
      const {html} = await page('# 比例 $\\frac{a}{b}$ 和 **{{body}}**\n\n结束。');
      const doc = new DOMParser().parseFromString(html, 'text/html');
      return [doc.title, !!doc.querySelector('.article-title math mfrac'),
        doc.querySelector('.article-title strong')?.textContent, doc.querySelector('.article-body p')?.textContent];
    });
    assert.deepEqual(title, ['比例 \\frac{a}{b} 和 {{body}}', true, '{{body}}', '结束。']);
  } finally { await preview.close(); }
});

test('fragmented chat replies keep Markdown structure while streaming, completing and replaying history', async () => {
  const preview = await openPreview();
  try {
    const source = [
      '    leading = 1', '', '## 目录方案', '',
      '| 项目 | 数量 |', '| --- | ---: |',
      '| **知识库** | 37 |', '| **测试** | 25 |', '',
      '## 三处需要你决定', '',
      '**1. 保留格式。** 后续说明。', '',
      '第一行  ', '第二行。', '',
      '~~~python', 'if ready:', '    run()', '~~~',
    ].join('\n');
    const expected = {
      headings:['目录方案', '三处需要你决定'],
      cells:['知识库', '37', '测试', '25'],
      strong:['知识库', '测试', '1. 保留格式。'],
      code:['leading = 1\n', 'if ready:\n    run()\n'],
      hardBreak:true,
    };
    for (const width of [390, 1120]) {
      const page = await preview.newPage();
      await page.setViewport({width, height:900, deviceScaleFactor:1});
      await page.evaluateOnNewDocument(settings => {
        window.Android = {loadSettings:() => JSON.stringify(settings), loadHistory:() => '[]'};
      }, previewSettings());
      await page.goto(preview.origin, {waitUntil:'load'});
      await page.evaluate(async source => {
        const chat = await import('/js/features/chat/chat.js');
        const ui = await import('/js/ui/ui.js');
        const {state} = await import('/js/core/state.js');
        state.messages = [];
        ui.renderAll();
        chat.handleBegin('markdown-whitespace', '显示目录方案');
        for (const token of source) chat.handleToken('markdown-whitespace', token);
      }, source);
      await page.waitForFunction(() => document.querySelectorAll('.bubble.markdown h2').length === 2);
      const structure = () => page.evaluate(() => {
        const bubble = document.querySelector('.bubble.markdown');
        return {
          headings:[...bubble.querySelectorAll('h2')].map(node => node.textContent),
          cells:[...bubble.querySelectorAll('tbody td')].map(node => node.textContent),
          strong:[...bubble.querySelectorAll('strong')].map(node => node.textContent),
          code:[...bubble.querySelectorAll('pre code')].map(node => node.textContent),
          hardBreak:[...bubble.querySelectorAll('p')].some(node =>
            node.textContent === '第一行第二行。' && node.querySelector('br')),
        };
      });
      assert.deepEqual(await structure(), expected, width + 'px streaming');
      await page.evaluate(async source => {
        const chat = await import('/js/features/chat/chat.js');
        chat.handleDone('markdown-whitespace', source);
      }, source);
      assert.deepEqual(await structure(), expected, width + 'px completed');
      await page.evaluate(async source => {
        const {state} = await import('/js/core/state.js');
        const ui = await import('/js/ui/ui.js');
        const {loadHistory} = await import('/js/features/chat/history-store.js');
        window.Android.loadHistory = () => JSON.stringify([{id:'markdown-whitespace', at:1, role:'assistant', content:source}]);
        state.messages = loadHistory();
        ui.renderAll();
      }, source);
      assert.deepEqual(await structure(), expected, width + 'px history');
      assert.deepEqual(page.previewErrors, []);
    }
  } finally { await preview.close(); }
});

test('whole replies, Markdown readers and article previews render one display formula with blank lines inside', async () => {
  const preview = await openPreview();
  try {
    const page = await preview.newPage();
    await page.evaluateOnNewDocument(settings => {
      window.Android = {loadSettings: () => JSON.stringify(settings), projectPublicCard: source => source};
    }, previewSettings());
    await page.goto(preview.origin, {waitUntil: 'load'});
    const result = await page.evaluate(async () => {
      const formula = 'C=\\max_{p(x)} I(X;Y).';
      const source = '$$\n\n' + formula + '\n\n$$';
      const {renderAssistantContent} = await import('/js/ui/ui.js');
      const {default: reader} = await import('/js/features/cards/source-markdown-reader.js');
      const article = await import('/js/features/article/article.js');
      const bubble = document.createElement('div');
      bubble.className = 'bubble markdown';
      renderAssistantContent(bubble, source);
      const target = document.createElement('div');
      document.body.append(target);
      reader.mount(target, {text: source});
      const frame = target.querySelector('iframe');
      await new Promise(resolve => frame.addEventListener('load', resolve, {once: true}));
      const articleDoc = new DOMParser().parseFromString((await article.page(source)).html, 'text/html');
      function summary(root) {
        const clean = root.cloneNode(true);
        clean.querySelectorAll('.katex').forEach(node => node.remove());
        return {
          displays: root.querySelectorAll('.katex-display').length,
          annotations: [...root.querySelectorAll('.katex-display math annotation')].map(node => node.textContent),
          outsideDollars: (clean.textContent.match(/\$/g) || []).length,
        };
      }
      return {
        formula,
        reply: summary(bubble),
        reader: summary(frame.contentDocument.body),
        article: summary(articleDoc.querySelector('.article-body')),
      };
    });
    const expected = {displays: 1, annotations: [result.formula], outsideDollars: 0};
    assert.deepEqual(result.reply, expected);
    assert.deepEqual(result.reader, expected);
    assert.deepEqual(result.article, expected);
    assert.deepEqual(page.previewErrors, []);
  } finally { await preview.close(); }
});

test('CARD 14.1 reports a new long image only after the screenshot succeeds', {
  skip: process.platform === 'win32' && 'The article capture script runs on a POSIX host',
}, async () => {
  const output = await mkdtemp(path.join(tmpdir(), 'article-capture-'));
  try {
    const script = fileURLToPath(new URL('../../../../../plugin/tool/article/resources/harness/render-article.sh', import.meta.url));
    const browser = path.join(output, 'chrome-fixture');
    await writeFile(browser, [
      '.#!/bin/sh',
      'for arg do',
      '  case "$arg" in',
      '    --dump-dom) printf \'<html data-article-height="108"></html>\\n\'; exit 0 ;;',
      '    --screenshot=*) printf \'incomplete screenshot\' > "${arg#--screenshot=}"; exit 42 ;;',
      '  esac',
      'done',
      'exit 99',
    ].join('\n') + '\n', {mode:0o700});
    const previous = path.join(output, 'sample.png');
    await writeFile(previous, 'previous published image');
    const result = spawnSync('sh', [script, 'sample'], {
      input:'<!doctype html><p>New article</p>',
      encoding:'utf8',
      env:{...process.env, CHROME_PATH:browser, REDUCTION_ARTICLE_OUTPUT_DIR:output},
    });
    assert.equal(result.status, 0, result.error?.message ?? result.stderr);
    assert.match(result.stdout, /出图失败/);
    assert.doesNotMatch(result.stdout, /^(?:PATH|SIZE) /m);
    assert.equal(await readFile(previous, 'utf8'), 'previous published image');
    const files = await readdir(output);
    assert.ok(!files.some(name => name.startsWith('.article-')), 'failed capture left staging files');
  } finally {
    await rm(output, {recursive:true, force:true});
  }
});
