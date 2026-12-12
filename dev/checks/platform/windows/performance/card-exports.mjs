import {repositoryRoot} from '../../../support/repository.cjs';
import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {createReadStream} from 'node:fs';
import {mkdir, mkdtemp, readFile, rm, writeFile} from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {parseArgs} from 'node:util';

const root = repositoryRoot(import.meta.url);
const {values} = parseArgs({options: {
  output: {type: 'string'},
  warm: {type: 'string', default: '12'},
}});
const warm = Number(values.warm);
assert.ok(Number.isSafeInteger(warm) && warm > 0, '--warm must be a positive integer');
const library = path.resolve(process.env.REDUCTION_TEST_LIBRARY || path.join(root, 'platform/windows/build/install/reduction/lib'));
const work = await mkdtemp(path.join(os.tmpdir(), 'reduction-perf-card-exports-'));
const startedAt = new Date().toISOString();

function javaTool(name) {
  const executable = name + (process.platform === 'win32' ? '.exe' : '');
  return process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', executable) : executable;
}

function run(name, args, env) {
  const result = spawnSync(javaTool(name), args, {cwd: root, env, stdio: ['ignore', 2, 2], windowsHide: true, timeout: 600_000});
  if (result.error) throw result.error;
  assert.equal(result.status, 0, name + ' failed');
}

async function sha256(file) {
  const hash = createHash('sha256');
  for await (const chunk of createReadStream(file)) hash.update(chunk);
  return hash.digest('hex');
}

try {
  const desktopJarSha256 = await sha256(path.join(library, 'desktop.jar'));
  const cardJarSha256 = await sha256(path.join(library, 'card.jar'));
  const classes = path.join(work, 'classes');
  const scratch = path.join(work, 'files');
  const report = path.join(work, 'exports.json');
  for (const dir of [classes, scratch, 'config', 'data', 'tools'].map(name => path.resolve(work, name))) {
    await mkdir(dir);
  }
  const jars = path.join(library, '*');
  const env = {...process.env, REDUCTION_ROOT: root, REDUCTION_CONFIG_DIR: path.join(work, 'config'),
    REDUCTION_DATA_DIR: path.join(work, 'data'), REDUCTION_TOOLS_DIR: path.join(work, 'tools')};
  run('javac', ['-encoding', 'UTF-8', '-cp', jars, '-d', classes,
    path.join(root, 'dev/checks/platform/windows/CardPackageCheck.java')], env);
  run('java', ['-Djava.awt.headless=true', '-Dfile.encoding=UTF-8', '-Djava.io.tmpdir=' + scratch,
    '-Duser.home=' + work, '-cp', [classes, jars].join(path.delimiter), 'CardPackageCheck',
    '--profile', report, String(warm)], env);
  const result = JSON.parse(await readFile(report, 'utf8'));
  for (const item of result.formats) {
    assert.equal(item.warm.length, warm, item.format);
    const sorted = item.warm.map(sample => sample.elapsedMs).sort((a, b) => a - b);
    const at = p => +sorted[Math.ceil(sorted.length * p) - 1].toFixed(2);
    item.warmSummary = {n: sorted.length, p50: at(.5), p90: at(.9), p95: at(.95), max: at(1)};
  }
  Object.assign(result, {startedAt, finishedAt: new Date().toISOString(), desktopJarSha256, cardJarSha256,
    cpu: os.cpus()[0]?.model, logicalCpus: os.availableParallelism(), node: process.version,
    firstSemantics: 'First call per format after the JVM and a public CARD preview have already run.'});
  const json = JSON.stringify(result, null, 2) + '\n';
  if (values.output) await writeFile(path.resolve(values.output), json);
  else process.stdout.write(json);
} finally {
  await rm(work, {recursive: true, force: true});
}
