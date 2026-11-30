// Run against a supplied Windows shell directory, without opening Explorer or moving user windows.
import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {copyFile, mkdtemp, readFile, realpath, rm} from 'node:fs/promises';
import http from 'node:http';
import {tmpdir} from 'node:os';
import path from 'node:path';
import {promisify} from 'node:util';
import {collectWebAssets} from '../../../build/assemble-web-assets.mjs';
import {previewSettings} from '../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {repositoryRoot} from '../../support/repository.cjs';

const run = promisify(execFile);
assert.equal(process.platform, 'win32', 'The native workspace folder contract needs Windows');
assert.equal(process.argv.length, 3, 'Usage: node dev/checks/platform/windows/workspace-folder-handoff.mjs <shell-directory>');
const shellDirectory = path.resolve(process.argv[2]);
const root = repositoryRoot(import.meta.url);
const {machine} = await readDocumentedMachine(path.join(root, 'docs/platform/windows/chief/workspace-chief.md'), {
  section:'全屏卡片打开工作区文件夹',
  labels:{WF01:'宿主接受打开请求后卡片让位', WF02:'打开请求失败并显示错误', WF03:'返回原全屏卡片'},
});
const {assets} = await collectWebAssets();
const desktop = path.join(root, 'platform/windows/resources');
assets.set('desktop.js', await readFile(path.join(desktop, 'desktop.js')));
assets.set('desktop.css', await readFile(path.join(desktop, 'desktop.css')));
assets.set('index.html', assets.get('index.html').toString('utf8').replace('</head>',
  '<link rel="stylesheet" href="/desktop.css"><script src="/desktop.js"></script></head>'));
const types = new Map([['.js','text/javascript'], ['.mjs','text/javascript'], ['.css','text/css'],
  ['.json','application/json'], ['.html','text/html; charset=utf-8'], ['.svg','image/svg+xml']]);
const requests = [];
const settings = JSON.stringify(previewSettings());
const workspace = {id:'folder-fixture', bound:true, path:'fixture', total:0, counts:{}};
let requestFailure;

const server = http.createServer(async (request, response) => {
  response.setHeader('Cache-Control', 'no-store');
  const url = new URL(request.url, 'http://localhost');
  const json = (status, value) => response.writeHead(status, {'Content-Type':'application/json'}).end(JSON.stringify(value));
  if (request.method === 'POST') {
    let body = '';
    for await (const part of request) body += part;
    if (url.pathname === '/chief/open-folder') {
      try {
        assert.deepEqual(JSON.parse(body), {project:workspace.id});
        assert.equal(request.headers['x-reduction'], '1');
        assert(requests.length < 2, 'Unexpected duplicate folder request');
        const status = requests.length === 0 ? 400 : 200;
        requests.push(status);
        return json(status, status === 400 ? {error:'fixture folder unavailable'} : {ok:true});
      } catch (error) {
        requestFailure = error;
        return json(500, {error:'Incorrect folder request'});
      }
    }
    if (url.pathname === '/chief/directory') return json(200, [workspace]);
    if (url.pathname === '/chief/topics') return json(200, {});
    if (url.pathname.startsWith('/chief/')) return json(200, []);
    if (url.pathname === '/bridge/loadSettings') return json(200, {result:settings});
    if (url.pathname === '/bridge/loadHistory') return json(200, {result:'[]'});
    return json(200, {result:null});
  }
  if (url.pathname === '/events') return response.writeHead(200, {'Content-Type':'text/event-stream'}).end();
  const asset = url.pathname === '/' ? 'index.html' : url.pathname.slice(1);
  const bytes = assets.get(asset);
  if (bytes === undefined) return response.writeHead(404).end();
  response.writeHead(200, {'Content-Type':types.get(path.extname(asset)) || 'application/octet-stream'}).end(bytes);
});

const temporary = await realpath(tmpdir());
const scratch = await mkdtemp(path.join(temporary, 'reduction-workspace-folder-'));
try {
  for (const file of ['ReductionPet.exe', 'Microsoft.Web.WebView2.Core.dll', 'Microsoft.Web.WebView2.Wpf.dll', 'WebView2Loader.dll']) {
    await copyFile(path.join(shellDirectory, file), path.join(scratch, file));
  }
  const compiler = path.join(process.env.WINDIR, 'Microsoft.NET/Framework64/v4.0.30319');
  const frameworkReferences = ['WPF/PresentationCore.dll', 'WPF/PresentationFramework.dll', 'WPF/WindowsBase.dll',
    'WPF/UIAutomationClient.dll', 'WPF/UIAutomationTypes.dll', 'System.Xaml.dll', 'System.Web.Extensions.dll', 'System.Drawing.dll'];
  const references = frameworkReferences.map(file => '/r:' + path.join(compiler, file));
  for (const file of ['Microsoft.Web.WebView2.Core.dll', 'Microsoft.Web.WebView2.Wpf.dll']) references.push('/r:' + path.join(scratch, file));
  const probe = path.join(scratch, 'PetReplyCheck.exe');
  await run(path.join(compiler, 'csc.exe'), ['/nologo', '/target:exe', '/platform:x64', '/out:' + probe,
    ...references, path.join(root, 'dev/checks/platform/windows/PetReplyCheck.cs')], {windowsHide:true});
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  const origin = 'http://127.0.0.1:' + server.address().port;
  const result = await run(probe, [path.join(scratch, 'ReductionPet.exe'), origin, '--workspace-folder'],
    {cwd:scratch, windowsHide:true, timeout:45000, encoding:'utf8'});
  assert.ifError(requestFailure);
  assert.deepEqual(requests, [400, 200]);
  const trace = result.stdout.split(/\r?\n/).filter(line => line.startsWith('FOLDER_TRACE '))
    .map(line => JSON.parse(line.slice('FOLDER_TRACE '.length)));
  machine.verifyCoverage([trace]);
  assert.match(result.stdout, /PASS workspace folder HTTP 400 kept panel; HTTP 200 yielded/);
  assert.match(result.stdout, /PASS fixture windows stayed offscreen and never owned foreground/);
  process.stdout.write(result.stdout);
} catch (error) {
  process.stderr.write('Observed folder HTTP statuses: ' + requests.join(', ') + '\n');
  if (error.stdout) process.stderr.write(error.stdout);
  if (error.stderr) process.stderr.write(error.stderr);
  throw error;
} finally {
  server.closeAllConnections();
  await new Promise(resolve => server.close(resolve));
  const actual = await realpath(scratch);
  assert.equal(path.dirname(actual), temporary);
  assert(path.basename(actual).startsWith('reduction-workspace-folder-'));
  await rm(actual, {recursive:true, force:true, maxRetries:6, retryDelay:150});
}
