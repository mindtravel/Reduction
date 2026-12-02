import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import test from 'node:test';
import {builtPlugins, checkProducts} from './check-products.mjs';

function fixture(t, build, plugins, skins = ['plain']) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'products-'));
  t.after(() => fs.rmSync(root, {recursive: true, force: true}));
  const put = (file, text) => { fs.mkdirSync(path.dirname(path.join(root, file)), {recursive: true}); fs.writeFileSync(path.join(root, file), text); };
  put('host/build.gradle.kts', build);
  put('dev/release/config/products.json', JSON.stringify({version: 1, libraries: ['tool/support'],
    products: {host: {build: 'host/build.gradle.kts', plugins}}, skins}));
  for (const directory of ['plugin/tool/calculator', 'plugin/tool/support', 'plugin/model/deepseek', 'plugin/skin/plain'])
    fs.mkdirSync(path.join(root, directory), {recursive: true});
  return root;
}
const build = 'dependencies {\n    runtimeOnly(project(":plugin:tool:calculator"))\n    implementation(project(":plugin:tool:support"))\n' +
  '    testImplementation(project(":plugin:model:deepseek"))\n}';

test('shared libraries and test-only dependencies are not products\' plugins', () => {
  assert.deepEqual([...builtPlugins(build, ['tool/support'])], ['tool/calculator']);
});
test('a manifest that matches the build file passes', t => {
  assert.deepEqual(checkProducts(fixture(t, build, {tool: ['calculator']})).errors, []);
});
test('a plugin built in but not listed is reported', t => {
  const report = checkProducts(fixture(t, build.replace('testImplementation', 'implementation'), {tool: ['calculator']}));
  assert.match(report.errors.join('\n'), /builds in model\/deepseek/);
});
test('a plugin listed but not built in, or not on disk, is reported', t => {
  const report = checkProducts(fixture(t, build, {tool: ['calculator'], model: ['deepseek', 'absent']}));
  assert.match(report.errors.join('\n'), /lists model\/deepseek, which host\/build.gradle.kts does not build in/);
  assert.match(report.errors.join('\n'), /plugin\/model\/absent does not exist/);
});
test('skins must match the directories on disk', t => {
  assert.match(checkProducts(fixture(t, build, {tool: ['calculator']}, ['other'])).errors.join('\n'), /skins on disk are plain/);
});
