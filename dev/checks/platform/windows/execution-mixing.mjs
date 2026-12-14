import fs from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {repositoryRoot} from '../../support/repository.cjs';

// Each host may use only its own execution environment. These words name components or
// paths that belong to the other platform, so a hit is a real cross-environment call.
const windowsForbidden = ['wsl', 'wsl.exe', 'systemd', 'bwrap', 'bubblewrap', '/usr/bin', '/bin/bash', 'wslpath'];
const wslForbidden = ['powershell', 'cmd.exe', 'System32', 'ReductionWorkspace.exe'];
const ignoredDirectories = new Set(['build', '.git', 'node_modules', '.gradle']);
const longestFirst = terms => [...terms].sort((left, right) => right.length - left.length);

function files(directory, accept) {
  if (!fs.existsSync(directory)) return [];
  return fs.readdirSync(directory, {withFileTypes: true}).flatMap(entry => {
    const full = path.join(directory, entry.name);
    if (entry.isDirectory()) {
      return ignoredDirectories.has(entry.name) ? [] : files(full, accept);
    }
    return entry.isFile() && accept(entry.name) ? [full] : [];
  });
}

function portable(root, file) {
  return path.relative(root, file).split(path.sep).join('/');
}

function scan(root, directory, accept, forbidden) {
  const terms = longestFirst(forbidden).map(term => ({word: term, lower: term.toLowerCase()}));
  const problems = [];
  for (const file of files(path.join(root, directory), accept)) {
    const lines = fs.readFileSync(file, 'utf8').split(/\r?\n/);
    lines.forEach((line, index) => {
      const lower = line.toLowerCase();
      const match = terms.find(term => lower.includes(term.lower));
      if (match) problems.push({file: portable(root, file), line: index + 1, word: match.word});
    });
  }
  return problems;
}

function dependencyProblems(root) {
  const problems = [];
  for (const [file, forbiddenProject] of [
    ['platform/windows/build.gradle.kts', ':platform:wsl'],
    ['platform/windows/build.gradle', ':platform:wsl'],
    ['platform/wsl/build.gradle.kts', ':platform:windows'],
    ['platform/wsl/build.gradle', ':platform:windows'],
  ]) {
    const full = path.join(root, file);
    if (!fs.existsSync(full)) continue;
    const matcher = new RegExp('project\\s*\\(\\s*["\']' + forbiddenProject.replace(/[.*+?^${}()|[\]\\]/g, '\\$&') + '["\']\\s*\\)');
    fs.readFileSync(full, 'utf8').split(/\r?\n/).forEach((line, index) => {
      if (matcher.test(line)) problems.push({file, line: index + 1, word: forbiddenProject});
    });
  }
  return problems;
}

/** Every place where one platform's source reaches into the other's execution environment. */
export function executionMixingProblems(root) {
  return [
    ...scan(root, 'platform/windows/src', name => name.endsWith('.kt'), windowsForbidden),
    ...scan(root, 'platform/windows/native', () => true, windowsForbidden),
    ...scan(root, 'platform/wsl/src', name => name.endsWith('.kt'), wslForbidden),
    ...dependencyProblems(root),
  ];
}

if (process.argv[1] && pathToFileURL(path.resolve(process.argv[1])).href === import.meta.url) {
  const root = repositoryRoot(import.meta.url);
  const problems = executionMixingProblems(root);
  if (problems.length) {
    for (const problem of problems) {
      console.error(`FAIL execution-mixing: ${problem.file}:${problem.line}: ${problem.word}`);
    }
    process.exitCode = 1;
  } else {
    console.log('PASS execution-mixing: Windows and WSL sources use only their own execution environment.');
  }
}
