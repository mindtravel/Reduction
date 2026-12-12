import assert from 'node:assert/strict';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';
import {openPreview} from '../../support/browser/browser-fixture.mjs';

const {machine} = await readDocumentedMachine(new URL('../../../../docs/platform/windows/microphone.md', import.meta.url), {
  section:'输入选择状态机',
  labels:{WINMIC01:'选择已连接的输入', WINMIC02:'拔出指定输入', WINMIC03:'同一输入重新连接', WINMIC04:'手动切回系统默认'}
});
const preview = await openPreview();
try {
  const page = await preview.newPage();
  await page.evaluateOnNewDocument(() => {
    document.addEventListener('readystatechange', () => document.documentElement.classList.add('desktop-client'), {once:true});
    const fixture = window.micFixture = {connected:true, selected:'system', status:200, calls:[], captures:0};
    navigator.mediaDevices.getUserMedia = () => { fixture.captures++; throw Error('Unexpected capture'); };
    const original = window.fetch;
    window.fetch = async (input, options) => {
      const route = new URL(input, location.href).pathname;
      if (route === '/chief/tool-plugins') return Response.json({plugins:[]});
      if (route !== '/capture/v2/microphones') {
        if (route.startsWith('/capture/')) fixture.captures++;
        return original(input, options);
      }
      const body = JSON.parse(options.body);
      fixture.calls.push({body,method:options.method,header:new Headers(options.headers).get('X-Reduction')});
      if (fixture.status !== 200) return Response.json({}, {status:fixture.status});
      if (body.id) fixture.selected = body.id;
      const devices = [{id:'system',name:'System default'}];
      if (fixture.connected) devices.push({id:'usb',name:'麦克风 (USB2.0 Device)'});
      return Response.json({selected:fixture.selected, devices});
    };
  });
  await page.goto(preview.origin + '/?capture=1');
  await page.waitForSelector('#settings-page-tab-1');
  await page.click('#settingsBtn');
  await page.waitForSelector('#settings-page-tab-1', {visible:true});
  assert.equal(await page.evaluate(() => micFixture.calls.length), 0);
  const input = '#windowsMicrophone';
  const refresh = '[data-refresh-microphones]';
  async function request(act) {
    const before = await page.evaluate(() => micFixture.calls.length);
    await act();
    await page.waitForFunction(count => micFixture.calls.length > count &&
      !document.querySelector('[data-refresh-microphones]').disabled, {}, before);
  }
  async function tab() {
    await page.click('#settings-page-tab-0');
    await request(() => page.click('#settings-page-tab-1'));
  }
  async function state() {
    return page.$eval(input, select => {
      if (select.disabled || select.value !== window.micFixture.selected) return 'Unconfirmed';
      if (select.value === 'system') return 'Default';
      if (select.value !== 'usb') return 'Unexpected';
      return select.selectedOptions[0].disabled && document.getElementById('windowsMicrophoneStatus').textContent.includes('未连接')
        ? 'Missing' : select.selectedOptions[0].disabled ? 'Unconfirmed' : 'Selected';
    });
  }
  await request(() => page.click('#settings-page-tab-1'));
  assert.equal(await state(), 'Default');
  assert.equal(await page.$eval(input, select => select.labels[0].textContent), '麦克风');
  const trace = [];
  await request(() => page.select(input, 'usb'));
  await tab();
  trace.push({event:'WINMIC01', state:await state()});
  await page.evaluate(() => { micFixture.connected = false; });
  await request(() => page.click(refresh));
  trace.push({event:'WINMIC02', state:await state()});
  await page.evaluate(() => { micFixture.connected = true; });
  await tab();
  trace.push({event:'WINMIC03', state:await state()});
  await page.evaluate(() => { micFixture.connected = false; });
  await request(() => page.click(refresh));
  trace.push({event:'WINMIC02', state:await state()});
  await request(() => page.select(input, 'system'));
  await tab();
  trace.push({event:'WINMIC04', state:await state()});
  machine.verifyCoverage([trace]);
  assert.throws(() => machine.verifyTrace([{event:'WINMIC01',state:'Default'}]), /WINMIC01/);

  await page.evaluate(() => { micFixture.connected = true; });
  await request(() => page.click(refresh));
  await page.evaluate(() => { micFixture.status = 503; });
  await request(() => page.select(input, 'usb'));
  assert.equal(await page.$eval(input, el => el.disabled && !el.value), true);
  assert.match(await page.$eval('#windowsMicrophoneStatus', el => el.textContent), /未能确认/);
  await page.evaluate(() => { micFixture.status = 200; });
  await request(() => page.click(refresh));
  assert.equal(await state(), 'Default');
  await page.evaluate(async () => (await import('/js/core/appearance.js')).applyLanguage('en'));
  await page.waitForFunction(() => document.querySelector('#windowsMicrophone').labels[0].textContent === 'Microphone');
  assert.equal(await page.$eval(input, el => el.options[1].textContent), '麦克风 (USB2.0 Device)');
  await page.evaluate(() => { micFixture.status = 404; });
  await tab();
  assert.equal(await page.$eval('[data-windows-microphones]', el => el.hidden), true);
  await page.click('input[name="pluginGroup"][value="tools"]');
  assert.equal(await page.$eval('[data-import-paper]', el => el.offsetHeight > 0 && !el.disabled), true);
  const {calls,captures} = await page.evaluate(() => window.micFixture);
  assert(calls.every(call => call.method === 'POST' && call.header === '1'));
  assert.deepEqual(calls.filter(call => 'id' in call.body).map(call => call.body), [{id:'usb'}, {id:'system'}, {id:'usb'}]);
  assert.equal(captures, 0);
  console.log('PASS WINMIC01–04, disconnected selection, failed save, unsupported host, language and zero capture calls');
} finally { await preview.close(); }
