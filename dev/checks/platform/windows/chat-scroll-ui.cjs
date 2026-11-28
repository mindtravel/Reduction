const {saveSettings} = require('../../support/desktop/settings-fixture.cjs');
const assert = require('node:assert/strict');
const fs = require('node:fs/promises');
const {chromium} = require('playwright');

module.exports = async function verifyChatScroll(host) {
  const settings = JSON.parse(await host.call('loadSettings', []));
  settings.autoSpeak = false;
  settings.roleModels.assistant.plugin = 'dsh';
  settings.roleModels.assistant.dsh = {model: 'fixture', key: 'synthetic', baseUrl: 'http://127.0.0.1:1/v1'};
  assert(await saveSettings(host.call.bind(host), settings));
  const messages = Array.from({length: 120}, (_, i) => ({
    id: 'scroll-' + i,
    role: i % 2 ? 'assistant' : 'user',
    content: 'Scroll fixture ' + i + '\n\n' + 'same paragraph for measurement '.repeat(6),
    at: i + 1
  }));
  const browser = await chromium.launch({headless: true, executablePath: process.env.REDUCTION_TEST_BROWSER,
    args: ['--disable-background-networking', '--disable-sync', '--no-first-run']});
  try {
    const page = await browser.newPage({viewport: {width: 1180, height: 800}});
    const origin = new URL(host.base).origin;
    await page.route(url => url.origin !== origin, route => route.abort());
    await page.route('**/bridge/loadHistory', route => route.fulfill({json: {result: JSON.stringify(messages)}}));
    await page.goto(host.base);
    await page.locator('#splash').waitFor({state: 'hidden'});
    await page.evaluate(async () => (await import('/js/ui/ui.js')).showPage('stream'));
    await page.waitForFunction(() => {
      const box = document.getElementById('messages');
      return box.clientHeight > 0 && box.scrollHeight - box.clientHeight > 5000 &&
        box.scrollHeight - box.clientHeight - box.scrollTop < 2;
    });
    await page.evaluate(async () => {
      const box = document.getElementById('messages');
      box.scrollTo({top: (box.scrollHeight - box.clientHeight) / 2, behavior: 'instant'});
      await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
      document.getElementById('tabStream').addEventListener('click', () => {
        const start = performance.now();
        const trace = {frames: [{ms: 0, top: box.scrollTop}]};
        window.reductionScrollTrace = trace;
        function sample(now) {
          const ms = now - start;
          trace.frames.push({ms, top: box.scrollTop});
          if (ms < 650) requestAnimationFrame(sample);
          else Object.assign(trace, {finished: true, top: box.scrollTop, bottom: box.scrollHeight - box.clientHeight});
        }
        requestAnimationFrame(sample);
      }, {capture: true, once: true});
    });
    await page.locator('#tabStream').click();
    await page.waitForFunction(() => window.reductionScrollTrace?.finished);
    const trace = await page.evaluate(() => window.reductionScrollTrace);
    const initial = trace.frames[0].top;
    assert(initial > 0 && trace.bottom - initial > 1500, 'the click must start from the middle of a long chat');
    const advancing = trace.frames.filter((frame, i) => i > 0 && frame.top > trace.frames[i - 1].top).length;
    const firstBottomMs = trace.frames.find((frame, i) => i > 0 && frame.top >= trace.bottom - 1)?.ms;
    assert(advancing >= 8, 'the conversation tab jumped to the bottom');
    assert(firstBottomMs > 410 && firstBottomMs < 570);
    assert.equal(trace.top, trace.bottom);
    function meanSpeed(from, to) {
      const group = trace.frames.filter(frame => frame.ms >= from && frame.ms <= to);
      assert(group.length >= 2, 'missing frame samples');
      return (group.at(-1).top - group[0].top) / (group.at(-1).ms - group[0].ms);
    }
    const speed = {early: meanSpeed(20, 120), middle: meanSpeed(160, 320), late: meanSpeed(360, 470)};
    assert(speed.middle > speed.early * 1.4 && speed.middle > speed.late * 1.4);
    const result = {initial, bottom: trace.bottom, firstBottomMs, advancingFrames: advancing, speed, frames: trace.frames};
    if (process.env.REDUCTION_CHAT_SCROLL_EVIDENCE)
      await fs.writeFile(process.env.REDUCTION_CHAT_SCROLL_EVIDENCE, JSON.stringify(result, null, 2) + '\n');
    console.log(JSON.stringify({...result, frames: undefined}));
  } finally {
    await browser.close();
  }
};
