import {repositoryRoot} from '../support/repository.cjs';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import jsQR from 'jsqr';
import puppeteer from 'puppeteer-core';

const repo = repositoryRoot(import.meta.url);
const output = path.resolve(process.argv[2] || path.join(repo, 'dev/checks/plugin/standard/ui/screenshots/desktop-phone-qr'));
const assets = path.resolve(process.argv[3] || path.join(repo, 'build/generated/webAssets'));
await fs.mkdir(output, {recursive: true});
const syntheses = ['01', 'ab', '23', '79', 'ce', '21', '90'].map(pair => pair.repeat(16));
const library = '2bc35c29-e3c1-4356-816f-f350c9cf6729';
const relay = 'https://ai.example.test/Reduction/account/api';
const peer = '0'.repeat(64);
const invitationRequests = [];
let invitationExpires = 0;
const foreign = [];
let nextCode = 0;
let waitingAction;
let rejectCancel = false;
let answerWaiting;
let releaseWaiting;

function holdInvitation(action) {
  waitingAction = action;
  answerWaiting = new Promise(resolve => { releaseWaiting = resolve; });
}

function reply(res, data, status = 200) {
  res.writeHead(status, {'Content-Type': 'application/json', 'Cache-Control': 'no-store'});
  res.end(JSON.stringify(data));
}

const server = http.createServer(async (req, res) => {
  const url = new URL(req.url, 'http://localhost');
  if (req.method === 'POST') {
    let body = '';
    for await (const chunk of req) body += chunk;
    const parsed = JSON.parse(body);
    if (url.pathname === '/chief/phone-assistant-settings') {
      reply(res, {peer, paired: true, invitationPending:Date.now() < invitationExpires});
      return;
    }
    if (url.pathname !== '/chief/phone-invitation') {
      foreign.push(url.pathname);
      reply(res, {error: 'Unexpected request'}, 404);
      return;
    }
    invitationRequests.push(parsed);
    const wait = parsed.action === waitingAction;
    if (wait) await answerWaiting;
    if (parsed.action === 'cancel') {
      if (rejectCancel) reply(res, {error: '暂时无法作废'}, 503);
      else {
        invitationExpires = 0;
        reply(res, {ok: true});
      }
      return;
    }
    invitationExpires = Date.now() + 300_000;
    reply(res, {code: syntheses[nextCode++], library, relay});
    return;
  }
  if (url.pathname === '/desktop-pairing-fixture') {
    res.writeHead(200, {'Content-Type': 'text/html; charset=utf-8'});
    res.end('<!doctype html><html lang="zh-CN"><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1"><title>手机配对</title><link rel="stylesheet" href="/css/app.css"><style>html{--panel:#f7f6f1;--text:#202020;--border:#999} html.dark{--panel:#252525;--text:#eee}</style><body class="desktop-client"><button id="desktopPhoneAssistant">手机委派授权</button><script type="module">import {start} from "/js/features/settings/desktop-phone-assistant.js";start();window.fixtureReady=true;</script></body></html>');
    return;
  }
  const file = path.resolve(assets, '.' + decodeURIComponent(url.pathname));
  if (!file.startsWith(assets + path.sep)) { res.writeHead(403).end(); return; }
  try {
    const type = {'.js': 'text/javascript', '.mjs': 'text/javascript', '.css': 'text/css'};
    const bytes = await fs.readFile(file);
    res.writeHead(200, {'Content-Type': type[path.extname(file)] || 'application/octet-stream'});
    res.end(bytes);
  } catch { res.writeHead(404).end(); }
});
await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
const origin = 'http://127.0.0.1:' + server.address().port;
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH ||
    (process.platform === 'win32' ? 'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe' : '/usr/bin/google-chrome'),
  headless: true
});
const modal = '#desktopPhoneAssistantDialog';
const field = modal + ' input[aria-label="一次性连接码"]';
const canvas = modal + ' canvas[aria-label="手机配对二维码"]';
const invitation = modal + ' .desktop-phone-invitation';
const create = '连接手机并共享 Assistant 权限';
const replace = '替换已配对手机';
const cancel = '作废连接码';
const close = '关闭';
const checks = [];

async function open(width, height, dark = false) {
  const page = await browser.newPage();
  await page.setRequestInterception(true);
  page.on('request', request => {
    if (request.url().startsWith(origin + '/') || /^(data|blob|about):/.test(request.url())) {
      request.continue();
    } else {
      foreign.push(new URL(request.url()).hostname);
      request.abort();
    }
  });
  await page.setViewport({width, height, deviceScaleFactor: dark ? 2 : 1});
  await page.goto(origin + '/desktop-pairing-fixture', {waitUntil: 'load'});
  await page.waitForFunction(() => window.fixtureReady === true);
  await page.evaluate(dark => {
    document.documentElement.classList.toggle('dark', dark);
    window.fixtureClipboard = [];
    Object.defineProperty(navigator, 'clipboard', {
      configurable: true,
      value: {writeText: async text => {window.fixtureClipboard.push(text);}}
    });
  }, dark);
  await page.click('#desktopPhoneAssistant');
  await page.waitForFunction(modal => document.querySelector(modal)?.open === true, {}, modal);
  await page.waitForFunction(modal => [...document.querySelector(modal).querySelectorAll('button')]
    .some(button => button.textContent === '替换已配对手机' && !button.hidden), {}, modal);
  return page;
}

async function click(page, label) {
  const handle = await page.evaluateHandle(({modal, label}) => [...document.querySelector(modal).querySelectorAll('button')]
    .find(button => button.textContent === label && !button.hidden && !button.disabled), {modal, label});
  try {
    const button = handle.asElement();
    assert(button, 'Expected an available action: ' + label);
    await button.click();
  } finally { await handle.dispose(); }
}

async function awaitCode(page, code) {
  await page.waitForFunction(({field, canvas, code}) => {
    const input = document.querySelector(field);
    const qr = document.querySelector(canvas);
    return input.value === code && !input.hidden && !qr.hidden && qr.width > 0;
  }, {}, {field, canvas, code});
}

async function assertEmpty(page) {
  const hidden = await page.evaluate(({field, canvas}) => {
    const input = document.querySelector(field), qr = document.querySelector(canvas);
    return input.hidden && input.value === '' && qr.hidden && qr.width === 0 && qr.height === 0;
  }, {field, canvas});
  assert(hidden, 'An old QR or manual code survived');
}

async function renderedQr(page, code, name) {
  const qr = await page.$(canvas);
  try {
    const geometry = await page.evaluate(({canvas, modal}) => {
      const q = document.querySelector(canvas).getBoundingClientRect();
      const panel = document.querySelector(modal).getBoundingClientRect();
      return {width: q.width, height: q.height,
        within: q.left >= panel.left && q.right <= Math.min(innerWidth, panel.right) &&
          q.top >= Math.max(0, panel.top) && q.bottom <= Math.min(innerHeight, panel.bottom)};
    }, {canvas, modal});
    assert(geometry.within && geometry.width >= 160 && geometry.width === geometry.height);
    const shot = await qr.screenshot({path: path.join(output, name + '.png')});
    const pixels = await page.evaluate(async base64 => {
      const image = new Image();
      image.src = 'data:image/png;base64,' + base64;
      await image.decode();
      const canvas = document.createElement('canvas');
      canvas.width = image.naturalWidth;
      canvas.height = image.naturalHeight;
      const context = canvas.getContext('2d');
      context.drawImage(image, 0, 0);
      return {w: canvas.width, h: canvas.height,
        rgba: Array.from(context.getImageData(0, 0, canvas.width, canvas.height).data)};
    }, Buffer.from(shot).toString('base64'));
    const decoded = jsQR(new Uint8ClampedArray(pixels.rgba), pixels.w, pixels.h, {inversionAttempts: 'dontInvert'});
    assert.match(decoded?.data || '', /^reduction:pair:v3:[A-Za-z0-9_-]+$/);
    const offer = JSON.parse(Buffer.from(decoded.data.slice('reduction:pair:v3:'.length), 'base64url'));
    assert.deepEqual(offer, {version: 3, code, library, relay});
    return geometry;
  } finally { await qr.dispose(); }
}

try {
  const desktop = await open(1280, 760, true);
  await assertEmpty(desktop);
  await click(desktop, create);
  await awaitCode(desktop, syntheses[0]);
  checks.push({name: 'desktop dark QR and manual code agree', layout: await renderedQr(desktop, syntheses[0], 'desktop-dark')});
  await click(desktop, '复制连接码');
  assert.deepEqual(await desktop.evaluate(() => window.fixtureClipboard), [syntheses[0]]);

  let accept = false;
  desktop.on('dialog', dialog => { if (accept) dialog.accept(); else dialog.dismiss(); });
  await click(desktop, replace);
  await awaitCode(desktop, syntheses[0]);
  assert.deepEqual(invitationRequests, [{action: 'create'}]);
  accept = true;
  holdInvitation('replace');
  await click(desktop, replace);
  await desktop.waitForFunction(invitation => document.querySelector(invitation).getAttribute('aria-busy') === 'true', {}, invitation);
  await assertEmpty(desktop);
  waitingAction = null;
  releaseWaiting();
  await awaitCode(desktop, syntheses[1]);
  assert.deepEqual(invitationRequests[1], {action: 'replace', peer});
  await renderedQr(desktop, syntheses[1], 'replacement');
  checks.push({name: 'replacement confirmation and no stale image'});

  rejectCancel = true;
  await click(desktop, cancel);
  await desktop.waitForFunction(invitation => document.querySelector(invitation).textContent.includes('请重试'), {}, invitation);
  await assertEmpty(desktop);
  rejectCancel = false;
  await click(desktop, cancel);
  await desktop.waitForFunction(invitation => document.querySelector(invitation).textContent.includes('连接码已作废'), {}, invitation);
  await assertEmpty(desktop);
  checks.push({name: 'revocation clears the QR and supports retry'});
  await desktop.close();

  const narrowed = await open(360, 545);
  await click(narrowed, create);
  await awaitCode(narrowed, syntheses[2]);
  checks.push({name: 'narrow QR decodes after CSS scaling', layout: await renderedQr(narrowed, syntheses[2], 'narrow')});
  await narrowed.evaluate(() => {
    const nativeNow = Date.now;
    Date.now = () => nativeNow() + 300_001;
    window.dispatchEvent(new Event('pageshow'));
    Date.now = nativeNow;
  });
  await assertEmpty(narrowed);
  assert((await narrowed.$eval(invitation, node => node.textContent)).includes('已过期'));
  checks.push({name: 'expired invitation clears after page resume'});

  holdInvitation('create');
  await click(narrowed, create);
  await narrowed.waitForFunction(invitation => document.querySelector(invitation).getAttribute('aria-busy') === 'true', {}, invitation);
  await click(narrowed, close);
  await narrowed.waitForFunction(modal => !document.querySelector(modal)?.open, {}, modal);
  await assertEmpty(narrowed);
  await narrowed.click('#desktopPhoneAssistant');
  waitingAction = null;
  releaseWaiting();
  await narrowed.waitForFunction(invitation => document.querySelector(invitation).getAttribute('aria-busy') === 'false', {}, invitation);
  await assertEmpty(narrowed);
  await click(narrowed, create);
  await awaitCode(narrowed, syntheses[4]);
  await click(narrowed, close);
  await narrowed.waitForFunction(({field, canvas}) => document.querySelector(field).value === '' &&
    document.querySelector(canvas).width === 0, {}, {field, canvas});
  await assertEmpty(narrowed);
  checks.push({name: 'close clears pixels and a reply cannot reappear after reopening'});
  await narrowed.close();

  const expected = [{action: 'create'}, {action: 'replace', peer}, {action: 'cancel'}, {action: 'cancel'},
    {action: 'create'}, {action: 'create'}, {action: 'create'}];
  assert.deepEqual(invitationRequests, expected);
  assert.deepEqual(foreign, []);
  await fs.writeFile(path.join(output, 'report.json'), JSON.stringify({status: 'passed', checks,
    invitationCalls: invitationRequests.map(item => item.action), remoteRequests: 0}, null, 2) + '\n');
  console.log('PASS local QR decoding, copy, replacement, revocation, expiry and dialog lifecycle');
} finally {
  await browser.close();
  await new Promise(resolve => server.close(resolve));
}
