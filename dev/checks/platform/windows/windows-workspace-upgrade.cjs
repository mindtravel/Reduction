const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const {createHash} = require('node:crypto');
const {execFile, spawn} = require('node:child_process');
const {once} = require('node:events');
const {promisify} = require('node:util');
const run = promisify(execFile);

// workspace-dag.cjs --windows-upgrade takes two unpacked Windows packages. Its existing
// two-node model fixture holds the second node open across the real installer switch.
module.exports = async function verifyUpgrade({temp, port, host, post, wait, roots, handoff, events, releaseWork}) {
  assert.equal(process.platform, 'win32');
  const previous = fs.realpathSync(process.env.REDUCTION_TEST_PREVIOUS_PACKAGE);
  const next = fs.realpathSync(process.env.REDUCTION_TEST_NEXT_PACKAGE);
  const installDir = path.join(temp, 'install');
  const dataHome = path.join(temp, 'state');
  const dataDir = path.join(temp, 'data');
  const configDir = path.join(temp, 'config');
  const launcher = path.join(installDir, 'start-windows.ps1');
  const workingCopy = path.join(temp, 'unmerged');
  fs.mkdirSync(dataHome, {recursive:true});
  const options = {cwd:temp, windowsHide:true};
  const powershell = process.env.REDUCTION_TEST_POWERSHELL || 'powershell.exe';
  async function ps(script, args) {
    // The detached backend can retain inherited pipes beyond the installer's exit.
    const log = path.join(temp,'package-launch.log');
    const fd = fs.openSync(log,'w');
    try {
      const child = spawn(powershell, ['-NoProfile','-NonInteractive','-File',script,...args],
        {...options, stdio:['ignore',fd,fd]});
      const [code] = await once(child,'exit');
      const stdout = fs.readFileSync(log,'utf8');
      assert.equal(code,0,stdout);
      return stdout;
    } finally { fs.closeSync(fd); }
  }
  const git = async (cwd, args) => (await run('git', [
    '--no-optional-locks', '-c', 'commit.gpgSign=false', '-c', 'user.name=Fixture',
    '-c', 'user.email=fixture@localhost', '-c', 'core.hooksPath='+path.join(temp,'no-hooks'),
    '-C', cwd, ...args
  ], options)).stdout.trim();
  const digest = file => createHash('sha256').update(fs.readFileSync(file)).digest('hex');
  const release = folder => JSON.parse(fs.readFileSync(path.join(folder, 'bundle', 'release-manifest.json'), 'utf8'));
  const versions = [release(previous), release(next)];
  assert.notEqual(versions[0].releaseId, versions[1].releaseId);

  async function activate(folder, expected) {
    const result = await ps(path.join(folder, 'install-package.ps1'), [
      '-InstallDir', installDir, '-DataHome', dataHome, '-ConfigDir', configDir,
      '-DataDir', dataDir, '-BackendPort', String(port), '-BackendOnly', '-DesktopShortcut', 'Disabled', '-Startup', 'Disabled', '-GlobalKeys', 'Disabled'
    ]);
    const launched = result.match(/Windows backend PID (\d+) ready on (\d+)/);
    assert(launched, result);
    assert.equal(Number(launched[2]), port);
    const identity = await (await fetch(host+'/runtime-identity.json')).json();
    assert.equal(identity.releaseId, expected.releaseId);
    assert.equal(identity.desktopJarSha256, expected.files['lib/desktop.jar']);
    assert.equal(identity.sourceVersion, expected.sourceVersion);
    const config = JSON.parse(fs.readFileSync(path.join(installDir,'installation.json'),'utf8').replace(/^\uFEFF/,''));
    for (const [key, wanted] of Object.entries({DataHome:dataHome, ConfigDir:configDir, DataDir:dataDir})) {
      assert.equal(fs.realpathSync(config[key]), fs.realpathSync(wanted));
    }
    return {pid:Number(launched[1]), ...identity};
  }
  async function candidateState() {
    return {
      main:await git(roots.alpha, ['rev-parse','HEAD']),
      branch:await git(workingCopy, ['rev-parse','HEAD']),
      base:await git(workingCopy, ['merge-base','HEAD','main']),
      status:await git(workingCopy, ['status','--porcelain']),
      draft:digest(path.join(workingCopy, 'candidate.md'))
    };
  }
  const report = {};
  try {
    await git(roots.alpha,['init','-b','main']);
    await git(roots.alpha,['add','sample.md']);
    await git(roots.alpha,['commit','-m','base sample']);
    await git(roots.alpha,['worktree','add','-b','candidate',workingCopy]);
    fs.writeFileSync(path.join(workingCopy,'candidate.md'),'candidate file\n');
    await git(workingCopy,['add','candidate.md']);
    await git(workingCopy,['commit','-m','unmerged sample']);
    fs.appendFileSync(path.join(workingCopy,'candidate.md'),'unsaved to Git\n');
    const before = await candidateState();
    assert.equal(before.main,before.base);
    assert.notEqual(before.branch,before.main);
    assert(before.status.includes('candidate.md'));
    report.previous = await activate(previous,versions[0]);
    const request = handoff('alpha');
    const {id} = await post('/assistant/submit',request);
    const target = {project:'alpha',id};
    await wait(()=>events.includes('alpha:second'));
    const active = await post('/chief/detail',target);
    assert.equal(active.status,'running');
    assert.deepEqual(active.nodes.map(n=>n.status),['done','running']);
    const work = path.join(dataDir,'workspace-chiefs','work');
    const folders = fs.readdirSync(work).map(scope=>path.join(work,scope,id)).filter(folder=>fs.existsSync(folder));
    assert.equal(folders.length,1);
    const output = path.join(folders[0],active.nodes[0].artifact);
    assert.equal(fs.readFileSync(output,'utf8'),'alpha-a');
    const receipt = digest(output);
    report.current = await activate(next,versions[1]);
    assert.notEqual(report.previous.pid,report.current.pid);
    const restored = await post('/chief/detail',target);
    assert.equal(restored.status,'paused');
    assert.equal(restored.nodes[0].status,'done');
    assert.equal(digest(output),receipt);
    assert.deepEqual(await candidateState(),before);
    releaseWork();
    await post('/assistant/resume',target);
    await wait(async()=>(await post('/chief/detail',target)).status==='done');
    const done = await post('/chief/detail',target);
    assert.deepEqual(done.nodes.map(n=>n.attempts),[1,2]);
    assert.equal(done.nodes[1].status,'done');
    assert.equal(done.deliveryProgress.missing.length,0);
    assert(done.deliveryProgress.fulfilled.length>0);
    assert.equal(events.filter(e=>e==='alpha:first').length,1);
    assert.equal(events.filter(e=>e==='alpha:second').length,2);
    assert.equal(digest(output),receipt);
    assert.deepEqual(await post('/assistant/submit',request),{id});
    assert.equal((await post('/chief/list',{project:'alpha'})).filter(t=>t.id===id).length,1);
    assert.deepEqual(await candidateState(),before);
    Object.assign(report,{synthetic:true, id, originalNodeSha256:receipt,
      attempts:done.nodes.map(n=>n.attempts), states:[active.status,restored.status,done.status],
      delivered:done.deliveryProgress.fulfilled.length, missing:done.deliveryProgress.missing.length, worktree:before});
    if(process.env.REDUCTION_TEST_EVIDENCE) fs.writeFileSync(process.env.REDUCTION_TEST_EVIDENCE,JSON.stringify(report,null,2)+'\n');
    console.log('PASS Windows package switch preserved the completed node, resumed the interrupted node once, and retained the unmerged branch and working changes');
  } finally {
    if(fs.existsSync(launcher)) await ps(launcher,['-InstallDir',installDir,'-Stop']);
  }
};
