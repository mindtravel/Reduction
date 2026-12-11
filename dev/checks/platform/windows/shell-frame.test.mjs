import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import path from 'node:path';
import test from 'node:test';
import {repositoryRoot} from '../../support/repository.cjs';

const root = repositoryRoot(import.meta.url);
const dispatcher = path.join(root, 'platform/windows/native/workspace_command.py');

// The exact frame WorkspaceBash writes when it starts the Shell.
const shellFrame = {
  command: 'printf ready > /workspace/started; /bin/sleep 1; printf result',
  input: 'C:/Reduction/state/work/.shell-input-1',
  work: 'C:/Reduction/state/work',
  nativeWork: true,
  privateTools: 'C:/Reduction/state',
  environment: {PATH: '/usr/bin:/bin'},
  outputMarker: '3b1f4d0a-6f3e-4c9a-9d59-6d3f7a1b8c22',
  exitToken: '2c7a91e4-1b1d-4f0e-8a1f-2e5f8c4a9d10',
  managedJob: true,
  private: ['C:/Reduction/state'],
  timeoutSeconds: 30,
  workspaceWritable: true,
  excluded: [{path: 'private', directory: true}],
  workspace: 'C:/Users/example/Cards',
  mounts: [{
    path: '/workspace-also/Extra',
    source: 'C:/Users/example/Extra',
    writable: false,
    excluded: [{path: 'hidden.txt', directory: false}],
  }],
};

function parse(frame) {
  const script = [
    'import importlib.util,json,sys',
    'spec=importlib.util.spec_from_file_location("workspace_command", sys.argv[1])',
    'module=importlib.util.module_from_spec(spec)',
    'spec.loader.exec_module(module)',
    'print(module.frame(json.loads(sys.argv[2])))',
  ].join('\n');
  return execFileSync('python3', ['-I', '-B', '-c', script, dispatcher, JSON.stringify(frame)],
    // The dispatcher reads SystemRoot at import; the test supplies it rather than the product defaulting it.
    {encoding: 'utf8', stdio: ['ignore', 'pipe', 'pipe'], env: {...process.env, SystemRoot: 'C:/Windows'}}).trim();
}

test('the Windows supervisor accepts the shell frame WorkspaceBash writes', () => {
  assert.equal(parse(shellFrame), 'shell');
});

test('the Windows supervisor still reads the argv command frame', () => {
  assert.equal(parse({argv: ['/bin/sh', '-ec', 'echo ready'], cwd: 'C:/Reduction/work', environment: {},
    mounts: [{path: 'C:/Reduction/work', writable: true}], excluded: [], timeoutMs: 5000}), 'command');
});

test('a frame that is neither command nor shell is refused', () => {
  assert.throws(() => parse({cwd: 'C:/Reduction/work'}), /Unsupported Windows workspace executable/);
});
