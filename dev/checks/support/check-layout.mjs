import fs from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {repositoryRoot} from './repository.cjs';

const exceptions = new Set(['integration', 'support']);
const metadata = new Set(['README.md', 'README.en.md', 'package.json', 'package-lock.json', '.gitignore']);
const ownerMetadata = new Set(['README.md', 'README.en.md']);
const generated = new Set(['node_modules', 'build', 'coverage', 'reports', 'test-reports', 'test-results',
  'playwright-report', 'screenshots', 'artifacts', 'output', 'outputs', '__pycache__', '.cache', '.pytest_cache']);
// A module named build is a real owner (dev/build). Do not hide its removal as output.
const moduleCaches = new Set(['node_modules', '__pycache__', '.cache', '.pytest_cache']);

function directoryExists(directory) {
  try { return fs.statSync(directory).isDirectory(); }
  catch (error) {
    if (error.code === 'ENOENT' || error.code === 'ENOTDIR') return false;
    throw error;
  }
}

/** Mirrored tests follow the complete path of their owning Gradle or Node package. */
function checkMirroredTests(root, report, relative = '') {
  const directory = path.join(root, 'tests', relative);
  if (!directoryExists(directory)) return;
  for (const entry of fs.readdirSync(directory, {withFileTypes: true}).sort((a, b) => a.name.localeCompare(b.name))) {
    const owner = relative ? `${relative}/${entry.name}` : entry.name;
    const testPath = `tests/${owner}`;
    if (entry.isFile() && ownerMetadata.has(entry.name)) continue;
    if (entry.isDirectory() && !relative && exceptions.has(entry.name)) continue;
    if (entry.isDirectory() && generated.has(entry.name)) {
      report.ignored.push(testPath);
      continue;
    }
    const production = path.join(root, owner);
    if (!entry.isDirectory() || !directoryExists(production)) {
      const residue = entry.isDirectory() && generatedResidue(path.join(root, testPath), testPath);
      if (residue) report.ignored.push(...residue);
      else report.errors.push(`${testPath}: no matching Gradle module or module directory ${owner}`);
      continue;
    }
    if (['build.gradle.kts', 'build.gradle', 'package.json']
      .some(name => fs.statSync(path.join(production, name), {throwIfNoEntry: false})?.isFile())) {
      if (!report.owners.includes(owner)) report.owners.push(owner);
    } else {
      checkMirroredTests(root, report, owner);
    }
  }
}

// A move may leave dependency/output caches at the old path. Walk every other
// directory and reject any file outside those explicit generated subtrees.
// Empty unknown owners are still invalid: at least one cache must be present.
function generatedResidue(directory, relative) {
  const ignored = [];
  function visit(current, name) {
    for (const entry of fs.readdirSync(current, {withFileTypes: true})) {
      const child = `${name}/${entry.name}`;
      if (!entry.isDirectory()) return false;
      if (generated.has(entry.name)) ignored.push(child);
      else if (!visit(path.join(current, entry.name), child)) return false;
    }
    return true;
  }
  return visit(directory, relative) && ignored.length ? ignored : null;
}

/** Check owner roots/modules against this source tree; no per-file ownership registry. */
export function checkLayout(start = import.meta.url) {
  const root = repositoryRoot(start);
  const checks = path.join(root, 'dev', 'checks');
  const report = {repository: root, owners: [], ignored: [], errors: []};
  if (!directoryExists(checks)) {
    report.errors.push('dev/checks is missing');
    return {...report, ok: false};
  }
  for (const entry of fs.readdirSync(checks, {withFileTypes: true}).sort((a, b) => a.name.localeCompare(b.name))) {
    const relative = `dev/checks/${entry.name}`;
    if (!entry.isDirectory()) {
      if (!entry.isFile() || !metadata.has(entry.name))
        report.errors.push(`${relative}: root files must be metadata; put checks under their owner, integration or support`);
      continue;
    }
    if (generated.has(entry.name) || entry.name.startsWith('.rd-')) {
      report.ignored.push(relative);
      continue;
    }
    if (entry.name === 'docs') {
      if (!directoryExists(path.join(root, 'docs'))) report.errors.push(`${relative}: no matching docs directory`);
      else report.owners.push('docs');
      continue;
    }
    if (exceptions.has(entry.name)) continue;
    const owner = path.join(root, entry.name);
    if (entry.name.startsWith('.') || !directoryExists(owner)) {
      const residue = generatedResidue(path.join(checks, entry.name), relative);
      if (residue) report.ignored.push(...residue);
      else report.errors.push(`${relative}: no matching repository owner directory ${entry.name}`);
      continue;
    }
    for (const module of fs.readdirSync(path.join(checks, entry.name), {withFileTypes: true})
      .sort((a, b) => a.name.localeCompare(b.name))) {
      const ownerPath = `${entry.name}/${module.name}`;
      const modulePath = `${relative}/${module.name}`;
      if (!module.isDirectory()) {
        if (!module.isFile() || !ownerMetadata.has(module.name))
          report.errors.push(`${modulePath}: place the check inside a module matching ${entry.name}/<module>`);
        continue;
      }
      if (!module.name.startsWith('.') && directoryExists(path.join(owner, module.name))) {
        report.owners.push(ownerPath);
      } else if (moduleCaches.has(module.name)) {
        report.ignored.push(modulePath);
      } else {
        const residue = generatedResidue(path.join(checks, entry.name, module.name), modulePath);
        if (residue) report.ignored.push(...residue);
        else report.errors.push(`${modulePath}: no matching repository module ${ownerPath}; move its checks with the production module`);
      }
    }
  }
  checkMirroredTests(root, report);
  return {...report, ok: report.errors.length === 0};
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  try {
    const report = checkLayout();
    for (const ignored of report.ignored) console.log(`IGNORED generated: ${ignored}`);
    if (report.ok) console.log(`PASS test layout: ${report.owners.length} owner modules; integration/support remain shared entry points`);
    else {
      for (const message of report.errors) console.error(message);
      process.exitCode = 1;
    }
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
