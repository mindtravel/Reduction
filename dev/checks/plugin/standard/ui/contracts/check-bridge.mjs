import {importSource} from '../../../../support/browser/source-modules.mjs';
import {repositoryRoot} from '../../../../support/repository.cjs';
import assert from 'node:assert/strict';
import { readdirSync, readFileSync, statSync } from 'node:fs';
import { basename, dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { createRequire } from 'node:module';
const ts = createRequire(new URL('../../../../package.json', import.meta.url))('typescript');
import { isDocumentHandler } from '../../../../../build/build-document-catalog.mjs';
const { androidOnlyMethods, bridgeMethods, desktopOnlyMethods } = await importSource('js/core/bridge-contract.js');

const root = repositoryRoot(import.meta.url);
const webAssets = process.argv[2];
if (!webAssets) throw new Error('Pass the generated web assets directory: node check-bridge.mjs <directory>');
const layout = JSON.parse(readFileSync(join(root, 'dev/build/web-layout.json'), 'utf8'));
const newestSource = Math.max(...layout.assets.map(asset => statSync(join(root, asset.source)).mtimeMs));
if (statSync(join(webAssets, 'js/core/bridge.d.ts')).mtimeMs < newestSource)
  throw new Error('Generated web assets are older than their sources. Rebuild :assembleWebAssets before checking them.');
const javascript = join(webAssets, 'js');
const read = name => readFileSync(join(root, name), 'utf8');
const kotlinFields = { String: 'string', Int: 'int', Boolean: 'boolean', Unit: 'void' };

const android = read('platform/android/src/ui/bridge/AndroidBridge.kt');
const petOverlay = read('platform/android/src/ui/overlay/PetOverlay.kt');
assert.doesNotMatch(petOverlay, /^import com\.mindtravel\.reduction\.feature\.(?:chat|voice)\./m,
  'The Android pet uses PetHost for chat, cards and recording');
const androidSignatures = {};
for (const match of android.matchAll(/@JavascriptInterface\s+fun\s+(\w+)\(([^)]*)\)\s*:\s*(\w+)\s*=/g)) {
  const [, name, args, result] = match;
  const parameters = args ? args.split(',').map(arg => arg.trim().match(/^\w+\s*:\s*(\w+)$/)?.[1]) : [];
  androidSignatures[name] = [result, ...parameters].map(type => kotlinFields[type]);
}
assert.equal(Object.keys(androidSignatures).length, [...android.matchAll(/@JavascriptInterface/g)].length,
  'Every Android bridge method needs an explicit primitive return type');
assert.deepEqual(androidSignatures,
  Object.fromEntries(Object.entries(bridgeMethods).filter(([name]) => !desktopOnlyMethods.includes(name))),
  'Android JavascriptInterface signatures must match the web contract');

const desktop = read('app/desktop-host/src/http/DesktopBridge.kt')
  .split('private fun bridge(method: String, args: JSONArray): Any? = when (method) {')[1]?.split('else -> throw UnknownBridgeMethod()')[0];
assert.ok(desktop, 'Desktop bridge dispatch must have named cases');
const desktopCases = new Map();
const branches = [...desktop.matchAll(/^ {8}("(?:\w+)"(?:, "\w+")*) ->/gm)];
for (const [i, branch] of branches.entries()) {
  const end = branches[i + 1]?.index ?? desktop.length;
  const body = desktop.slice(branch.index + branch[0].length, end);
  for (const [name] of branch[1].matchAll(/\w+/g)) {
    desktopCases.set(name, [...body.matchAll(/args\.get(String|Boolean|Int)\((\d+)\)/g)]
      .map(([, type, index]) => [Number(index), kotlinFields[type]]));
  }
}
const proxy = read('app/desktop-host/resources/desktop.js');
const localMethods = new Set([...proxy.split('const here = {')[1].split('window.Android =')[0]
  .matchAll(/^\s+(\w+):\s*\([^)]*\)\s*=>/gm)].map(match => match[1]));
const internalMethods = ['voiceStart', 'voiceRelease', 'voiceAsrFailed', 'nativeAudio', 'inspectReductionPanel'];
for (const name of desktopCases.keys()) {
  assert.ok(Object.hasOwn(bridgeMethods, name) || internalMethods.includes(name), `Unlisted desktop method ${name}`);
}
for (const name of localMethods) {
  assert.ok(Object.hasOwn(bridgeMethods, name), `Unlisted browser-owned bridge method ${name}`);
}
for (const [method, [, ...args]] of Object.entries(bridgeMethods)) {
  if (androidOnlyMethods.includes(method)) {
    assert.ok(!desktopCases.has(method) && !localMethods.has(method), `Unexpected desktop method ${method}`);
    continue;
  }
  assert.ok(desktopCases.has(method) || localMethods.has(method), `Missing desktop bridge method ${method}`);
  for (const [index, type] of desktopCases.get(method) ?? []) {
    assert.equal(args[index], type, `Desktop bridge method ${method} parameter ${index + 1}`);
  }
}

function sources(directory) {
  return readdirSync(directory, { withFileTypes: true }).flatMap(entry => {
    const path = join(directory, entry.name);
    if (entry.isDirectory()) return sources(path);
    return entry.name.endsWith('.js') ? [path] : [];
  });
}
const files = sources(webAssets).filter(path => !path.includes('vendor'));
const program = ts.createProgram(files, {
  allowJs: true, checkJs: true, noEmit: true, target: ts.ScriptTarget.ES2022,
  module: ts.ModuleKind.ES2022, moduleResolution: ts.ModuleResolutionKind.Bundler,
});
let calls = 0;
const bridgeDeclaration = resolve(javascript, 'core/bridge.d.ts');
const checker = program.getTypeChecker();
const errors = [];
for (const path of files) {
  const file = program.getSourceFile(path);
  const bridgeCalls = [];
  function walk(node) {
    if (dirname(path) === join(javascript, 'features', 'cards') && isDocumentHandler(basename(path))) {
      if (ts.isImportDeclaration(node) && ts.isStringLiteral(node.moduleSpecifier)) {
        assert.doesNotMatch(node.moduleSpecifier.text, /(?:source-storage|core\/bridge)\./,
          'Source views get file operations from the document module');
      }
      if (ts.isCallExpression(node) && ts.isIdentifier(node.expression)) {
        assert.notEqual(node.expression.text, 'fetch', 'Source views get file operations from the document module');
      }
    }
    if (ts.isCallExpression(node) && ts.isIdentifier(node.expression) && node.expression.text === 'callBridge') {
      const signature = checker.getResolvedSignature(node);
      assert.equal(resolve(signature?.declaration?.getSourceFile().fileName ?? ''), bridgeDeclaration,
        `${file.fileName} callBridge must use the typed production entry`);
      bridgeCalls.push(node);
      calls++;
    }
    node.forEachChild(walk);
  }
  walk(file);
  if (!bridgeCalls.length) continue;
  for (const error of program.getSemanticDiagnostics(file)) {
    if (bridgeCalls.some(call => call.getStart() <= error.start && error.start < call.getEnd())) errors.push(error);
  }
}
assert.ok(calls > 0, 'No production bridge calls were checked');
assert.equal(errors.length, 0, ts.formatDiagnosticsWithColorAndContext(errors, {
  getCanonicalFileName: name => name,
  getCurrentDirectory: () => root,
  getNewLine: () => '\n',
}));
console.log(`Checked ${calls} production calls and ${Object.keys(bridgeMethods).length} web bridge methods`);
