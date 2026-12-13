import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';
import { openPreview } from '../../../support/browser/browser-fixture.mjs';
import { previewSettings } from '../../../support/browser/settings-fixture.mjs';

const here = path.dirname(fileURLToPath(import.meta.url));
const desktopCss = fs.readFileSync(new URL('../../../../../app/desktop-host/resources/desktop.css', import.meta.url), 'utf8');
const skins = ['handwritten_letter', 'white_minimal', 'black_minimal'];
const views = [
  { id: 'desktop', width: 1280, height: 900, touch: false },
  { id: 'phone', width: 390, height: 844, touch: true }
];

const dir = path.resolve(process.argv[2] || path.join(here, 'screenshots/dividers'));
fs.mkdirSync(dir, { recursive: true });
const report = { schema: 1, status: 'running', host: 'shared-web-preview', negativeControl: null, scenarios: [] };
const output = path.join(dir, 'report.json');
fs.writeFileSync(output, JSON.stringify(report, null, 2));

function normalizeColor(value) {
  const trimmed = value.trim();
  const hex = trimmed.match(/^#([0-9a-f]{6})$/i);
  if (!hex) return trimmed;
  return 'rgb(' + [1, 3, 5].map(index => parseInt(hex[1].slice(index - 1, index + 1), 16)).join(', ') + ')';
}

function angleOf(transform) {
  if (transform === 'none') return null;
  const match = transform.match(/^matrix\(([^)]+)\)$/);
  assert(match, 'divider transform must be a plain rotation: ' + transform);
  const [a, b] = match[1].split(',').map(Number);
  return Math.atan2(b, a) * 180 / Math.PI;
}

async function inspect(page, { desktop }) {
  return page.evaluate(async ({ desktop }) => {
    const ui = await import('/js/ui/ui.js');
    document.documentElement.classList.toggle('desktop-client', desktop);
    ui.setPaneChoice(desktop ? 'split' : 'single');
    ui.applyPanes();
    if (!document.querySelector('#messages .msg-row')) {
      ui.appendMessage('user', '对话栏左边应当只有一条斜线。');
      ui.appendMessage('assistant', '回复旁的竖线也应当是同一条斜线。\n\n第二段。');
    }
    const list = document.getElementById('cardList');
    list.innerHTML = '';
    let allTasks = document.getElementById('allTasksRow');
    if (desktop) {
      if (!allTasks) {
        allTasks = document.createElement('div');
        allTasks.id = 'allTasksRow';
        allTasks.className = 'directory-row directory-workspace all-tasks-row';
        allTasks.innerHTML = '<span class="directory-label">全部任务</span>';
        list.before(allTasks);
      } else {
        allTasks.hidden = false;
      }
    } else if (allTasks) {
      allTasks.remove();
    }
    for (const [name, cls] of [['科研想法', 'card-folder'], ['备忘', 'card-row'], ['读书笔记', 'card-row']]) {
      const row = document.createElement('button');
      row.className = 'directory-row ' + cls;
      row.innerHTML = '<span class="directory-label">' + name + '</span>';
      list.append(row);
    }
    document.querySelectorAll('#cardsPage .card-empty').forEach(node => node.remove());
    document.getElementById('cardsPage').classList.remove('hidden');
    document.getElementById('splash')?.remove();
    const root = getComputedStyle(document.documentElement);
    const messages = document.getElementById('messages');
    const composer = document.querySelector('.composer');
    const settingsHeader = document.querySelector('#settingsSheet .sheet-header');
    const actions = document.querySelector('.card-library-actions');
    const reply = document.querySelector('.msg-row:not(.user) .bubble');
    const select = document.querySelector('#settingsSheet select');
    const paper = getComputedStyle(messages).backgroundImage;
    const border = root.getPropertyValue('--border').trim();
    const pseudo = (node, which) => getComputedStyle(node, which);
    const bottom = pseudo(settingsHeader, '::after');
    const composerLine = pseudo(composer, '::before');
    const actionsLine = pseudo(actions, '::before');
    const replyLine = pseudo(reply, '::before');
    const folderRows = [...document.querySelectorAll('#cardsPage .directory-row')].map(node => {
      const line = pseudo(node, '::after');
      return { id: node.id || node.className, border: getComputedStyle(node).borderBottomColor,
        content: line.content, transform: line.transform, height: line.height,
        background: line.backgroundColor, radius: line.borderRadius };
    });
    const groupLegends = [...document.querySelectorAll('#settingsSheet .settings-group')]
      .filter(group => group.getClientRects().length > 0)
      .map(group => {
        const legend = group.querySelector('legend');
        if (!legend) return null;
        const style = getComputedStyle(legend);
        const previous = group.previousElementSibling;
        return { text: legend.textContent.trim(),
          divider: !!(previous && previous.classList.contains('settings-group')),
          border: style.borderTopColor, borderWidth: style.borderTopWidth,
          backgroundImage: style.backgroundImage, backgroundSize: style.backgroundSize };
      }).filter(Boolean);
    const split = document.querySelector('.app').classList.contains('panes-split')
      ? pseudo(document.getElementById('streamPage'), '::after') : null;
    const splitBoundary = (() => {
      const zone = document.createElement('div');
      zone.className = 'split-boundary columns';
      document.querySelector('.app').append(zone);
      const style = getComputedStyle(zone);
      const box = zone.getBoundingClientRect();
      const result = { width: box.width, display: style.display, cursor: style.cursor };
      zone.remove();
      return result;
    })();
    const rowBoundary = (() => {
      const progress = document.getElementById('runProgress');
      const previous = progress.className;
      progress.classList.remove('hidden', 'ledger-full');
      const zone = document.createElement('div');
      zone.className = 'split-boundary rows';
      progress.after(zone);
      const line = getComputedStyle(zone, '::before');
      const result = { display: getComputedStyle(zone).display, cursor: getComputedStyle(zone).cursor,
        height: line.height, background: line.backgroundColor, transform: line.transform };
      zone.remove();
      progress.className = previous;
      return result;
    })();
    return {
      tokens: {
        weight: root.getPropertyValue('--divider-weight').trim(),
        slant: root.getPropertyValue('--divider-slant').trim(),
        color: root.getPropertyValue('--divider-color').trim(),
        border
      },
      paper,
      settingsHeader: { border: getComputedStyle(settingsHeader).borderBottomColor, borderWidth: getComputedStyle(settingsHeader).borderBottomWidth, transform: bottom.transform,
        height: bottom.height, background: bottom.backgroundColor, radius: bottom.borderRadius },
      groupLegends,
      composer: { border: getComputedStyle(composer).borderTopColor, borderWidth: getComputedStyle(composer).borderTopWidth, transform: composerLine.transform,
        height: composerLine.height, background: composerLine.backgroundColor, radius: composerLine.borderRadius },
      actions: { position: getComputedStyle(actions).position,
        border: getComputedStyle(actions).borderTopColor, borderWidth: getComputedStyle(actions).borderTopWidth,
        content: actionsLine.content, transform: actionsLine.transform,
        height: actionsLine.height, background: actionsLine.backgroundColor, radius: actionsLine.borderRadius },
      folderRows,
      reply: { border: getComputedStyle(reply).borderInlineStartColor, content: replyLine.content,
        transform: replyLine.transform, width: replyLine.width, background: replyLine.backgroundColor,
        radius: replyLine.borderRadius, color: getComputedStyle(reply).getPropertyValue('--divider-color').trim() },
      split: split && { transform: split.transform, width: split.width, background: split.backgroundColor,
        radius: split.borderRadius },
      splitBoundary,
      rowBoundary,
      select: select && { style: getComputedStyle(select).borderTopStyle,
        color: getComputedStyle(select).borderTopColor }
    };
  }, { desktop });
}

function assertLine(label, line, axis, scenario, color = scenario.borderColor) {
  assert.equal(line.radius, '0px', label + ' ends flat, not rounded');
  assert.equal(line.background, color, label + ' uses the skin border colour');
  if (axis === 'h') assert.equal(line.height, '1px', label + ' is one pixel thick');
  else assert.equal(line.width, '1px', label + ' is one pixel thick');
  const angle = angleOf(line.transform);
  assert(angle !== null && Math.abs(Math.abs(angle) - scenario.slant) < 0.01,
    label + ' uses the shared slant ' + scenario.slant + 'deg, found ' + line.transform);
}

async function runScenario(preview, view, skin) {
  const page = await preview.newPage();
  const scenario = { id: view.id + '-' + skin, view: view.id, skin, failures: [] };
  try {
    await page.setViewport({ width: view.width, height: view.height, deviceScaleFactor: 1,
      isMobile: view.touch, hasTouch: view.touch });
    await page.emulateMediaFeatures([{ name: 'prefers-reduced-motion', value: 'reduce' }]);
    await page.evaluateOnNewDocument(({ skin, settings }) => {
      localStorage.setItem('reduction.skin', skin);
      window.Android = {
        loadSettings: () => JSON.stringify(settings),
        resolveModelProfile: (_,raw) => {
          const draft = JSON.parse(raw);
          return JSON.stringify({version:1, plugin:draft.plugin, localReady:true, known:true,
            route:'local', model:draft[draft.plugin]?.model || ''});
        },
        publicCardPrivacy: () => 'redact-private',
        mikaPhoneSettings: () => JSON.stringify({ enabled: false, configured: false, baseUrl: 'http://127.0.0.1:8765' })
      };
    }, { skin, settings: previewSettings() });
    await page.goto(preview.origin + '/?capture=1&skin=' + skin, { waitUntil: 'load' });
    await page.waitForSelector('#splash', { hidden: true });
    if (!view.touch) {
      await page.addStyleTag({ content: desktopCss });
      await page.evaluate(async () => {
        document.documentElement.classList.add('desktop-client');
        const real = window.fetch;
        window.fetch = (url, options) => {
          if (url !== '/chief/phone-assistant-settings') return real(url, options);
          if (JSON.parse(options.body).action !== 'status') throw Error('Unexpected change');
          return Promise.resolve(Response.json({peer:'fixture', paired:true}));
        };
        const assistant = await import('/js/features/settings/desktop-phone-assistant.js');
        assistant.start();
      });
    }
    await page.evaluate(() => document.fonts.ready);
    await page.click('#settingsBtn');
    await page.waitForSelector('#settingsSheet', { visible: true });
    if (!view.touch) {
      await page.waitForFunction(() => document.getElementById('phoneState').textContent === '已授权一台手机');
    }
    const logo = await page.$eval('.logo-art', node => {
      const style = getComputedStyle(node);
      return {border:style.borderWidth, shadow:style.boxShadow, width:node.offsetWidth};
    });
    assert.equal(logo.border, '0px');
    assert.equal(logo.shadow, 'none');
    assert(logo.width >= 24);
    const row = view.touch ? '#settingsPc' : '#desktopPhoneAssistant';
    assert(await page.$eval(row, button => button.offsetWidth > 0 && !!button.querySelector('svg')));
    await page.screenshot({path:path.join(dir,scenario.id+'.png')});
    const found = await inspect(page, { desktop: !view.touch });
    const slant = parseFloat(found.tokens.slant);
    const borderColor = await page.evaluate(() => {
      const probe = document.createElement('span');
      probe.style.color = getComputedStyle(document.documentElement).getPropertyValue('--border');
      document.body.append(probe);
      const value = getComputedStyle(probe).color;
      probe.remove();
      return value;
    });
    const state = { borderColor, slant };
    scenario.observed = found;
    assert.equal(found.tokens.weight, '1px', 'shared divider weight');
    assert.equal(found.tokens.slant, '0.4deg', 'shared divider slant');
    assert.equal(found.tokens.color, found.tokens.border, 'divider colour comes from the skin border');
    assert.equal(found.select?.style, 'solid', 'form controls keep their solid border');
    assert.notEqual(found.select?.color, 'rgba(0, 0, 0, 0)', 'form controls are not dividers');
    assert.equal(found.settingsHeader.borderWidth, '0px', 'settings use whitespace under the title');
    assert.equal(found.settingsHeader.transform, 'none', 'no decorative rule under the title');
    assertLine('composer', found.composer, 'h', state);
    assert(found.composer.borderWidth === '0px' || found.composer.border === 'rgba(0, 0, 0, 0)', 'composer has no straight border');
    if (view.touch) {
      assertLine('card actions', found.actions, 'h', state);
      assert(found.actions.borderWidth === '0px' || found.actions.border === 'rgba(0, 0, 0, 0)', 'card actions band has no straight border');
    } else {
      assert.equal(found.actions.content, 'none', 'corner icon cluster draws no divider');
      assert.equal(found.actions.borderWidth, '0px', 'corner icon cluster has no straight border');
    }
    const groupDividers = found.groupLegends.filter(group => group.divider);
    assert(groupDividers.length > 0, 'visible settings groups must be measured');
    for (const group of groupDividers) {
      assert.equal(group.borderWidth, '0px', 'settings groups use whitespace');
      assert.equal(group.backgroundImage, 'none', 'settings groups have no painted rule');
    }
    if (!view.touch) {
      assertLine('pane splitter', found.split, 'v', state);
      assert.equal(found.splitBoundary.display, 'block', 'splitter keeps its hit area');
      assert.equal(found.splitBoundary.width, 10, 'splitter keeps a ten pixel hit area');
      assert.equal(found.splitBoundary.cursor, 'col-resize', 'splitter keeps its resize cursor');
      assert.equal(found.rowBoundary.display, 'block', 'row splitter keeps its hit area');
      assert.equal(found.rowBoundary.cursor, 'row-resize', 'row splitter keeps its resize cursor');
      assert.equal(found.rowBoundary.height, '1px', 'row splitter line is one pixel thick');
      assert(Math.abs(Math.abs(angleOf(found.rowBoundary.transform)) - slant) < 0.01,
        'row splitter uses the shared slant');
    }
    if (skin === 'handwritten_letter') {
      assert.match(found.paper, /^linear-gradient\(90\.4deg,/, 'writing margin slants from vertical');
      const inks = [...found.paper.matchAll(/rgb\(([^)]+)\)/g)].map(match => match[0]);
      assert.deepEqual([...new Set(inks)], ['rgb(185, 120, 101)'], 'writing margin is one line, not a double rule');
      assert(found.folderRows.length > 0, 'the directory reports its rows');
      for (const row of found.folderRows) {
        assertLine('folder ' + row.id, row, 'h', state);
        assert.equal(row.border, 'rgba(0, 0, 0, 0)', 'folder rows have no rounded straight border');
      }
      assertLine('reply', found.reply, 'v', state, normalizeColor(found.reply.color));
      assert.equal(found.reply.border, 'rgba(0, 0, 0, 0)', 'reply bubbles have no straight bar');
    } else {
      for (const row of found.folderRows) {
        assert.equal(row.content, 'none', 'a skin without a row rule keeps no added line: ' + row.id);
      }
      assert.equal(found.reply.content, 'none', 'a skin without a reply bar keeps no added line');
    }
    scenario.status = 'passed';
  } catch (error) {
    scenario.status = 'failed';
    scenario.failures.push(error.message);
    report.status = 'failed';
  } finally {
    await page.close();
  }
  report.scenarios.push(scenario);
  return scenario;
}

let preview;
try {
  preview = await openPreview();
  report.browser = await preview.browser.version();
  for (const view of views) for (const skin of skins) await runScenario(preview, view, skin);
  assert(report.scenarios.every(scenario => scenario.status === 'passed'),
    'Every divider must keep the one shared form: ' +
      report.scenarios.filter(scenario => scenario.status === 'failed')
        .map(scenario => scenario.id + ': ' + scenario.failures.join('; ')).join(' | '));
  report.status = 'passed';
} catch (error) {
  report.status = 'failed';
  report.error = error.message;
  throw error;
} finally {
  if (preview) {
    try { await preview.close(); }
    catch (error) {
      report.status = 'failed';
      report.cleanupError = error.message;
      throw error;
    }
  }
  fs.writeFileSync(output, JSON.stringify(report, null, 2) + '\n');
}
