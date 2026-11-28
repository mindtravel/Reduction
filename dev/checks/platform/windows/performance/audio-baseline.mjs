// Run after :platform:windows:installDist. Use JAVA_HOME and REDUCTION_TEST_LIBRARY to choose a JDK and a distribution.
import {spawnSync} from 'node:child_process';
import {createHash} from 'node:crypto';
import {mkdtemp, readFile, rm} from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const source = fileURLToPath(new URL('audio-baseline.java', import.meta.url));
const library = path.resolve(process.env.REDUCTION_TEST_LIBRARY ||
  fileURLToPath(new URL('../../../../../platform/windows/build/install/reduction/lib', import.meta.url)));
const classes = await mkdtemp(path.join(os.tmpdir(), 'reduction-audio-baseline-'));
function run(tool, args) {
  const name = process.platform === 'win32' ? tool + '.exe' : tool;
  const binary = process.env.JAVA_HOME ? path.join(process.env.JAVA_HOME, 'bin', name) : name;
  const result = spawnSync(binary, args, {encoding:'utf8', windowsHide:true, timeout:180_000});
  if (result.error) throw result.error;
  if (result.status !== 0) throw Error(tool + ' failed: ' + (result.stderr || result.stdout));
  return result.stdout;
}
try {
  const sha256 = {};
  for (const name of ['desktop.jar', 'application.jar', 'media.jar']) {
    sha256[name] = createHash('sha256').update(await readFile(path.join(library, name))).digest('hex');
  }
  const jars = path.join(library, '*');
  run('javac', ['--release', '17', '-encoding', 'UTF-8', '-cp', jars, '-d', classes, source]);
  const result = JSON.parse(run('java', ['-Xms256m', '-Xmx512m', '-cp', classes + path.delimiter + jars, 'AudioBaseline']));
  result.platform = os.platform() + '/' + os.arch();
  result.osRelease = os.release();
  result.cpu = os.cpus()[0].model;
  result.logicalCpus = os.cpus().length;
  result.jarSha256 = sha256;
  console.log(JSON.stringify(result, null, 2));
} finally {
  await rm(classes, {recursive:true, force:true});
}
