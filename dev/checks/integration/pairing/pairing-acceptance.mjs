import {spawn} from 'node:child_process';
import {createRequire} from 'node:module';
import {existsSync} from 'node:fs';
import fs from 'node:fs/promises';
import path from 'node:path';
import {repositoryRoot} from '../../support/repository.cjs';

const repo = repositoryRoot(import.meta.url);
const checks = path.join(repo, 'dev/checks');
const checksRequire = createRequire(path.join(checks, 'package.json'));

function option(name, fallback) {
  const index = process.argv.indexOf('--' + name);
  if (index >= 0 && process.argv[index + 1]) return process.argv[index + 1];
  const assignment = process.argv.find(value => value.startsWith('--' + name + '='));
  return assignment ? assignment.slice(name.length + 3) : fallback;
}

if (process.argv.includes('--help')) {
  console.log('Usage: node dev/checks/integration/pairing/pairing-acceptance.mjs [--output DIR]');
  console.log('Runs headless pairing, authorization, sync, deletion and reconnect acceptance.');
  process.exit(0);
}

const output = path.resolve(option('output', path.join(repo, 'dev/checks/build/pairing-acceptance/latest')));
const startedAt = new Date();
const chrome = [process.env.CHROME_PATH, process.env.REDUCTION_TEST_BROWSER,
  '/usr/bin/google-chrome', '/usr/bin/chromium', '/usr/bin/chromium-browser',
  'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe'].find(candidate => candidate && existsSync(candidate));
const baseEnv = {...process.env, ...(chrome ? {CHROME_PATH: chrome} : {})};
const offline = !['1', 'true'].includes(String(process.env.PAIRING_GRADLE_ONLINE || '').toLowerCase());

function relative(file) {
  return path.relative(output, file).split(path.sep).join('/');
}

async function execute(id, command, args, {cwd = repo, env = baseEnv, log = 'run.log'} = {}) {
  const directory = path.join(output, 'evidence', id);
  await fs.mkdir(directory, {recursive: true});
  const logPath = path.join(directory, log);
  await fs.writeFile(logPath, '$ ' + [command, ...args].join(' ') + '\n\n');
  const descriptor = await fs.open(logPath, 'a');
  const started = Date.now();
  try {
    const child = spawn(command, args, {cwd, env, stdio: ['ignore', descriptor.fd, descriptor.fd]});
    const completion = await new Promise(resolve => {
      child.once('error', error => resolve({code: null, signal: null, error}));
      child.once('close', (code, signal) => resolve({code, signal, error: null}));
    });
    if (completion.error) await fs.appendFile(logPath, '\n' + completion.error.stack + '\n');
    return {...completion, logPath, durationMs: Date.now() - started};
  } finally {
    await descriptor.close();
  }
}

function bash(command) {
  return ['-c', command, 'pairing-acceptance'];
}

function gradle(module, classes, id) {
  const clean = module === 'android' ? ':platform:android:cleanTestDebugUnitTest' : ':data:cleanTest';
  const test = module === 'android' ? ':platform:android:testDebugUnitTest' : ':data:test';
  const args = [...(offline ? ['--offline'] : []), '--console=plain', clean, test,
    ...classes.flatMap(name => ['--tests', name])];
  return execute(id, 'bash', [...bash('. dev/build/env.sh >/dev/null 2>&1; exec "${GRADLE:-./gradlew}" "$@"'), ...args],
    {env: baseEnv});
}

function xmlAttributes(source) {
  const values = {};
  for (const match of source.matchAll(/([A-Za-z_][\w:-]*)="([^"]*)"/g)) values[match[1]] = match[2];
  return values;
}

function decodeXml(value = '') {
  return value.replaceAll('&quot;', '"').replaceAll('&apos;', "'")
    .replaceAll('&lt;', '<').replaceAll('&gt;', '>').replaceAll('&amp;', '&');
}

function parseSuite(xml) {
  const suite = xmlAttributes(xml.match(/<testsuite\b([^>]*)>/)?.[1] || '');
  const cases = [];
  for (const match of xml.matchAll(/<testcase\b([^>]*?)\/>|<testcase\b([^>]*)>([\s\S]*?)<\/testcase>/g)) {
    const attributes = xmlAttributes(match[1] || match[2] || '');
    const body = match[3] || '';
    const failure = body.match(/<(?:failure|error)\b([^>]*)>/);
    cases.push({
      name: decodeXml(attributes.name || ''),
      status: failure ? 'failed' : body.includes('<skipped') ? 'skipped' : 'passed',
      message: failure ? decodeXml(xmlAttributes(failure[1]).message || '') : ''
    });
  }
  return {
    tests: Number(suite.tests || cases.length),
    failures: Number(suite.failures || cases.filter(row => row.status === 'failed').length),
    errors: Number(suite.errors || 0),
    skipped: Number(suite.skipped || cases.filter(row => row.status === 'skipped').length),
    cases
  };
}

function statusFrom(suites, exitCode) {
  const failed = suites.some(suite => suite.failures || suite.errors) ||
    suites.some(suite => suite.cases.some(row => row.status === 'failed'));
  const missing = suites.length === 0;
  return exitCode === 0 && !failed && !missing ? 'passed' : 'failed';
}

function detailFrom(suites) {
  const tests = suites.reduce((sum, suite) => sum + suite.tests, 0);
  const failed = suites.reduce((sum, suite) => sum + suite.failures + suite.errors, 0);
  const skipped = suites.reduce((sum, suite) => sum + suite.skipped, 0);
  const failures = suites.flatMap(suite => suite.cases.filter(row => row.status === 'failed')
    .map(row => row.name + (row.message ? ': ' + row.message : '')));
  return [tests + ' tests', failed + ' failed', skipped + ' skipped', ...failures].join('; ');
}

const steps = [
  {
    id: 'scan-desktop-qr',
    title: '扫码与桌面配对状态机',
    coverage: '生成合成连接码，解码二维码，验证复制、替换、作废、过期和关闭。',
    type: 'node',
    script: 'integration/desktop-phone-qr-contract.mjs',
    outputArg: true
  },
  {
    id: 'phone-connection-form',
    title: '手机连接页配对与授权入口',
    coverage: '验证扫码/粘贴码提交、Enter 单次提交、忙碌抑制、失败保留和 SSH 前置条件。',
    type: 'node',
    script: 'plugin/standard/ui/phone-connection-contract.mjs',
    outputArg: true
  },
  {
    id: 'pairing-qr-payload',
    title: '二维码载荷状态机',
    coverage: '只接受 reduction:pair:v2 的云端或 Tailscale 载荷，并在本地解码电脑二维码。',
    type: 'gradle',
    module: 'android',
    classes: ['com.mindtravel.reduction.platform.android.ui.bridge.PairingQrPayloadTest']
  },
  {
    id: 'authorization',
    title: '配对授权与迟到回执',
    coverage: '授权加入、替换/拒绝、外来身份拒绝、停止或切换后丢弃迟到成功回执。',
    type: 'gradle',
    module: 'android',
    classes: [
      'com.mindtravel.reduction.platform.android.sync.PhoneAccountPairingTest',
      'com.mindtravel.reduction.platform.android.sync.PhoneTaskAuthorityTest'
    ]
  },
  {
    id: 'sync-exchange',
    title: '个人库交换',
    coverage: '目录、正文、原件、离线改名、冲突和丢失回执后的重复交换收敛。',
    type: 'gradle',
    module: 'data',
    classes: ['com.mindtravel.reduction.data.personal.SyncExchangeTest']
  },
  {
    id: 'large-originals',
    title: '分块原件传输与续传',
    coverage: '六个不同 15 MiB 原件在中断、损坏分块和并发编辑后仍逐字节一致。',
    type: 'gradle',
    module: 'data',
    classes: ['com.mindtravel.reduction.data.personal.LargeTransferTest']
  },
  {
    id: 'phone-library-transfer',
    title: '手机端下载与提交边界',
    coverage: '受限堆下分块下载、主机指纹变化拒绝提交、取消和重试不发布半成品。',
    type: 'gradle',
    module: 'android',
    classes: ['com.mindtravel.reduction.platform.android.sync.PhoneLibraryTransferTest']
  },
  {
    id: 'delete-lifecycle',
    title: '删除、回收站与重放',
    coverage: '删除只移除选中 ID，活动目录消失但本机回收站和原件仍可恢复；交换只传墓碑。',
    type: 'gradle',
    module: 'data',
    classes: ['com.mindtravel.reduction.data.personal.CardLifecycleTest']
  },
  {
    id: 'disconnect-reconnect',
    title: '断线、取消与重新连接',
    coverage: '关闭或断线会取消实际请求；迟到回执、账户变化和显式重连各自保持正确状态。',
    type: 'gradle',
    module: 'android',
    classes: [
      'com.mindtravel.reduction.platform.android.sync.AccountComputerGatewayLifecycleTest',
      'com.mindtravel.reduction.platform.android.sync.PhoneSyncQueueCancellationTest'
    ]
  }
];

const deviceOnly = [
  ['joint-sync.mjs', '真机 USB 反向链路', '需要物理 Android、ADB USB reverse 和已安装的插桩 APK。'],
  ['paired-media-sync.mjs', '完整模拟器旅程', '需要临时 API 35 AVD、模拟器、构建 APK 和 Android SDK；本入口用替身设备覆盖状态机与同步。'],
  ['card-delete-sync.mjs', '双端删除模拟器回归', '由 paired-media-sync 启动临时 AVD；无真机删除覆盖改由 delete-lifecycle 执行。'],
  ['large-library-transfer.mjs', '15 MiB 双端模拟器回归', '需要模拟器数据库与真实 Android WebView；分块与恢复覆盖改由 large-originals 和 phone-library-transfer 执行。'],
  ['joint-debug.mjs', 'Windows/USB 真机编排', '读取固定 Windows/ADB 配置，需要真实设备、Windows 宿主和构建产物。'],
  ['phone-dot.mjs', '模型授权断线模拟器检查', '由 paired-media-sync 调用，依赖 Android WebView 与 ADB。'],
  ['model-route.mjs', '模型路由模拟器检查', '由 paired-media-sync 调用，需要 Android 真机或模拟器。'],
  ['order-materials.mjs', '工单材料模拟器检查', '由 paired-media-sync 调用，需要 Android 真机或模拟器。'],
  ['astra-delegation.mjs', '委派模型模拟器检查', '由 paired-media-sync 调用，需要 Android 真机或模拟器。']
];

function moduleAvailable(name) {
  try {
    checksRequire.resolve(name);
    return true;
  } catch {
    return false;
  }
}

async function ensureDependencies() {
  const missing = ['puppeteer-core', 'jsqr'].filter(name => !moduleAvailable(name));
  if (!missing.length) return {ready: true, notes: []};
  const result = await execute('prepare', 'npm', ['install', '--offline', '--ignore-scripts',
    '--no-audit', '--no-fund'], {cwd: checks, log: 'npm-install.log'});
  const stillMissing = ['puppeteer-core', 'jsqr'].filter(name => !moduleAvailable(name));
  return {
    ready: stillMissing.length === 0,
    notes: [
      (result.code === 0 ? 'installed' : 'could not install') + ' browser dependencies offline: ' + missing.join(', '),
      ...(stillMissing.length ? ['missing after install: ' + stillMissing.join(', ')] : [])
    ],
    evidence: [relative(result.logPath)]
  };
}

async function ensureAssets() {
  const index = path.join(repo, 'build/generated/webAssets/index.html');
  if (existsSync(index)) return {ready: true, notes: ['generated web assets present'], evidence: []};
  const result = await execute('prepare', 'bash',
    bash('. dev/build/env.sh >/dev/null 2>&1; exec "${GRADLE:-./gradlew}" "$@"'),
    {env: baseEnv, log: 'assemble-web-assets.log'});
  return {
    ready: existsSync(index),
    notes: [result.code === 0 && existsSync(index) ? 'generated web assets produced' : 'generated web assets unavailable'],
    evidence: [relative(result.logPath)]
  };
}

async function prepare() {
  await fs.rm(output, {recursive: true, force: true});
  await fs.mkdir(path.join(output, 'evidence'), {recursive: true});
  const dependencies = await ensureDependencies();
  const assets = await ensureAssets();
  const notes = [...dependencies.notes, ...assets.notes];
  if (chrome) notes.push('browser: ' + chrome);
  else notes.push('browser executable not found; browser steps will be skipped');
  return {
    id: 'prepare',
    title: '隔离夹具准备',
    coverage: '临时输出目录、浏览器依赖和生成的 Web 资源；不创建模拟器或修改个人库。',
    status: 'passed',
    command: [],
    exitCode: 0,
    durationMs: 0,
    detail: notes.join('; '),
    evidence: [...(dependencies.evidence || []), ...(assets.evidence || [])],
    prerequisites: {browser: dependencies.ready && assets.ready && Boolean(chrome)}
  };
}

async function runNode(step, ready) {
  if (!ready) {
    return {...step, status: 'skipped', command: [], exitCode: null, durationMs: 0,
      detail: '需要 Chromium、puppeteer-core、jsqr 和生成的 Web 资源；请先运行 npm install --prefix dev/checks。',
      evidence: [], skipReason: 'headless browser prerequisites missing'};
  }
  const artifactDir = path.join(output, 'artifacts', step.id);
  await fs.mkdir(artifactDir, {recursive: true});
  const args = [path.join(checks, step.script), ...(step.outputArg ? [artifactDir] : [])];
  const result = await execute(step.id, process.execPath, args);
  return {...step, status: result.code === 0 ? 'passed' : 'failed', command: [process.execPath, ...args],
    exitCode: result.code, durationMs: result.durationMs,
    detail: result.code === 0 ? 'script completed' : 'script exited ' + result.code,
    evidence: [relative(result.logPath), relative(artifactDir)], artifacts: relative(artifactDir)};
}

async function runGradleStep(step) {
  const began = Date.now();
  const result = await gradle(step.module, step.classes, step.id);
  const directory = step.module === 'android'
    ? path.join(repo, 'platform/android/build/test-results/testDebugUnitTest')
    : path.join(repo, 'data/build/test-results/test');
  const suites = [];
  const evidence = [relative(result.logPath)];
  let stale = false;
  for (const name of step.classes) {
    const source = path.join(directory, 'TEST-' + name + '.xml');
    try {
      const metadata = await fs.stat(source);
      if (metadata.mtimeMs < began - 5000) {
        stale = true;
        evidence.push('stale ' + path.relative(repo, source));
        continue;
      }
      const xml = await fs.readFile(source, 'utf8');
      suites.push(parseSuite(xml));
      const destination = path.join(output, 'evidence', step.id, path.basename(source));
      await fs.copyFile(source, destination);
      evidence.push(relative(destination));
    } catch (error) {
      if (error.code !== 'ENOENT') throw error;
      evidence.push('missing ' + path.relative(repo, source));
    }
  }
  const missing = suites.length < step.classes.length;
  const parsedStatus = statusFrom(suites, result.code);
  const status = stale || missing ? 'failed' : parsedStatus;
  return {...step, status, command: ['gradle ' + step.module, ...step.classes],
    exitCode: result.code, durationMs: result.durationMs,
    detail: detailFrom(suites) + (missing ? '; report missing' : '') + (stale ? '; report stale' : ''),
    evidence};
}

function markdown(report) {
  const rows = report.steps.map((step, index) =>
    '| ' + (index + 1) + ' | ' + step.title + ' | ' + (step.status === 'passed' ? '通过' :
      step.status === 'skipped' ? '跳过' : '失败') + ' | ' +
    (step.evidence.length ? step.evidence.map(value => '`' + value + '`').join('<br>') : '—') + ' | ' +
    step.detail.replaceAll('|', '\\|') + ' |');
  return [
    '# 手机 ↔ 电脑连接验收',
    '',
    '- 状态: ' + (report.status === 'passed' ? '通过' : '失败'),
    '- 入口: `npm run test:pairing --prefix dev/checks`',
    '- 开始: ' + report.startedAt,
    '- 结束: ' + report.finishedAt,
    '- 用时: ' + (report.durationMs / 1000).toFixed(1) + ' 秒',
    '- 输出: `' + report.output + '`',
    '- 模式: 隔离目录和替身设备；不启动 Android 真机或模拟器',
    '',
    '## 步骤',
    '',
    '| # | 步骤 | 状态 | 证据 | 说明 |',
    '| :-- | :-- | :-- | :-- | :-- |',
    ...rows,
    '',
    '## 结果统计',
    '',
    '- 通过: ' + report.summary.passed,
    '- 跳过: ' + report.summary.skipped,
    '- 失败: ' + report.summary.failed,
    '',
    '失败时入口以非零状态退出。证据日志和 JUnit 报告保存在输出目录的 `evidence/` 下。',
    ''
  ].join('\n');
}

const report = {
  schema: 1,
  startedAt: startedAt.toISOString(),
  output,
  mode: 'headless-stand-in',
  environment: {platform: process.platform, node: process.version, androidEmulator: false, physicalDevice: false},
  steps: [],
  deviceOnly: deviceOnly.map(([script, title, reason]) => ({script, title, reason})),
  summary: {passed: 0, skipped: 0, failed: 0}
};

try {
  const preparation = await prepare();
  report.prerequisites = preparation.prerequisites;
  report.steps.push(preparation);
  for (const step of steps) {
    console.log((step.type === 'node' ? 'RUN  ' : 'TEST ') + step.id);
    const result = step.type === 'node'
      ? await runNode(step, preparation.prerequisites.browser)
      : await runGradleStep(step);
    report.steps.push(result);
    console.log('  ' + result.status.toUpperCase() + ' ' + result.id +
      (result.detail ? ': ' + result.detail : ''));
  }
  for (const [script, title, reason] of deviceOnly) {
    report.steps.push({
      id: script,
      title,
      coverage: '现有真机或模拟器脚本，已由上面的替身设备步骤覆盖对应状态机。',
      type: 'device',
      status: 'skipped',
      command: [],
      exitCode: null,
      durationMs: 0,
      detail: reason,
      evidence: [],
      skipReason: 'requires physical Android device or emulator'
    });
  }
} catch (error) {
  report.steps.push({
    id: 'runner', title: '验收入口', status: 'failed', coverage: '执行框架',
    command: [], exitCode: null, durationMs: 0, detail: error.message, evidence: []
  });
  console.error(error.stack);
}

report.finishedAt = new Date().toISOString();
report.durationMs = new Date(report.finishedAt) - startedAt;
report.summary.passed = report.steps.filter(step => step.status === 'passed' && step.id !== 'prepare').length;
report.summary.skipped = report.steps.filter(step => step.status === 'skipped').length;
report.summary.failed = report.steps.filter(step => step.status === 'failed').length;
report.status = report.summary.failed === 0 ? 'passed' : 'failed';
await fs.mkdir(output, {recursive: true});
await fs.writeFile(path.join(output, 'report.json'), JSON.stringify(report, null, 2) + '\n');
await fs.writeFile(path.join(output, 'summary.md'), markdown(report));

for (const step of report.steps.filter(step => step.id !== 'prepare')) {
  console.log(step.status.toUpperCase().padEnd(7) + ' ' + step.id +
    (step.evidence.length ? ' -> ' + step.evidence.join(', ') : '') +
    (step.skipReason ? ' (' + step.skipReason + ')' : ''));
}
console.log((report.status === 'passed' ? 'PASS' : 'FAIL') + ' pairing acceptance: ' +
  report.summary.passed + ' passed, ' + report.summary.skipped + ' skipped, ' +
  report.summary.failed + ' failed');
console.log('Summary: ' + path.join(output, 'summary.md'));
if (report.status !== 'passed') process.exitCode = 1;
