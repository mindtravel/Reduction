import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdir, readFile, readdir, writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import test from 'node:test';
import {buildRoutes, graph, loadRoutes, mermaid} from '../../routes.mjs';
import {withCardPage} from './browser-test.mjs';
import {defineMachine} from '../../../../../../dev/checks/support/model/model.mjs';

const root = fileURLToPath(new URL('../../../../../../', import.meta.url));
const read = file => readFile(path.join(root, file), 'utf8');
const desktop = 'app/desktop-host/src/';
const android = 'platform/android/src/web/';
const renderer = 'app/desktop-host/card/render/export.mjs';
const assets = 'build/generated/webAssets/';
const snapshot = 'plugin/standard/cards/privacy/src/CardExportSource.kt';

function routingMachine(model, edges) {
  return defineMachine({
    initial:'original', states:[...graph(model).nodes.keys()],
    terminal:['read', ...[...model.formats.keys()].map(id => 'out_' + id), ...[...model.profiles.keys()].map(id => 'profile_' + id)],
    transitions:edges.map(([from,to]) => ({from, event:to, to})),
  });
}

function deliveryPath(model, kind, host, format) {
  assert.ok(model.kinds.includes(kind), 'Unknown component ' + kind);
  const route = model.formats.get(format);
  if (!route?.hosts.includes(host)) throw Error('Unsupported export: ' + host + '/' + format);
  return ['original','in_' + kind,...route.steps];
}

function verifyMatrix(model, machine, actual) {
  const paths = [];
  for (const [host, routes] of Object.entries(actual)) {
    const enabled = [...model.formats.values()].filter(route => route.hosts.includes(host));
    assert.deepEqual(routes.map(route => route.id), enabled.map(route => route.id), host + ' advertised formats');
    for (const route of enabled) {
      if (route.mime === 'application/zip') assert.equal(route.pipeline, 'archive');
      if (route.mime === 'text/markdown') assert.equal(route.pipeline, 'markdown');
      if (route.mime === 'text/html') { assert.equal(route.pipeline, 'html'); assert.equal(route.view ?? null, null); }
      if (route.mime.startsWith('image/') || route.mime === 'application/pdf') assert.equal(route.view, 'static');
    }
    for (const kind of model.kinds) {
      for (const route of model.formats.values()) {
        const native = routes.find(item => item.id === route.id);
        if (!native) {
          assert.throws(() => deliveryPath(model, kind, host, route.id), /Unsupported export/);
          continue;
        }
        assert.equal(native.pipeline, route.pipeline);
        assert.equal(native.view ?? null, route.view ?? null);
        const steps = deliveryPath(model, kind, host, route.id);
        assert.deepEqual(machine.uniquePath('in_' + kind, 'out_' + route.id), steps.slice(1),
          'Missing, duplicate or bypassed path: ' + [kind, host, route.id].join(' / '));
        assert.equal(machine.uniquePath('read', 'out_' + route.id), null, 'Author view reached a public encoder');
        assert.deepEqual(machine.replay(steps.slice(1)), steps);
        paths.push({kind, host, format:route.id, steps});
      }
      for (const profile of model.profiles.values()) {
        assert.deepEqual(machine.uniquePath('in_' + kind, 'profile_' + profile.id), ['in_' + kind,...profile.steps]);
      }
    }
    for (const route of enabled) assert.deepEqual(machine.uniquePath('sidecar', 'out_' + route.id), ['sidecar',...route.steps]);
  }
  return paths;
}

test('every attachment kind has one authorized path to each export advertised by the production routers', async t => {
  const model = await loadRoutes();
  assert.equal(model.formats.get('html')?.pipeline, 'html');
  const {nodes, edges} = graph(model);
  const resultDir = path.dirname(process.env.CARD_ATTACHMENT_FIXTURES || path.join(root, 'plugin/standard/cards/format/build/card-suite/attachments.json'));
  const actual = JSON.parse(await readFile(path.join(resultDir,'export-routes-observed.json'), 'utf8'));
  assert.deepEqual(Object.keys(actual).sort(), ['android','windows']);
  const machine = routingMachine(model, edges);
  assert.equal(machine.topologicalOrder().length, nodes.size, 'A delivery snapshot must have an acyclic route graph');
  const paths = verifyMatrix(model, machine, actual);
  const {witnesses, unreachableStates, deadlocks} = machine.coverage();
  assert.deepEqual(unreachableStates, []);
  assert.deepEqual(deadlocks, []);
  assert.equal(witnesses.length, edges.length);
  assert.throws(() => verifyMatrix(model, routingMachine(model, [...edges, ['body','out_pdf']]), actual), /Multiple paths/);
  assert.throws(() => verifyMatrix(model, routingMachine(model, [...edges, ['components','out_png']]), actual), /Multiple paths/);
  const input = {schema:1,kinds:model.kindNames,rules:model.rules};
  assert.throws(() => buildRoutes({...input,rules:[model.rules[0], ...model.rules]}, {formats:[...model.formats.values()]}), /Duplicate input/);
  const shadowed = [...model.rules.slice(0,-1), {kind:'text', mime:['text/plain']}, model.rules.at(-1)];
  assert.throws(() => buildRoutes({...input,rules:shadowed}, {formats:[...model.formats.values()]}), /Unreachable MIME/);
  assert.throws(() => buildRoutes(input, {formats:[...model.formats.values(),model.formats.get('png')]}), /Duplicate export/);
  const alias = {...model.formats.get('jpg'), id:'jpeg'};
  assert.throws(() => buildRoutes(input, {formats:[...model.formats.values(),alias]}), /Duplicate export MIME/);
  assert.throws(() => buildRoutes(input, {formats:[...model.formats.values()],profiles:[{id:'new',format:'zip',label:'bad'}]}), /no static visual encoder/);
  await writeFile(path.join(resultDir, 'routes.json'), JSON.stringify({
    nodes:Object.fromEntries(nodes), edges, paths, witnesses,
    profiles:[...model.profiles.values()].map(({id, format, steps}) => ({id, format, steps}))
  }, null, 2) + '\n');
  t.diagnostic(paths.length + ' supported attachment/host/format paths; unsupported paths rejected.');
});

const desktopExporter = 'plugin/standard/cards/tools/src/CardFileOperations.kt';
const gates = [
  {call:/\.confirmPrivateJpgSnapshot\s*\(/, owners:[desktopExporter, snapshot]},
  {call:/\bCardArchive\.writePdf\s*\(/, owners:[desktopExporter, android+'CardExport.kt']},
  {call:/\bCardArchive\.writeMarkdown\s*\(/, owners:[desktopExporter]},
  {call:/\bfrom\s+markdown_export\s+import\s+convert\b/, owners:['app/desktop-host/card/files.py']},
  {call:/\bpage\.pdf\s*\(/, owners:[renderer], domains:['app/desktop-host/card/','dev/build/article/',assets+'plugins/card/']},
  {call:/\bcallBridge\(\s*['"]stageCardAttachment['"]/, owners:[assets+'js/features/cards/attachment-insertion.js']},
  {call:/\bcallBridge\(\s*['"]saveCardMedia['"]/, owners:[]},
  {call:/\bcallBridge\(\s*['"]submitCardWrite['"]/, owners:[assets+'js/features/cards/card-write.js']},
  {call:/\b(?:callBridge\(\s*['"]|@JavascriptInterface\s+fun\s+|"(?=[a-z]))(?:saveCard|autosaveCard|deleteCard|moveCardAtRevision|trashCardAtRevision|restoreCardFromTrash|cardLifecycleRevision)(?:['"]|\()/, owners:[]},
];
function checkOwner(file, text) {
  for (const {call, owners, domains} of gates) if ((!domains || domains.some(dir => file.startsWith(dir))) && call.test(text)) {
    assert.ok(owners.includes(file), 'Unregistered CARD delivery edge: ' + file + ' uses ' + call);
  }
}

test('the production image/print worker rejects other pipelines and a mismatched view before opening a browser', () => {
  for (const request of [{format:'zip'}, {format:'markdown'}, {format:'html',view:'static'},
    {format:'png',pipeline:'archive'}, {format:'unregistered'}]) {
    const result = spawnSync(process.execPath, [renderer], {cwd:root, input:JSON.stringify(request), encoding:'utf8'});
    assert.equal(result.status, 1);
    assert.match(result.stderr, /此格式无法走 CARD 视觉导出路径/);
  }
});

test('visual encoding requires the host asset set before attempting to launch Chromium', () => {
  const result = spawnSync(process.execPath, [renderer], {
    cwd:root, input:JSON.stringify({format:'png', modules:{}}), encoding:'utf8',
  });
  assert.equal(result.status, 1);
  assert.match(result.stderr, /缺少宿主渲染资源/);
});

function checkHostEntry(file, source, formats) {
  const commit = file === desktopExporter ? /snapshot\.publish\s*\{/ : /\.requireCurrent\s*\(/;
  for (const call of [/CardExportRoutes\.requireFor\s*\(/,/\.publicExportSnapshot\s*\(/,commit,/CardArchive\.writePdf\s*\(/]) {
    assert.match(source, call, 'Missing mandatory CARD delivery edge in ' + file);
  }
  for (const match of source.matchAll(/\b(?:setOf|listOf|mapOf)\(([^()]+)\)/g)) {
    const keys = [...match[1].matchAll(/"([a-z]+)"/g)].map(token => token[1]).filter(key => formats.has(key));
    assert.ok(new Set(keys).size < 2, 'Host redeclared export formats in ' + file + ': ' + keys.join(', '));
  }
}

async function walk(dir, visit) {
  for (const entry of await readdir(path.join(root, dir), {withFileTypes:true})) {
    const file = dir + '/' + entry.name;
    if (entry.isDirectory() && !['vendor','node_modules','build','__pycache__'].includes(entry.name)) await walk(file, visit);
    else if (entry.isFile() && /\.(kt|java|py|m?js)$/.test(entry.name) && !entry.name.includes('.min.')) await visit(file);
  }
}

test('public delivery adapters enter the shared router and snapshot before invoking their writers', async () => {
  const {formats} = await loadRoutes();
  for (const file of [desktopExporter, android+'CardExport.kt']) {
    const src = await read(file);
    checkHostEntry(file, src, formats);
    assert.throws(() => checkHostEntry(file, src.replaceAll('.publicExportSnapshot(', '.readRawCard('), formats), /mandatory CARD/);
    assert.throws(() => checkHostEntry(file, src + '\nval localFormats = listOf("png","pdf")', formats), /redeclared export/);
  }
  const exporter = await read(desktopExporter);
  const checkDesktop = code => {
    const entry = code.match(/fun exportFromDesktop\([\s\S]*?\n    \}/)?.[0] ?? '';
    assert.doesNotMatch(entry, /\btool\s*\(|\.execute\s*\(/, 'Desktop must call internal methods directly');
    assert.match(entry, /\bcopyPublic\(/);
    assert.match(entry, /\.confirmPrivateJpgSnapshot\(/);
    assert.match(code, /private fun publicFile\(/);
  };
  checkDesktop(exporter);
  assert.throws(() => checkDesktop(exporter.replace('return copyPublic(', 'return tool(settings).execute(')), /directly/);
  assert.match(await read(desktop+'http/DesktopBridge.kt'), /"exportCard"\s*->[^}]*cardFiles\.exportFromDesktop\(/);
  assert.throws(() => checkHostEntry(desktopExporter, exporter.replace('snapshot.publish {', 'run {'), formats), /mandatory CARD/);
  assert.match(await read('plugin/standard/cards/src/CardRepository.kt'),
    /commitPublicExport\([^{]+store\.writeTransaction\s*\{[^}]*snapshot\.requireCurrent\(\)\s*publish\(\)/);
  const project = await read(snapshot);
  assert.match(project, /projectedSnapshot\([^)]*false,\s*::requireShareable\)/);
  assert.match(project, /if \(!confirm\(\)\) return null\s+snapshot\.requireCurrent\(\)/);
  assert.match(project, /owner\.commitPublicExport\(this, action\)/);
  assert.match(project, /requireShareable\s*\(/);
  assert.match(project, /project\(text\)/);
  assert.match(project, /attachmentsForExport\s*\(body,\s*redacted\)/);
  const insert = await read(assets+'js/features/cards/attachment-insertion.js');
  assert.match(insert, /callBridge\('cardComponents'/);
  assert.doesNotMatch(insert, /file\.(?:type|name)\s*(?:===|==|!==|\.startsWith|\.endsWith|\.match)/,
    'Attachment adapters must defer format selection to the shared input catalog');
  assert.match(await read(assets+'js/components/html/index.js'), /\bmountCard\s*\(/);
  assert.match(await read(renderer), /\bmountCard\s*\(/);
  assert.match(await read(renderer), /\bprepareStaticMedia\s*\(doc\)/);
  const worker = await read(renderer);
  assert.match(worker, /export-routes\.json/);
  assert.match(worker, /import\(['"]\.\/build\/puppeteer\.cjs['"]\)/);
  assert.match(worker, /attachmentId\(el\.dataset\.attachment\)/);
  assert.doesNotMatch(worker, /new DOMParser\(/, 'The worker must normalize during the shared mount');
  assert.doesNotMatch(worker, /['"]puppeteer-core['"]|\.reduction-puppeteer|task\.modules\s*\?(?!\.)/);
  assert.match(worker, /file\.archive/, 'PDF anchors must use the archive-relative original path');
  assert.match(worker, /archiveLinks/);
  const pythonWorker = await read('app/desktop-host/card/files.py');
  assert.match(pythonWorker, /def rewrite_pdf_links\s*\(/);
  assert.match(pythonWorker, /rewrite_pdf_links\(artifact/);
  assert.match(pythonWorker, /LINK_URI/);
  assert.match(pythonWorker, /export-routes\.json/);
  assert.match(await read('plugin/standard/cards/tools/src/workspace/CardScript.kt'), /CardExportRoutes\.requireFor\s*\(/);
  assert.match(await read(assets+'card-render.html'), /\bprepareStaticMedia\s*\(doc\)/);
  assert.match(await read(android+'CardPageRenderer.kt'), /window\.drawCard\(/);
  const article = await read(assets+'article/build.js');
  assert.match(article, /\brenderCardContents\s*\(doc/);
  assert.match(article, /\bstaticMedia\s*:\s*true/);
  assert.match(await read('dev/build/article/render.mjs'), /export-routes\.json/);
  assert.match(await read('plugin/standard/cards/src/CardRepository.kt'),
    /CardExportRoutes\.profile\("article"\)/);
  assert.match(await read(assets+'plugins/card/renderer.js'), /\brenderCardContents\s*\(doc/);
  const select = (await read(assets+'index.html')).match(/<select\b[^>]*\bid="cardExport"[^>]*>([\s\S]*?)<\/select>/)?.[1];
  assert.ok(select && !/<option\b[^>]*value="[^"]+"/.test(select), 'Export options must come from the host registry');
  assert.match(await read(assets+'js/features/cards/cards.js'), /callBridge\('cardExportFormats'\)/);
  assert.match(await read(desktop+'http/DesktopBridge.kt'), /"cardExportFormats"\s*->\s*CardExportRoutes\.menu/);
  assert.match(await read('platform/android/src/ui/bridge/AndroidBridge.kt'),
    /fun cardExportFormats\(\): String\s*=\s*CardExportRoutes\.menu/);
  for (const dir of ["build/generated/webAssets","dev/build/article","logging/audit/src","logging/diagnostics/src","platform/android/resources","platform/android/src","app/desktop-host/card","platform/windows/resources","platform/wsl/resources","platform/desktop-common/src","app/desktop-host/src","plugin/tool/workspace/resources","plugin/tool/workspace/src","app/desktop-superagent-host/src","runtime/tokenizer/resources","runtime/tokenizer/src","runtime/http/src","runtime/model/src","plugin/model/support/src","plugin/model/deepseek/src","plugin/harness/shared/src","plugin/standard/cards/tools/src","plugin/standard/cards/format/resources","plugin/standard/cards/format/src","plugin/standard/cards/src","plugin/standard/chat/src","plugin/standard/settings/src","plugin/standard/tasks/src","plugin/standard/voice/src","plugin/tool/article/resources","plugin/tool/article/src","plugin/tool/search/src","runtime/api/src","runtime/lifecycle/src","runtime/loading/src","runtime/permissions/src","plugin/standard/cards/privacy/src"]) {
    await walk(dir, async file => checkOwner(file, await read(file)));
  }
  assert.throws(() => checkOwner(android+'NewCardShare.kt', 'CardArchive.writePdf(body, refs, stream)'), /Unregistered CARD/);
  assert.throws(() => checkOwner(assets+'js/features/cards/new-picker.js', "callBridge('saveCardMedia', bytes, ext)"), /Unregistered CARD/);
});

test('the complete CARD graph renders as a standalone diagram', async () => {
  const model = await loadRoutes();
  const source = mermaid(model);
  const dir = path.dirname(process.env.CARD_ATTACHMENT_FIXTURES || path.join(root,'plugin/standard/cards/format/build/card-suite/attachments.json'));
  await mkdir(dir,{recursive:true});
  const svg = await withCardPage(async page => {
    await page.setViewport({width:1650,height:800,deviceScaleFactor:1.5});
    await page.addScriptTag({path:path.join(root,'docs/overview/mermaid.min.js')});
    const result = await page.evaluate(async text => {
      window.mermaid.initialize({startOnLoad:false, securityLevel:'strict', theme:'neutral',
        flowchart:{htmlLabels:false, useMaxWidth:false}, fontFamily:'Arial, sans-serif'});
      const {svg} = await window.mermaid.render('cardDeliveryGraph', text);
      const main = document.querySelector('main');
      main.innerHTML = svg;
      const figure = main.querySelector('svg');
      figure.style.cssText = 'display:block;width:100%;height:auto;background:white';
      return svg;
    }, source);
    await (await page.$('main > svg')).screenshot({path:path.join(dir,'routes.png')});
    return result;
  });
  for (const key of graph(model).nodes.keys()) assert.ok(svg.includes('flowchart-' + key + '-'), 'Missing SVG node ' + key);
  await writeFile(path.join(dir,'routes.svg'), svg);
});

test('static encoders share the same media captions and embedded poster, while an interactive view keeps players', async () => {
  await withCardPage(async page => {
    const result = await page.evaluate(async () => {
      const {mountCard} = await import('/plugins/card/renderer.js');
      const {prepareStaticMedia} = await import('/plugins/card/static-media.js');
      const {sanitizeCard} = await import('/plugins/card/components.js');
      const plain = sanitizeCard('<video poster="data:text/plain;base64,QQ=="></video>', false, window.DOMPurify);
      const poster = document.createElement('canvas').toDataURL('image/png');
      const source = '<html><body><figure><video controls poster="' + poster +
        '"></video><figcaption>讲解录像</figcaption></figure><audio controls></audio></body></html>';
      const doc = await new Promise(ready => mountCard(document.querySelector('main'), source, {ready}));
      const live = doc.querySelectorAll('video[controls],audio[controls]').length;
      prepareStaticMedia(doc);
      const once = doc.body.innerHTML;
      prepareStaticMedia(doc);
      return {live, players:doc.querySelectorAll('audio,video').length, rejectedPoster:!plain.querySelector('video').hasAttribute('poster'),
        poster:doc.images[0]?.src === poster,
        video:doc.querySelector('figure span')?.textContent, audio:doc.body.lastElementChild.textContent, stable:doc.body.innerHTML === once};
    });
    assert.deepEqual(result,{live:2, players:0, rejectedPoster:true, poster:true, video:'讲解录像', audio:'音频', stable:true});
  });
});
