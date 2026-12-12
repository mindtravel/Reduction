import assert from 'node:assert/strict';
import {spawnSync} from 'node:child_process';
import {mkdtempSync, rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {fileURLToPath} from 'node:url';

const localPath = relative => fileURLToPath(new URL(relative, import.meta.url));

test('the native pinned result window offers a named, clickable stop control', {
  skip: process.platform !== 'win32' && 'requires an interactive Windows desktop',
}, () => {
  const dir = mkdtempSync(join(tmpdir(), 'reduction-overlay-contract-'));
  const framework = join(process.env.WINDIR, 'Microsoft.NET', 'Framework64', 'v4.0.30319');
  const references = ['WPF/PresentationCore.dll', 'WPF/PresentationFramework.dll', 'WPF/WindowsBase.dll',
    'WPF/UIAutomationTypes.dll', 'WPF/UIAutomationProvider.dll', 'System.Xaml.dll', 'System.Web.Extensions.dll',
    'System.Windows.Forms.dll', 'System.Drawing.dll'];
  const probe = join(dir, 'GazeOverlayControlCheck.exe');
  const options = {cwd: dir, timeout: 25_000, windowsHide: true, encoding: 'utf8'};
  try {
    const build = spawnSync(join(framework, 'csc.exe'), [
      '/nologo', '/codepage:65001', '/utf8output', '/target:exe', '/platform:x64', '/out:' + probe,
      ...references.map(path => '/r:' + join(framework, path)),
      localPath('../../../../platform/windows/native/pet-gaze.cs'), localPath('./GazeOverlayControlCheck.cs'),
      localPath('./NativeTestDesktop.cs'),
    ], options);
    if (build.error) throw build.error;
    assert.equal(build.status, 0, 'Probe compilation failed: ' + build.stdout + build.stderr);
    const run = spawnSync(probe, [], options);
    if (run.error) throw run.error;
    assert.equal(run.status, 0, run.stderr || 'The native probe did not complete.');
  } finally {
    rmSync(dir, {recursive: true, force: true});
  }
});
