const { hostCards } = require('../../support/card-write-fixture.cjs');
// Run after :platform:windows:installDist, with a JDK on PATH or REDUCTION_TEST_JAVA pointing to its java.
const assert = require('node:assert/strict');
const {execFileSync} = require('node:child_process');
const {createHash} = require('node:crypto');
const fs = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');
const {open, java} = require('../../support/desktop/isolated-host.cjs');

const tag = bytes => '"' + createHash('sha256').update(bytes).digest('hex') + '"';
const conditional = (host, route, value, headers = {}) =>
  fetch(host.base + route, {headers: {'If-None-Match': value, ...headers}});

async function body(response) {
  assert.equal(response.status, 200, response.url);
  return Buffer.from(await response.arrayBuffer());
}

async function hit(response, expectedTag) {
  assert.equal(response.status, 304, response.url);
  assert.equal(response.headers.get('etag'), expectedTag);
  assert.equal(response.headers.get('cache-control'), 'private, no-cache');
  assert.equal((await response.arrayBuffer()).byteLength, 0);
}

async function checkRoutes(host) {
  for (const route of ['/', '/index.html']) {
    const page = await conditional(host, route, '*');
    assert.match((await body(page)).toString(), /<script src="\.\/desktop\.js"><\/script>/);
    assert.equal(page.headers.get('cache-control'), 'no-store');
    assert.equal(page.headers.get('etag'), null);
  }
  const health = await conditional(host, '/personal/health', '*', {'X-Reduction': '1'});
  await body(health);
  assert.equal(health.headers.get('cache-control'), 'no-store');
  assert.equal(health.headers.get('etag'), null);
  assert.equal((await conditional(host, '/personal/health', '*')).status, 403);
  assert.equal((await conditional(host, '/desktop.js', '*', {Origin: 'https://other.example'})).status, 403);
  assert.equal((await fetch(host.base + '/desktop.js', {method: 'HEAD', headers: {'If-None-Match': '*'}})).status, 403);
  assert.equal((await conditional(host, '/missing-cache-fixture.js', '*')).status, 404);

  const media = Buffer.from('{"synthesized":true}');
  const id = await host.call('stageCardAttachment', ['cache.json','application/json',media.toString('base64')]);
  assert.match(id,/^[0-9a-f]{32}$/);
  const document = '<html><body><a data-attachment="media:'+id+'">Evidence</a></body></html>';
  const mounted = await hostCards(host).create('Cache evidence test', '', document);
  assert.equal(mounted.status,'created');
  const card = await conditional(host, '/card-media/file/' + id, '*');
  assert.deepEqual(await body(card), media);
  assert.equal(card.headers.get('etag'), null);
  for (const [route, headers, name, value] of [
    ['/gaze-webgazer/frame.html', {}, 'content-security-policy', 'sandbox allow-scripts'],
    ['/gaze-webgazer/vendor/webgazer.js', {Origin: 'null'}, 'access-control-allow-origin', '*']
  ]) {
    const first = await fetch(host.base + route, {headers});
    const expected = tag(await body(first));
    assert.equal(first.headers.get(name), value);
    const repeat = await conditional(host, route, 'W/' + expected, headers);
    await hit(repeat, expected);
    assert.equal(repeat.headers.get(name), value);
  }
}

async function checkLiveOverlay(host, directory) {
  const route = '/live-cache-fixture.css';
  const file = path.join(directory, route.slice(1));
  const stamp = new Date('2024-01-01T00:00:00Z');
  let previousTag = '"absent"';
  for (const text of ['a{color:red}', 'a{color:tan}']) {
    await fs.writeFile(file, text);
    await fs.utimes(file, stamp, stamp);
    const response = await conditional(host, route, previousTag);
    assert.equal((await body(response)).toString(), text);
    previousTag = tag(text);
    assert.equal(response.headers.get('etag'), previousTag);
    await hit(await conditional(host, route, previousTag), previousTag);
  }
}

async function main() {
  const directory = await fs.mkdtemp(path.join(os.tmpdir(), 'reduction-web-asset-cache-'));
  const profile = path.join(directory, 'profile');
  const overlay = path.join(directory, 'overlay');
  const jar = path.join(path.dirname(java), process.platform === 'win32' ? 'jar.exe' : 'jar');
  const file = 'packaged-cache-fixture.js';
  const font = '/skins/handwritten_letter/letter-hand.woff2';
  let previousTag = '"absent"', fontTag;
  try {
    await fs.mkdir(overlay);
    for (const version of ['one', 'two']) {
      const archive = path.join(directory, version + '.jar');
      const content = 'window.fixture = "' + version + '";';
      await fs.writeFile(path.join(directory, file), content);
      execFileSync(jar, ['--create', '--file', archive, '-C', directory, file], {windowsHide: true});
      const env = Object.fromEntries(Object.entries(process.env).filter(([key]) => !/^REDUCTION_/i.test(key)));
      env.REDUCTION_TEST_CLASSES = [archive, overlay].join(path.delimiter);
      env.REDUCTION_TOOLS_DIR = path.join(directory, 'tools');
      const host = await open(profile, process.env.REDUCTION_TEST_LIBRARY, env);
      try {
        const response = await conditional(host, '/' + file, previousTag);
        assert.equal((await body(response)).toString(), content);
        previousTag = tag(content);
        assert.equal(response.headers.get('etag'), previousTag);
        await hit(await conditional(host, '/' + file, '"another,tag", W/' + previousTag), previousTag);
        if (version === 'one') {
          const first = await fetch(host.base + font);
          fontTag = tag(await body(first));
          assert.equal(first.headers.get('etag'), fontTag);
          await checkRoutes(host);
          await checkLiveOverlay(host, overlay);
        } else {
          await hit(await conditional(host, font, fontTag), fontTag);
        }
      } finally { await host.close(); }
    }
    console.log('PASS packaged resource upgrades, unchanged font, editable overlay, private routes and gaze headers');
  } finally { await fs.rm(directory, {recursive: true, force: true}); }
}

main().catch(error => { console.error(error); process.exitCode = 1; });
