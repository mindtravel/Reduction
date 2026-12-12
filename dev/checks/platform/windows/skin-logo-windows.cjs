const assert = require('node:assert/strict');
const {spawn} = require('node:child_process');
const {createHash} = require('node:crypto');
const {once} = require('node:events');
const fs = require('node:fs/promises');
const net = require('node:net');
const path = require('node:path');
const {setTimeout: delay} = require('node:timers/promises');
const {open} = require('../../support/desktop/isolated-host.cjs');

const [library, shell, probe, output] = process.argv.slice(2);
const timer = 20_000;
const scopedEnv = Object.fromEntries(Object.entries(process.env).filter(([key]) =>
  !/^(REDUCTION_|WEBVIEW2_)/i.test(key)));
const ports = [];

async function trackPort(kind, port) {
  ports.push({kind, port});
  const temporary = path.join(output, 'ports.next.json');
  await fs.writeFile(temporary, JSON.stringify(ports));
  await fs.rename(temporary, path.join(output, 'ports.json'));
}

async function until(label, task) {
  const deadline = Date.now() + timer;
  do {
    const result = await task();
    if (result) return result;
    await delay(80);
  } while (Date.now() < deadline);
  throw Error('Timed out waiting for ' + label);
}

async function attach(url) {
  const socket = new WebSocket(url);
  await once(socket, 'open', {signal: AbortSignal.timeout(timer)});
  const waiting = new Map();
  let next = 0;
  socket.addEventListener('message', ({data}) => {
    const reply = JSON.parse(data);
    const pending = waiting.get(reply.id);
    if (!pending) return;
    waiting.delete(reply.id);
    clearTimeout(pending.timeout);
    if (reply.error) pending.reject(Error(reply.error.message));
    else pending.resolve(reply.result);
  });
  const command = (method, params = {}) => new Promise((resolve, reject) => {
    const id = ++next;
    const timeout = setTimeout(() => {
      waiting.delete(id);
      reject(Error('WebView2 command timed out: ' + method));
    }, timer);
    waiting.set(id, {resolve, reject, timeout});
    socket.send(JSON.stringify({id, method, params}));
  });
  async function evaluate(expression) {
    const result = await command('Runtime.evaluate', {expression, returnByValue: true, awaitPromise: true});
    if (result.exceptionDetails) throw Error(result.exceptionDetails.exception?.description || 'WebView2 evaluation failed');
    return result.result.value;
  }
  return {command, evaluate, close: () => socket.close()};
}

async function withPanel(host, run, work) {
  const reservation = net.createServer().listen(0, '127.0.0.1');
  await once(reservation, 'listening');
  const port = reservation.address().port;
  await new Promise(resolve => reservation.close(resolve));
  await trackPort('webview2', port);
  const home = path.join(output, 'isolated-panel-' + run);
  await fs.mkdir(home);
  const env = {...scopedEnv, PATH: path.dirname(shell) + path.delimiter + (process.env.PATH || ''),
    WEBVIEW2_USER_DATA_FOLDER: home,
    WEBVIEW2_ADDITIONAL_BROWSER_ARGUMENTS: '--remote-debugging-address=127.0.0.1 --remote-debugging-port=' + port +
      ' --disable-background-networking --disable-backgrounding-occluded-windows --disable-renderer-backgrounding' +
      ' --mute-audio --use-fake-device-for-media-stream --deny-permission-prompts'};
  const child = spawn(probe, [shell, host.base, home], {env, windowsHide: true, stdio: ['ignore', 'ignore', 'pipe']});
  const exit = new Promise(resolve => child.once('close', resolve));
  let ready, client, error, stderr = '';
  child.once('error', failed => {error = failed;});
  child.stderr.on('data', chunk => {stderr = (stderr + chunk).slice(-7000);});
  try {
    ready = await until('the installed Windows WPF panel', async () => {
      if (error) throw error;
      if (child.exitCode !== null) throw Error('WPF panel exited before navigating: ' + stderr);
      let targets;
      try {
        const res = await fetch('http://127.0.0.1:' + port + '/json/list', {signal: AbortSignal.timeout(2500)});
        if (res.ok) targets = await res.json();
      } catch { return null; }
      return targets?.find(({url, type}) => type === 'page' && url.startsWith(host.base + '/'));
    });
    assert.equal(new URL(ready.webSocketDebuggerUrl).host, '127.0.0.1:' + port);
    client = await attach(ready.webSocketDebuggerUrl);
    await client.command('Browser.setPermission', {permission: {name: 'microphone'}, setting: 'denied', origin: host.base});
    await until('the native WebView2 and application assets', () => client.evaluate(
      '!!window.chrome?.webview?.postMessage && document.readyState === "complete" && ' +
      '!!document.querySelector(".topbar .logo .logo-art") && !document.querySelector("#splash")?.offsetWidth'));
    return await work(client);
  } finally {
    try {
      if (client) client.close();
      await fs.writeFile(path.join(home, 'done'), '');
      if (child.exitCode === null) await Promise.race([exit, delay(5500)]);
    } finally {
      if (child.exitCode === null && !error) { child.kill(); await exit; }
    }
    if (stderr) await fs.writeFile(path.join(home, 'stderr.txt'), stderr);
  }
}

async function settingTouch(view, skin, change) {
  const settingsHidden = 'document.querySelector("#settingsSheet").classList.contains("hidden")';
  async function click(selector) {
    const point = await view.evaluate(`(() => {
      const el = document.querySelector(${JSON.stringify(selector)});
      const r = el?.getBoundingClientRect();
      if (!r || r.width < 8 || r.height < 8) return null;
      return {x: r.left + r.width / 2, y: r.top + r.height / 2};
    })()`);
    assert(point, selector + ' must be a visible control');
    for (const type of ['mousePressed', 'mouseReleased']) {
      await view.command('Input.dispatchMouseEvent', {type, ...point, button: 'left', clickCount: 1});
    }
  }
  // A clean profile may already show setup. First establish a closed state for the top-bar interaction.
  if (!await view.evaluate(settingsHidden)) {
    await click('#closeSettings');
    await until('initial Settings closure', () => view.evaluate(settingsHidden));
  }
  await click('#settingsBtn');
  await until('Settings after a click on the actual top bar', () => view.evaluate('!(' + settingsHidden + ')'));
  await click('#settings-page-tab-1');
  await until('the skin control under Plugins', () => view.evaluate('!!document.querySelector("#skinSelect").offsetWidth'));
  if (change) {
    assert(await view.evaluate(`(() => {
      const select = document.querySelector('#skinSelect');
      select.value = ${JSON.stringify(skin)};
      if (!select.value) return false;
      select.dispatchEvent(new Event('change', {bubbles: true}));
      return true;
    })()`), 'Skin is absent in the packaged settings');
  } else {
    assert.equal(await view.evaluate('document.querySelector("#skinSelect").value'), skin);
  }
  await click('#closeSettings');
  await until('the updated top bar after closing Settings', () => view.evaluate(
    settingsHidden + ' && document.documentElement.dataset.skin === ' + JSON.stringify(skin)));
}

async function capture(host, view, skin, sample, change, catalog) {
  await settingTouch(view, skin, change);
  await until('appearance in the isolated persisted library', async () => {
    const state = await host.call('loadAppearance', []);
    return (typeof state === 'string' ? JSON.parse(state) : state).skin?.value === skin;
  });
  const bounds = await view.evaluate(`(async () => {
    await new Promise(resolve => requestAnimationFrame(() => requestAnimationFrame(resolve)));
    const logo = document.querySelector('.topbar .logo');
    const art = logo.querySelector('.logo-art');
    const r = logo.getBoundingClientRect();
    return {x: Math.floor(r.left), y: Math.floor(r.top),
      width: Math.ceil(r.right) - Math.floor(r.left), height: Math.ceil(r.bottom) - Math.floor(r.top),
      label: logo.getAttribute('aria-label'), image: getComputedStyle(art).backgroundImage};
  })()`);
  assert.equal(bounds.label, 'Reduction');
  assert(bounds.width >= 24 && bounds.height >= 24 && bounds.x >= 0 && bounds.y >= 0);
  const {label, image, ...clip} = bounds;
  const paper = skin === 'handwritten_letter';
  if (paper) assert.match(image, /\/skin-logos\/handwritten_letter\.svg/);
  else assert.equal(image, 'none');
  const {data} = await view.command('Page.captureScreenshot',
    {format: 'png', clip: {...clip, scale: 1}, fromSurface: true});
  const filename = 'windows-' + sample + '-logo.png';
  await fs.writeFile(path.join(output, filename), Buffer.from(data, 'base64'));
  const measurements = await view.evaluate(`(async () => {
    const bytes = Uint8Array.from(atob(${JSON.stringify(data)}), c => c.charCodeAt(0));
    const bitmap = await createImageBitmap(new Blob([bytes], {type: 'image/png'}));
    const native = new OffscreenCanvas(bitmap.width, bitmap.height).getContext('2d', {willReadFrequently: true});
    native.drawImage(bitmap, 0, 0);
    const pixels = native.getImageData(0, 0, bitmap.width, bitmap.height).data;
    const small = new OffscreenCanvas(12, 12).getContext('2d', {willReadFrequently: true});
    small.drawImage(bitmap, 0, 0, 12, 12);
    const signature = [...small.getImageData(0, 0, 12, 12).data];
    const expected = ${JSON.stringify(paper ? ['#FFF9E9'] : [catalog.pet.surface, catalog.pet.ink])};
    const counts = expected.map(color => {
      const value = parseInt(color.slice(1), 16);
      let total = 0;
      for (let i = 0; i < pixels.length; i += 4) {
        const observed = (pixels[i] << 16) | (pixels[i+1] << 8) | pixels[i+2];
        if (observed === value && pixels[i+3] === 255) total++;
      }
      return total;
    });
    bitmap.close();
    return {signature, counts};
  })()`);
  assert(measurements.counts.every(count => count >= 5), 'Top-bar bitmap does not show ' + skin + ' palette or paper');
  return {skin, label: sample, logo: filename, clip, image, topbarSettingsClick: true, ...measurements};
}

async function main() {
  assert(process.platform === 'win32' && library && shell && probe && output && typeof WebSocket === 'function',
    'Run skin-logo-windows.ps1 on Windows with Node.js 22 or newer');
  const report = {status: 'running', target: 'isolated Windows WPF panel / WebView2', samples: [], meanChannelDifferences: {}};
  const reportPath = path.join(output, 'report.json');
  const profile = path.join(output, 'isolated-host');
  await fs.mkdir(profile);
  try {
    report.desktopJarSha256 = createHash('sha256').update(await fs.readFile(path.join(library, 'desktop.jar'))).digest('hex');
    report.shellSha256 = createHash('sha256').update(await fs.readFile(shell)).digest('hex');
    const sets = [
      [['handwritten_letter', 'paper', true], ['white_minimal', 'white_minimal', true], ['black_minimal', 'black_minimal', true]],
      [['black_minimal', 'restart-classic', false], ['handwritten_letter', 'restored-paper', true]]
    ];
    for (const [index, samples] of sets.entries()) {
      const host = await open(profile, library, scopedEnv);
      try {
        await trackPort('backend', Number(new URL(host.base).port));
        const response = await fetch(host.base + '/skin-catalog.json');
        assert(response.ok, 'Missing packaged Windows skin catalogue');
        const {skins} = await response.json();
        const paper = await fetch(host.base + '/skin-logos/handwritten_letter.svg');
        assert(paper.ok && paper.headers.get('content-type')?.startsWith('image/svg+xml'),
          'The Windows host did not serve the packaged paper artwork as SVG');
        const paperSha = createHash('sha256').update(Buffer.from(await paper.arrayBuffer())).digest('hex');
        if (report.paperAssetSha256) assert.equal(paperSha, report.paperAssetSha256);
        report.paperAssetSha256 = paperSha;
        await withPanel(host, index + 1, async view => {
          assert.equal(await view.evaluate("navigator.permissions.query({name:'microphone'}).then(result => result.state)"), 'denied');
          report.microphoneDenied = true;
          for (const [id, name, change] of samples) {
            const skin = skins.find(item => item.id === id);
            assert(skin, id);
            report.samples.push(await capture(host, view, id, name, change, skin));
          }
        });
      } finally {
        await host.close();
      }
    }
    for (const [i, j, same] of [[0,1,false], [0,2,false], [1,2,false], [2,3,true], [0,4,true]]) {
      const left = report.samples[i], right = report.samples[j];
      const delta = left.signature.reduce((sum, value, index) => sum + Math.abs(value - right.signature[index]), 0) / left.signature.length;
      report.meanChannelDifferences[left.label + '/' + right.label] = +delta.toFixed(2);
      assert(same ? delta <= 3 : delta >= 5, 'Windows logo pixel distance: ' + left.label + '/' + right.label + ' = ' + delta);
    }
    report.status = 'passed';
  } catch (error) {
    report.status = 'failed';
    report.error = error.message;
    throw error;
  } finally {
    for (const sample of report.samples) delete sample.signature;
    await fs.writeFile(reportPath, JSON.stringify(report, null, 2) + '\n');
    console.log(reportPath);
  }
}

main().catch(error => {console.error(error); process.exitCode = 1;});
