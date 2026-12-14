import {repositoryRoot} from '../support/repository.cjs';
import {currentAssets} from '../support/browser/read-asset.mjs';
// Exercise the shipped web UI against the Java host from this build. Only the negative control intercepts a bridge response.
import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {createRequire} from 'node:module';
import {execFile} from 'node:child_process';
import {setTimeout as delay} from 'node:timers/promises';
import {promisify} from 'node:util';
import fixture from '../support/desktop/isolated-host.cjs';
import interop from '../support/desktop/windows-interop.cjs';
import {runChatJourney} from '../platform/windows/chat-roundtrip-ui.mjs';
import {verifyAttachmentCards} from '../platform/windows/attachment-card-ui.mjs';
import {verifyStandaloneRenderer} from '../../../plugin/standard/cards/format/test/js/standalone-renderer.test.mjs';

const root = repositoryRoot(import.meta.url);
const require = createRequire(new URL('../package.json', import.meta.url));
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const surfaces = [
  {id:'desktop-mouse', viewport:{width:1120, height:900, isMobile:false, hasTouch:false}},
  {id:'narrow-touch', viewport:{width:390, height:844, isMobile:true, hasTouch:true}}
];

async function evidenceDir() {
  if (!process.env.REDUCTION_UI_EVIDENCE) return fs.mkdtemp(path.join(os.tmpdir(), 'reduction-ui-evidence-'));
  const dir = path.resolve(process.env.REDUCTION_UI_EVIDENCE);
  await fs.mkdir(dir, {recursive:true});
  assert.equal((await fs.readdir(dir)).length, 0, 'Use an empty evidence directory for each run');
  return dir;
}

function hostEnvironment(profile) {
  const keys = ['PATH','Path','SystemRoot','WINDIR','SystemDrive','ComSpec','PATHEXT','LANG','LC_ALL','JAVA_HOME','TMP','TEMP','TMPDIR'];
  const env = Object.fromEntries(keys.filter(k => process.env[k]).map(k => [k, process.env[k]]));
  return {...env, HOME:profile, USERPROFILE:profile, APPDATA:profile, LOCALAPPDATA:profile,
    XDG_CONFIG_HOME:path.join(profile,'config'), XDG_DATA_HOME:path.join(profile,'data')};
}

// The browser must run on Windows beside the Windows host. WSL cannot reach its
// DevTools loopback port, so the same-numbered WSL listener relays it.
async function launchWindowsBrowser(home) {
  const relayDir = path.join(home, 'browser-interop');
  const relay = interop.prepareRelay(fixture.java, relayDir);
  const executable = process.env.REDUCTION_WINDOWS_EDGE ||
    'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe';
  let lastError;
  for (let attempt = 0; attempt < 4; attempt++) {
    const profile = path.join(home, 'browser-profile-' + attempt);
    await fs.mkdir(profile, {recursive:true});
    const winProfile = interop.toWindowsPath(profile);
    const stderrFile = path.join(home, 'browser-' + attempt + '.stderr.log');
    const pid = interop.launchWindows({
      file: executable,
      args: ['--headless=new', '--no-first-run', '--no-default-browser-check', '--disable-dev-shm-usage',
        '--disable-extensions', '--disable-component-extensions-with-background-pages',
        '--disable-background-networking', '--remote-debugging-address=127.0.0.1',
        '--remote-debugging-port=0', '--user-data-dir=' + winProfile],
      cwd: interop.toWindowsPath(home),
      env: {},
      stdout: interop.toWindowsPath(path.join(home, 'browser-' + attempt + '.stdout.log')),
      stderr: interop.toWindowsPath(stderrFile)
    });
    let browser, bridge;
    try {
      const portFile = path.join(profile, 'DevToolsActivePort');
      let port, wsPath;
      const until = Date.now() + 60000;
      let checked = Date.now();
      while (Date.now() < until) {
        try {
          const lines = (await fs.readFile(portFile, 'utf8')).trim().split('\n');
          if (lines.length >= 2 && Number(lines[0]) > 0) { port = Number(lines[0]); wsPath = lines[1].trim(); break; }
        } catch {}
        const announced = /DevTools listening on ws:\/\/127\.0\.0\.1:(\d+)(\/devtools\/browser\/\S+)/.exec(
          await fs.readFile(stderrFile, 'utf8').catch(() => ''));
        if (announced) { port = Number(announced[1]); wsPath = announced[2]; break; }
        if (Date.now() - checked > 2000) {
          checked = Date.now();
          if (interop.processState(pid, winProfile) !== 'ours') {
            throw Error('Windows browser exited before DevTools was ready: ' +
              await fs.readFile(stderrFile, 'utf8').catch(() => ''));
          }
        }
        await delay(100);
      }
      if (!port || !wsPath) throw Error('Windows browser did not expose its debugging endpoint');
      bridge = await interop.bridgePort(fixture.java, relay, port);
      browser = await require('puppeteer-core').connect({
        browserWSEndpoint:'ws://127.0.0.1:' + port + wsPath, defaultViewport:null});
      let closing;
      return {browser, close() {
        return closing ??= (async () => {
          try { await browser.close(); } catch {}
          const shutdown = await interop.stopOwned(pid, winProfile);
          await bridge.close();
          await fs.rm(relayDir, {recursive:true, force:true});
          return shutdown;
        })();
      }};
    } catch (error) {
      lastError = error;
      try { if (browser) await browser.close(); } catch {}
      if (bridge) await bridge.close().catch(() => {});
      await interop.stopOwned(pid, winProfile);
    }
  }
  await fs.rm(relayDir, {recursive:true, force:true});
  throw lastError || Error('Could not start the Windows browser');
}

async function checkAssets(host) {
  const assets = {};
  for (const name of ['index.html','js/app.js','js/features/cards/cards.js','js/features/cards/card-lifecycle.js',
    'js/features/chat/chat.js','js/features/chat/composer-drafts.js','js/features/settings/tool-plugins.js',
    'js/core/settings-defaults.js','js/features/settings/settings.js','js/features/settings/settings-store.js']) {
    const res = await fetch(host.base + '/' + name, {signal:AbortSignal.timeout(5000)});
    assert.equal(res.status, 200, name);
    const bytes = Buffer.from(await res.arrayBuffer());
    let source = (await currentAssets()).get(name).toString('utf8').replaceAll('\r\n','\n');
    if (name === 'index.html') {
      // The desktop host adds its bridge, stylesheet and icon to the shared phone page.
      source = source.replace('</head>', '<link rel="icon" href="./icon.png" />\n<link rel="stylesheet" href="./desktop.css" />\n<script src="./desktop.js"></script>\n</head>');
    }
    assert.equal(sha(bytes.toString('utf8').replaceAll('\r\n','\n')), sha(source),
      'Served UI differs from checkout: ' + name + '. Rebuild :platform:windows:installDist.');
    assets[name] = sha(bytes);
  }
  return assets;
}

async function runSurface(browser, library, profile, dir, result, rejectMove, runCardJourney) {
  const context = await browser.createBrowserContext();
  let host, page;
  const observedAt = Date.now(), pendingRequests = new Map();
  const requestIds = new WeakMap();
  let nextRequestId = 0;
  result.requestEvents = [];
  result.pageErrorEvents = [];
  const time = () => ({at:new Date().toISOString(),elapsedMs:Date.now()-observedAt});
  function observeRequest(phase, request, errorText) {
    if (!requestIds.has(request)) requestIds.set(request, ++nextRequestId);
    const url = new URL(request.url());
    const record = {phase,requestId:requestIds.get(request),method:request.method(),
      path:['http:','https:'].includes(url.protocol)?url.pathname:url.protocol,type:request.resourceType(),...time()};
    if (errorText) record.errorText = errorText;
    result.requestEvents.push(record);
    if (phase === 'started') pendingRequests.set(request, record);
    else pendingRequests.delete(request);
  }
  async function step(label, fn) {
    const record = {label, status:'running'};
    const start = Date.now();
    result.steps.push(record);
    try {
      const value = await fn();
      assert.deepEqual(result.errors, [], 'Unexpected browser errors');
      record.status = 'passed';
      return value;
    } catch (error) {
      record.status = 'failed';
      record.error = error.message;
      record.stack = error.stack;
      record.failedAt = new Date().toISOString();
      throw new Error(result.id + ' / ' + label + ': ' + error.message, {cause:error});
    } finally {
      record.durationMs = Date.now() - start;
    }
  }
  async function capture(suffix) {
    const name = result.id + '-' + suffix + '.png';
    await page.screenshot({path:path.join(dir,name)});
    result.screenshots.push(name);
  }
  try {
    host = await fixture.open(profile, library, hostEnvironment(profile));
    result.assets = await checkAssets(host);
    page = await context.newPage();
    page.setDefaultTimeout(8500);
    page.setDefaultNavigationTimeout(15000);
    // The old document's in-flight requests do not all report back after a navigation;
    // clear them so a later failure names only requests of the document that failed.
    page._reductionBeforeNavigate = () => pendingRequests.clear();
    page.on('pageerror', error => {
      result.errors.push(error.message);
      result.pageErrorEvents.push({...time(),errorText:error.message});
    });
    page.on('requestfinished', request => observeRequest('finished', request));
    page.on('requestfailed', request => observeRequest('failed', request, request.failure()?.errorText));
    await page.setRequestInterception(true);
    page.on('request', request => {
      observeRequest('started', request);
      const url = new URL(request.url());
      let action;
      if (!['blob:', 'data:', 'about:'].includes(url.protocol) && url.origin !== host.base) {
        result.errors.push('Unexpected external request to ' + url.origin);
        action = request.abort();
      } else if (rejectMove && request.method() === 'POST' && url.pathname === '/bridge/submitCardWrite' &&
                 JSON.parse(JSON.parse(request.postData())[0]).action === 'move') {
        result.rejectedMoves++;
        action = request.respond({status:200, contentType:'application/json', body:JSON.stringify({result:JSON.stringify({status:'path_conflict'})})});
      } else {
        action = request.continue();
      }
      action.catch(error => { if (!page.isClosed()) result.errors.push(error.message); });
    });
    page.on('response', res => {
      const url = new URL(res.url());
      if (url.origin === host.base && res.status() >= 400 && url.pathname !== '/favicon.ico') {
        result.errors.push(res.status() + ' ' + url.pathname);
      }
    });
    result.card = await runCardJourney({page, host, step, viewport:result.viewport});
    assert.deepEqual(result.errors, []);
    assert.ok(!rejectMove, 'Negative control did not detect a rejected move');
    await capture('restored');
    result.chat = await runChatJourney({page, host, step, viewport:result.viewport, captureChat:() => capture('chat')});
    result.attachments = await step('逐种核验单附件读卡、原件和拖放位置', () => verifyAttachmentCards({page, host}));
    result.status = 'passed';
  } catch (error) {
    result.status = 'failed';
    result.error = error.message;
    result.stack = error.stack;
    if (error.cause?.stack) result.causeStack = error.cause.stack;
    result.failedAt = new Date().toISOString();
    result.errorsAtFailure = [...result.errors];
    result.pendingRequestsAtFailure = [...pendingRequests.values()];
    if (host) {
      result.hostAtFailure = host.diagnostics();
      const stderrFile = result.id + '-host-stderr.log';
      await fs.writeFile(path.join(dir,stderrFile), result.hostAtFailure.stderr);
      result.hostAtFailure.stderrFile = stderrFile;
      const probes = ['/', '/bridge/loadHistory'].map(async route => {
        const started=Date.now();
        try {
          const response=await fetch(host.base+route,{signal:AbortSignal.timeout(3000),
            ...(route.startsWith('/bridge/') ? {method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:'[]'} : {})});
          const bytes=await response.arrayBuffer();
          return {path:route,status:response.status,bytes:bytes.byteLength,elapsedMs:Date.now()-started};
        } catch (error) { return {path:route,errorText:error.message,elapsedMs:Date.now()-started}; }
      });
      const dump = (async () => {
        const snapshot=result.hostAtFailure;
        if (!snapshot.pid || snapshot.exitCode !== null || snapshot.signalCode !== null) return {skipped:'host already exited'};
        const file=result.id+'-host-threads.log';
        const jcmd=path.join(path.dirname(fixture.java), process.platform==='win32'||fixture.windowsDistribution?'jcmd.exe':'jcmd');
        try {
          const observed=await promisify(execFile)(jcmd,[String(snapshot.pid),'Thread.print','-l'],{timeout:8000,maxBuffer:4*1024*1024,windowsHide:true});
          await fs.writeFile(path.join(dir,file),observed.stdout+observed.stderr);
          return {pid:snapshot.pid,file,captured:true,...time()};
        } catch (error) {
          await fs.writeFile(path.join(dir,file),(error.stdout||'')+(error.stderr||'')+'\n'+error.message);
          return {pid:snapshot.pid,file,captured:false,errorText:error.message,...time()};
        }
      })();
      result.hostProbes = await Promise.all(probes);
      result.hostThreadDump = await dump;
      result.hostAfterEvidence = host.diagnostics();
    }
    if (page && !page.isClosed()) {
      try {
        result.failureDocument = await page.evaluate(() => ({
          readyState:document.readyState, timeOrigin:performance.timeOrigin,
          activeElement:{id:document.activeElement?.id || '', tag:document.activeElement?.tagName || ''},
          nativeEventsBound:typeof window.Native?.onHistoryChanged === 'function',
          messageRows:document.querySelectorAll('#messages .msg-row').length,
          controls:['tabStream','micBtn','textMode','textInput','sendBtn','splash'].map(id => {
            const element=document.getElementById(id);
            if (!element) return {id,present:false};
            const rect=element.getBoundingClientRect(),style=getComputedStyle(element);
            return {id,present:true,connected:element.isConnected,visible:element.checkVisibility({opacityProperty:true,visibilityProperty:true}),
              display:style.display,visibility:style.visibility,disabled:element.disabled === true,
              rect:{x:rect.x,y:rect.y,width:rect.width,height:rect.height}};
          })
        }));
      } catch (probeError) { result.failureDocumentError = probeError.message; }
      try { await capture('failure'); } catch (captureError) { result.screenshotError = captureError.message; }
    }
    throw error;
  } finally {
    try { await context.close(); }
    finally {
      if (host) {
        result.hostPid = host.pid;
        await host.close();
        result.hostShutdown = host.diagnostics().shutdown;
      }
    }
  }
}

async function main() {
  const args = process.argv.slice(2);
  if (args.length && !(args.length === 1 && args[0] === '--reject-move')) throw Error('Usage: npm run test:frontend [-- --reject-move]');
  const rejectMove = args.length === 1;
  const dir = await evidenceDir();
  const report = {schema:2, status:'running', startedAt:new Date().toISOString(), syntheticData:true,
    host:'isolated-desktop', negativeControl:rejectMove ? 'reject-move' : null, scenarios:[]};
  const reportFile = path.join(dir, 'report.json');
  // Claim this directory before any screenshots are created, including concurrent invocations.
  await fs.writeFile(reportFile, JSON.stringify(report, null, 2) + '\n', {flag:'wx'});
  const library = path.resolve(process.env.REDUCTION_TEST_LIBRARY || path.join(root, 'platform/windows/build/install/reduction/lib'));
  const windows = fixture.windowsDistribution;
  let browser, closeBrowser, home;
  console.log('Frontend evidence: ' + dir);
  try {
    const {runCardJourney} = await import('../platform/windows/card-lifecycle-ui.mjs');
    report.desktopJarSha256 = sha(await fs.readFile(path.join(library, 'desktop.jar')));
    // Windows' Java selector binds an AF_UNIX socket under USERPROFILE. Keep that path short
    // and outside the virtualized AppData temp directory used by some desktop launchers.
    // The Windows host reads its home from the Windows filesystem, so both must match.
    const scratch = windows ? interop.windowsScratch().posix
      : process.platform === 'win32' ? path.join(os.homedir(), '.cache') : os.tmpdir();
    await fs.mkdir(scratch, {recursive:true});
    home = await fs.mkdtemp(path.join(scratch, 'rui-'));
    // A JAR loaded through \\wsl.localhost cannot report its package identity;
    // run the Windows host and browser from a local Windows copy of the distribution.
    let runLibrary = library;
    if (windows) {
      runLibrary = path.join(home, 'library');
      await fs.cp(library, runLibrary, {recursive:true});
      ({browser, close:closeBrowser} = await launchWindowsBrowser(home));
    } else {
      const executablePath = process.env.CHROME_PATH || process.env.REDUCTION_TEST_BROWSER || (process.platform === 'win32'
        ? path.join(process.env['ProgramFiles(x86)'] || 'C:/Program Files (x86)', 'Microsoft/Edge/Application/msedge.exe')
        : '/usr/bin/google-chrome');
      browser = await require('puppeteer-core').launch({executablePath, headless:true, args:['--disable-dev-shm-usage']});
      closeBrowser = () => browser.close();
    }
    report.browser = await browser.version();
    report.standaloneRenderer = await verifyStandaloneRenderer(browser);
    for (const surface of surfaces) {
      const result = {...surface, status:'running', steps:[], screenshots:[], errors:[], rejectedMoves:0};
      report.scenarios.push(result);
      const profile = path.join(home, surface.id);
      await fs.mkdir(profile);
      try {
        await runSurface(browser, runLibrary, profile, dir, result, rejectMove, runCardJourney);
        console.log('PASS ' + result.id + ': ' + result.steps.length + ' interaction steps');
      } catch (error) {
        result.status = 'failed';
        result.error ??= error.message;
        console.error('FAIL ' + result.id + ': ' + result.error);
      }
    }
    const failures = report.scenarios.filter(scenario => scenario.status === 'failed');
    if (failures.length) throw Error(failures.map(scenario => scenario.error).join('\n'));
    assert.equal(sha(await fs.readFile(path.join(library, 'desktop.jar'))), report.desktopJarSha256,
      'The desktop JAR changed during frontend verification; rerun with a single build.');
    report.status = 'passed';
  } catch (error) {
    report.status = 'failed';
    report.error = error.message;
    throw error;
  } finally {
    try {
      try { if (closeBrowser) report.browserShutdown = await closeBrowser(); }
      finally { if (home) await fs.rm(home, {recursive:true, force:true}); }
    } catch (error) {
      report.status = 'failed';
      report.cleanupError = error.message;
      throw error;
    } finally {
      report.finishedAt = new Date().toISOString();
      await fs.writeFile(reportFile + '.tmp', JSON.stringify(report,null,2) + '\n', {flag:'wx'});
      await fs.rename(reportFile + '.tmp', reportFile);
    }
  }
}

main().catch(error => { console.error(error.message); process.exitCode = 1; });
