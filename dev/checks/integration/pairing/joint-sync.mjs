import { hostCards } from '../../support/card-write-fixture.cjs';
// The USB reverse mapping exposes only the disposable desktop's encrypted sync routes.
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import fs from 'node:fs/promises';
import http from 'node:http';
import os from 'node:os';
import path from 'node:path';
import {createRequire} from 'node:module';

const require = createRequire(import.meta.url);
const sha = bytes => createHash('sha256').update(bytes).digest('hex');
const bytes = (length, factor, offset) => Buffer.from(Uint8Array.from({length}, (_, i) => i * factor + offset));

export async function checkJointSync({adb, library, java, output, connection, linkOnly=false, environmentName}) {
  // isolated-host resolves its Java executable on import.
  process.env.REDUCTION_TEST_JAVA = java;
  const fixture = require('../../support/desktop/isolated-host.cjs');
  const example = randomUUID();
  // Windows' Java selector uses a bounded-length Unix socket path below USERPROFILE.
  const scratch = process.platform === 'win32' ? path.join(os.homedir(),'.cache') : os.tmpdir();
  await fs.mkdir(scratch,{recursive:true});
  const profile = await fs.mkdtemp(path.join(scratch, 'rj-'));
  const workspace = path.join(profile, 'authorized-workspace');
  const env = Object.fromEntries(['PATH','Path','SystemRoot','WINDIR','SystemDrive','TEMP','TMP','TMPDIR','ComSpec','PATHEXT','LANG','LC_ALL','JAVA_HOME']
    .filter(key => process.env[key]).map(key => [key, process.env[key]]));
  Object.assign(env, {HOME:profile, USERPROFILE:profile, LOCALAPPDATA:profile, APPDATA:profile,
    XDG_CONFIG_HOME:path.join(profile,'config'),XDG_DATA_HOME:path.join(profile,'data')});
  const result = {status:'running', environment:environmentName || 'Physical Android SQLite + Windows JVM, ADB USB reverse', checks:[], requests:{}};
  const readback = path.join(output, 'report.json');
  const mark = name => result.checks.push(name);
  let host, relay, reversePort;
  let interrupted = false;
  let phoneEditExchange = 0;
  try {
    if (!linkOnly) {
      await fs.mkdir(workspace);
      await fs.mkdir(path.join(profile,'data'));
      const {seedAgentLedger} = require('../../support/desktop/agent-ledger-fixture.cjs');
      seedAgentLedger(path.join(profile,'data','harness.sqlite3'),{schemaVersion:1,last:41,conflicts:[],runs:[{
        number:41,id:'joint-task-'+example,task:'Check restored tasks',taskTitle:'Completed-'+example,
        projectId:'joint-workspace',folder:workspace,folderName:'Fixture',phase:'observed',write:false,
        startedAt:100,endedAt:200,outcome:'完成',result:'delivered-'+example
      }]});
    }
    host = await fixture.open(profile, library, env);
    const names=linkOnly ? ['health'] : ['health','join','exchange','parts'];
    const routes = new Map(names.map(name => ['/' + example + '/personal/' + name, name]));
    if (!linkOnly) routes.set('/' + example + '/control/exchange','control');
    relay = http.createServer(async (request, response) => {
      try {
        const route = routes.get(request.url);
        if (!route || request.method !== (route === 'health' ? 'GET' : 'POST') ||
            request.headers['x-reduction'] !== '1') return response.writeHead(404).end();
        const chunks = [];
        let length = 0;
        for await (const chunk of request) {
          length += chunk.length;
          if (length > 16 * 1024 * 1024) return response.writeHead(413).end();
          chunks.push(chunk);
        }
        const target = await fetch(host.base + (route==='control' ? '/control/exchange' : '/personal/' + route), {
          method:request.method, headers:{'X-Reduction':'1','Content-Type':'application/json'},
          body:request.method === 'POST' ? Buffer.concat(chunks) : undefined, signal:AbortSignal.timeout(connection.requestTimeoutMs)
        });
        const reply = Buffer.from(await target.arrayBuffer());
        result.requests[route] = (result.requests[route] || 0) + 1;
        // LibraryTransfer sends offer, parts, then commit. Lose the reply only after Windows accepted commit.
        if (route === 'exchange' && request.headers['x-test-phase'] === 'phone-edit' && target.ok) phoneEditExchange++;
        if (!interrupted && route === 'exchange' && request.headers['x-test-phase'] === 'phone-edit' && phoneEditExchange===2 && target.ok) {
          interrupted = true;
          result.interruptedAfter='windows-accepted-commit';
          return response.writeHead(503, {'X-Test-Interruption':'once'}).end();
        }
        response.writeHead(target.status, {'Content-Type':'application/json','Cache-Control':'no-store'}).end(reply);
      } catch (error) {
        result.relayError=error.cause?.code || error.name;
        if (!response.headersSent) response.writeHead(502);
        response.end();
      }
    });
    await new Promise((resolve, reject) => relay.once('error', reject).listen(connection.windowsPort, '127.0.0.1', resolve));
    const hostPort = relay.address().port;
    // tcp:0 always allocates a new device endpoint. Only a user-selected fixed port can be rebound.
    const allocated = (await adb(['reverse',...(connection.phonePort ? ['--no-rebind'] : []),
      'tcp:' + connection.phonePort,'tcp:' + hostPort])).trim();
    reversePort = String(connection.phonePort || allocated);
    assert.match(reversePort, /^\d{1,5}$/);
    const mapping = 'tcp:' + reversePort + ' tcp:' + hostPort;
    const mapped = async () => (await adb(['reverse','--list'])).split(/\r?\n/).some(line=>line.trim().endsWith(' ' + mapping));
    assert(await mapped(), 'USB reverse mapping was not established');
    result.connection={transport:'usb-reverse', windowsPort:hostPort, phonePort:Number(reversePort), hostAddress:'127.0.0.1'};
    await fs.writeFile(readback, JSON.stringify(result,null,2) + '\n');
    if (linkOnly) {
      const cause=await fetch(host.base+'/personal/health',{headers:{'X-Reduction':'1'}});
      assert.equal(cause.status,200);
      const expected=await cause.json();
      // Produce HTTP CRLF on Android itself. Windows adb shell translates stdin and stdout newlines.
      // The UUID is generated here and the returned port has already been checked as decimal digits.
      const request=`{ printf 'GET /${example}/personal/health HTTP/1.0\\r\\nHost: 127.0.0.1\\r\\nX-Reduction: 1\\r\\nConnection: close\\r\\n\\r\\n'; sleep 2; } | toybox nc -w 5 127.0.0.1 ${reversePort}`;
      const response=await adb(['shell','-T',request]);
      const [head, body] = response.replace(/\r+\n/g,'\n').split('\n\n');
      result.httpStatusLine=(head.split(/\r?\n/)[0] || '').slice(0,80);
      assert(/^HTTP\/1\.[01] 200\b/.test(head),'No HTTP 200 response on the phone');
      assert.equal(typeof expected.library,'string');
      assert.deepEqual(JSON.parse(body),expected);
      assert.equal(result.requests.health,1);
      result.protocol=expected.protocol;
      result.environment='Physical Android USB transport and isolated Windows Reduction backend';
      mark('Windows health response and test-library identity verified from the phone');
      result.status='passed';
      return result;
    }
    const pcBytes = bytes(320137, 37, 11);
    const phoneBytes = bytes(210071, 19, 7);
    const desktopTitle = 'Desktop-' + example;
    const settings=JSON.parse(await host.call('loadSettings',[]));
    const {saveSettings}=require('../../support/desktop/settings-fixture.cjs');
    assert(await saveSettings(host.call.bind(host),{...settings,agentDirectories:[{projectId:'joint-workspace',path:workspace,writable:false}]}));
    assert(await hostCards(host).put(desktopTitle, 'fixture', '<p>from-desktop-' + example + '</p>'));
    assert(await host.call('attachCardFile', [desktopTitle,'desktop.bin',pcBytes.toString('base64')]));
    // Prime a desktop that still remembers the pre-uninstall installation.
    const health=await fetch(host.base+'/personal/health',{headers:{'X-Reduction':'1'}}).then(res=>res.json());
    const oldPeer=await host.post('/personal/pair',{library:health.library,phone:sha(Buffer.from('previous-'+example))});
    assert.equal(oldPeer.library,health.library);
    const previous=await host.post('/chief/phone-assistant-settings',{action:'status'});
    assert.match(previous.peer,/^[a-f0-9]{64}$/);
    const invitation = await host.post('/chief/phone-invitation', {action:'replace',peer:previous.peer});
    assert.match(invitation.code, /^[a-f0-9]{32}$/);
    // Never write the ephemeral invitation or encrypted envelopes to the report.
    const outputText = await adb(['shell','am','instrument','-w','-e','case','joint-desktop-sync',
      '-e','port',reversePort,'-e','run',example,'-e','invitation',invitation.code,
      'com.mindtravel.deepseekassistant.debug.test/com.mindtravel.reduction.platform.android.CardRenderInstrumentation']);
    const match = outputText.match(/^INSTRUMENTATION_RESULT: result=(\{[^\r\n]+\})\r?$/m);
    if (!match || !/^INSTRUMENTATION_CODE: -1\s*$/m.test(outputText)) {
      throw Error('Android sync test failed: ' + outputText.replaceAll(invitation.code,'[invitation]').slice(-2200));
    }
    const phone = JSON.parse(match[1]);
    assert.equal(phone.status,'passed');
    assert.equal(phone.run,example);
    for (const route of ['health','join','exchange','parts','control']) assert(result.requests[route] > 0, route);
    mark('fresh installation joined the existing desktop library with an explicit replacement invitation');
    assert.equal(phone.workspace,'joint-workspace');
    assert.equal(phone.taskNumber,41);
    assert.equal(phone.taskResult,'delivered-'+example);
    mark('fresh phone read the authorized workspace, its completed task and result without a local model key');
    assert.equal(phone.desktopAttachmentSha256,sha(pcBytes));
    mark('phone verified desktop card and original attachment');
    assert(interrupted && phone.retriedAfterLostReply && phone.pairingRestored);
    mark('phone reopened SQLite and retried the interrupted exchange');
    assert.equal(phone.phoneAttachmentSha256,sha(phoneBytes));
    async function confirmDesktop() {
      const cards = JSON.parse(await host.call('listCards', []));
      for (const [id,title,body] of [[phone.desktopCard,'Renamed-' + example,'from-desktop-'],[phone.phoneCard,'Phone-' + example,'from-phone-']]) {
        assert.equal(cards.filter(card=>card.name===title && card.id===id).length,1,title);
        assert.equal(cards.filter(card=>card.name===title).length,1,title);
        assert((await host.call('readCard',[id])).includes(body + example));
      }
      assert(!cards.some(card=>card.name===desktopTitle));
      const response = await fetch(host.base + '/card-media/file/' + encodeURIComponent(phone.phoneAttachment));
      assert.equal(response.status,200);
      assert.equal(sha(Buffer.from(await response.arrayBuffer())),sha(phoneBytes));
    }
    await confirmDesktop();
    mark('Windows verified phone card, rename and original attachment without duplicates');
    await host.close(); host = null;
    host = await fixture.open(profile, library, env);
    await confirmDesktop();
    mark('same IDs, bodies and bytes survived Windows host restart');
    result.desktopToPhone = {bytes:pcBytes.length,sha256:sha(pcBytes)};
    result.phoneToDesktop = {bytes:phoneBytes.length,sha256:sha(phoneBytes)};
    result.status = 'passed';
  } catch (error) {
    result.status = 'failed';
    result.error = error.message;
    throw error;
  } finally {
    try {
      if (reversePort && /^\d+$/.test(reversePort)) {
        const source='tcp:' + reversePort;
        const expected='tcp:' + relay.address().port;
        const forwards=async()=> (await adb(['reverse','--list'])).split(/\r?\n/).map(row=>row.trim().split(/\s+/));
        const binding=(await forwards()).find(row=>row.at(-2)===source);
        if (binding) {
          assert.equal(binding.at(-1),expected,'The reverse mapping changed ownership');
          await adb(['reverse','--remove',source]);
        }
        assert(!(await forwards()).some(row=>row.at(-2)===source && row.at(-1)===expected),'USB mapping survived cleanup');
        result.reverseMappingReleased=true;
      }
    } catch (error) { result.cleanupError=error.message; }
    try {
      if (relay?.listening) { relay.closeAllConnections(); await new Promise(resolve=>relay.close(resolve)); }
    } catch(error) { result.cleanupError ??= error.message; }
    try { await host?.close(); } catch(error) { result.cleanupError ??= error.message; }
    try {
      await fs.rm(profile,{recursive:true,force:true,maxRetries:10,retryDelay:200});
      result.fixtureProfileReleased=true;
    } catch(error) { result.cleanupError ??= error.message; }
    if(result.cleanupError) result.status='failed';
    await fs.writeFile(readback, JSON.stringify(result,null,2) + '\n');
    if(result.cleanupError) throw Error('Sync cleanup failed: '+result.cleanupError);
  }
  return result;
}
