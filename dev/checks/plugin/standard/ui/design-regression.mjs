// Compare the composer and its controls across platforms; keep complete pages for design review.
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { openPreview } from '../../../support/browser/browser-fixture.mjs';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';

const baselines = fileURLToPath(new URL('./design-baselines/', import.meta.url));
const themes = ['handwritten_letter', 'white_minimal', 'black_minimal'];
const viewports = [
  { name: 'wide', width: 1120, height: 900, touch: false },
  { name: 'narrow', width: 390, height: 844, touch: true }
];
const channelTolerance = 32;
const maxChangedFraction = 0.01;

async function compare(page, actual, golden) {
  return page.evaluate(async ({ actual, golden, tolerance }) => {
    async function raster(base64) {
      const picture = new Image();
      picture.src = 'data:image/png;base64,' + base64;
      await picture.decode();
      const canvas = document.createElement('canvas');
      canvas.width = picture.width;
      canvas.height = picture.height;
      const context = canvas.getContext('2d');
      context.drawImage(picture, 0, 0);
      const pixels = context.getImageData(0, 0, canvas.width, canvas.height).data;
      return { width: canvas.width, height: canvas.height, pixels };
    }
    const [current, expected] = await Promise.all([raster(actual), raster(golden)]);
    const width = Math.max(current.width, expected.width);
    const height = Math.max(current.height, expected.height);
    const canvas = document.createElement('canvas');
    canvas.width = width;
    canvas.height = height;
    const context = canvas.getContext('2d');
    const pixels = context.createImageData(width, height);
    let changed = 0;
    for (let y = 0; y < height; y++) {
      for (let x = 0; x < width; x++) {
        const a = 4 * (y * current.width + x);
        const e = 4 * (y * expected.width + x);
        const missing = x >= current.width || y >= current.height || x >= expected.width || y >= expected.height;
        const different = missing || [0, 1, 2, 3].some(c => Math.abs(current.pixels[a+c] - expected.pixels[e+c]) > tolerance);
        if (different) changed++;
        const shade = Math.round(190 + (current.pixels[a] || 0) / 4);
        pixels.data.set(different ? [242, 22, 89, 255] : [shade, shade, shade, 255], 4 * (y * width + x));
      }
    }
    context.putImageData(pixels, 0, 0);
    return { actualSize: [current.width, current.height], expectedSize: [expected.width, expected.height],
      changedPixels: changed, fraction: changed / (width * height),
      diff: canvas.toDataURL('image/png').split(',')[1] };
  }, { actual: actual.toString('base64'), golden: golden.toString('base64'), tolerance: channelTolerance });
}

async function checkImage(page, selector, name, dir, scenario, update) {
  const control = await page.waitForSelector(selector, {visible:true});
  const local = await control.screenshot({path:path.join(dir, name + '.png')});
  // Linux and Windows draw the system text and native focus ring differently.
  // Keep the same tight threshold for text-bearing composer images on both.
  const suffix = selector === '.composer' && process.platform === 'linux' ? '-linux.png' : '.png';
  const entry = {control:selector, actual:name + '.png', baseline:name + suffix};
  scenario.images.push(entry);
  const golden = await fs.readFile(path.join(baselines, entry.baseline)).catch(error => {
    if (error.code !== 'ENOENT') throw error;
    if (!update) scenario.failures.push('Missing design baseline: ' + name);
    return null;
  });
  if (update) {
    if (!golden) {
      await fs.writeFile(path.join(baselines, entry.baseline), local);
      entry.updated = true;
      return;
    }
  }
  if (!golden) return;
  const {diff, ...metrics} = await compare(page, Buffer.from(local), golden);
  Object.assign(entry, metrics);
  const sizesMatch = entry.actualSize.every((size, i) => size === entry.expectedSize[i]);
  if (update && (!sizesMatch || entry.fraction > maxChangedFraction)) {
    await fs.writeFile(path.join(baselines, entry.baseline), local);
    entry.updated = true;
    return;
  }
  if (!sizesMatch || entry.fraction > maxChangedFraction) {
    entry.diff = name + '-diff.png';
    entry.expected = name + '-expected.png';
    await fs.writeFile(path.join(dir, entry.diff), Buffer.from(diff, 'base64'));
    await fs.writeFile(path.join(dir, entry.expected), golden);
    scenario.failures.push(selector + ' design changed: ' + entry.changedPixels + ' pixels (' +
      (100 * entry.fraction).toFixed(1) + '%), size ' + entry.actualSize.join('x') + ' vs ' + entry.expectedSize.join('x'));
  }
}

// Check placement independently of the cropped snapshots: a matching icon in the wrong place must fail.
async function checkRow(page, selectors, scenario, label) {
  const boxes = await page.evaluate(selectors => selectors.map(selector => {
    const node = document.querySelector(selector);
    if (!node) return {selector, missing:true};
    const box = node.getBoundingClientRect();
    const hit = document.elementFromPoint(box.x + box.width / 2, box.y + box.height / 2);
    return {selector, x:box.x, y:box.y, width:box.width, height:box.height,
      inViewport:box.left >= 0 && box.right <= innerWidth + 1 && box.top >= 0 && box.bottom <= innerHeight + 1,
      reachable:!!hit && node.contains(hit)};
  }), selectors);
  scenario.rows[label] = boxes;
  for (let i = 0; i < boxes.length; i++) {
    const item = boxes[i];
    if (!item.reachable || !item.inViewport || item.width < 24 || item.height < 24)
      scenario.failures.push(label + ' unreachable or too small: ' + item.selector);
    if (i > 0) {
      const previous = boxes[i-1];
      const inSameRow = Math.min(previous.y + previous.height, item.y + item.height) > Math.max(previous.y, item.y);
      if (previous.x + previous.width > item.x + 1 || !inSameRow)
        scenario.failures.push(label + ' controls overlap, wrap or changed order: ' + item.selector);
    }
  }
}

async function runScenario(preview, viewport, theme, dir, negativeControl, scenario, update) {
  const page = await preview.newPage();
  try {
    page.setDefaultTimeout(10000);
    page.setDefaultNavigationTimeout(30000);
    await page.setViewport({width:viewport.width, height:viewport.height, deviceScaleFactor:1,
      isMobile:viewport.touch, hasTouch:viewport.touch});
    await page.emulateMediaFeatures([{name:'prefers-reduced-motion', value:'reduce'}]);
    await page.evaluateOnNewDocument(({theme, settings}) => {
      localStorage.setItem('reduction.skin', theme);
      window.Android = {
        loadSettings:() => JSON.stringify(settings),
        publicCardPrivacy:() => 'redact-private',
        mikaPhoneSettings:() => JSON.stringify({enabled:false, configured:false, baseUrl:'http://127.0.0.1:8765'})
      };
    }, {theme, settings:previewSettings()});
    await page.goto(preview.origin + '/?capture=1&skin=' + theme, {waitUntil:'load'});
    await page.waitForSelector('#splash', {hidden:true});
    await page.evaluate(() => document.fonts.ready);
    assert.equal(await page.$eval('html', n => n.dataset.skin), theme);
    const click = selector => viewport.touch ? page.tap(selector) : page.click(selector);
    // Desktop has no top-level 任务 tab: a folder row's 管理 opens its task view. The phone keeps it.
    const navigation = viewport.touch
      ? ['#tabStream','#openTasks','#tabCards','#settingsBtn']
      : ['#tabStream','#tabCards','#settingsBtn'];
    await checkRow(page, navigation, scenario, 'navigation');
    const inputVisible = await page.$eval('#textInput', node => node.getBoundingClientRect().width > 0);
    if (!inputVisible) await click('#micBtn');
    await page.type('#textInput', 'A');
    await page.waitForSelector('#sendBtn:enabled', {visible:true});
    // The insertion caret blinks independently of the page; retain the focused field and its outline.
    await page.addStyleTag({content:'#textInput { caret-color: transparent !important; }'});
    await page.mouse.move(0, 0);
    if (negativeControl) await page.addStyleTag({content:'#sendBtn svg {visibility:hidden !important;}'});
    await checkRow(page, ['#voiceBtn','#pictureBtn','.chief-mention','#textInput','#sendBtn'], scenario, 'composer');
    if (scenario.rows.navigation.some(box => box.y > 64) ||
        scenario.rows.composer.some(box => viewport.height - box.y - box.height > 48))
      scenario.failures.push('The navigation or composer has moved away from its viewport edge');
    const prefix = viewport.name + '-' + theme;
    await page.screenshot({path:path.join(dir, prefix + '-chat.png')});
    scenario.screens.push(prefix + '-chat.png');
    for (const [selector, id] of [['#settingsBtn','settings-control'],['#sendBtn','send-control'],['.composer','composer']])
      await checkImage(page, selector, prefix + '-' + id, dir, scenario, update);
    await click('#settingsBtn');
    await page.waitForSelector('#settingsSheet', {visible:true});
    await click('#settings-page-tab-1');
    await page.waitForSelector('#settings-page-tab-1[aria-selected="true"]', {visible:true});
    await page.waitForSelector('[data-tool-plugin="mika-phone"] summary');
    assert.equal(await page.$eval('[data-retry-plugins]', node => node.hidden), true);
    await checkRow(page, ['#settings-page-tab-0','#settings-page-tab-1','#settings-page-tab-2'], scenario, 'settingsTabs');
    const indicator = await page.$eval('#settings-page-tab-1', tab => ({
      selected:getComputedStyle(tab).textDecorationLine, other:getComputedStyle(tab.previousElementSibling).textDecorationLine
    }));
    if (!indicator.selected.includes('underline') || indicator.other.includes('underline'))
      scenario.failures.push('Settings selected tab has lost its distinct underline');
    await page.screenshot({path:path.join(dir, prefix + '-plugins.png')});
    scenario.screens.push(prefix + '-plugins.png');
  } catch (error) {
    scenario.failures.push(error.message);
    const file = scenario.id + '-failure.png';
    try { await page.screenshot({path:path.join(dir, file)}); scenario.screens.push(file); } catch {}
  } finally {
    scenario.failures.push(...page.previewErrors);
    await page.browserContext().close();
  }
}

async function main() {
  const args = process.argv.slice(2);
  const update = args.includes('--update-baselines');
  const control = args.find(arg => arg.startsWith('--') && arg !== '--update-baselines');
  if (args.length > 2 || args[0]?.startsWith('--') || (control && control !== '--hide-send-icon'))
    throw Error('Usage: node design-regression.mjs <empty-output-dir> [--hide-send-icon|--update-baselines]');
  const dir = args[0] ? path.resolve(args[0]) : await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-design-'));
  await fs.mkdir(dir, {recursive:true});
  assert.equal((await fs.readdir(dir)).length, 0, 'Use a new or empty evidence directory');
  const negativeControl = update ? null : control || null;
  const report = {schema:1, status:'running', host:'shared-web-preview', negativeControl, channelTolerance, maxChangedFraction, scenarios:[]};
  const output = path.join(dir, 'report.json');
  await fs.writeFile(output, JSON.stringify(report), {flag:'wx'});
  console.log('Design evidence: ' + dir);
  let preview;
  try {
    preview = await openPreview();
    report.browser = await preview.browser.version();
    for (const viewport of viewports) for (const theme of themes) {
      const scenario = {id:viewport.name + '-' + theme, viewport, theme, images:[], rows:{}, screens:[], failures:[]};
      report.scenarios.push(scenario);
      await runScenario(preview, viewport, theme, dir, negativeControl, scenario, update);
      if (scenario.failures.length) console.error(scenario.id, scenario.failures.join('\n'));
    }
    assert(report.scenarios.every(s => s.failures.length === 0), 'Design regression failed');
    report.status = 'passed';
  } catch (error) {
    report.status = 'failed';
    report.error = error.message;
    throw error;
  } finally {
    try { if (preview) await preview.close(); }
    catch (error) {
      report.status = 'failed';
      report.cleanupError = error.message;
      throw error;
    } finally { await fs.writeFile(output, JSON.stringify(report, null, 2) + '\n'); }
  }
}
main().catch(error => { console.error(error.message); process.exitCode = 1; });
