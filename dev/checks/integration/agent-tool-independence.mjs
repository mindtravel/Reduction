import fs from 'node:fs';
import path from 'node:path';
import {authoredJvmFiles, isTestSourcePath, kotlinCode} from './module-inventory.mjs';

const portable = name => name.split(path.sep).join('/');

export function implementationSide(project) {
  if (project.startsWith(':plugin:harness:')) return 'agent';
  if (project.startsWith(':plugin:tool:') || project === ':plugin:standard:cards:tools') return 'tool';
  return null;
}

export function forbiddenImplementation(from, to) {
  if (from === to) return false;
  if (from === ':runtime:tool' && to === ':runtime:chat') return true;
  // plugin/tool/support is the library the tool plugins share; it is not itself a plugin.
  if (from.startsWith(':plugin:tool:') && to === ':plugin:tool:support') return false;
  const a = implementationSide(from), b = implementationSide(to);
  // CARD's provider consumes its owning library, document format and privacy policy.
  if (from === ':plugin:standard:cards:tools' &&
      [':plugin:standard:cards', ':plugin:standard:cards:format', ':plugin:standard:cards:privacy'].includes(to)) return false;
  if (a === 'tool' || from.startsWith(':plugin:harness:')) {
    if (to.startsWith(':app:') || to.startsWith(':plugin:standard:')) return true;
  }
  return Boolean(a && b && (a !== b || a === 'tool'));
}

// Each edge comes from the selected dependencies of ONE production configuration.
// In particular, a composition root having both plugins as children adds no path between them.
export function dependencyViolations(graph) {
  const violations = [];
  for (const {owner, configuration, edges} of graph) {
    if (!implementationSide(owner) && owner !== ':runtime:tool') continue;
    const adjacency = new Map();
    for (const [from, to] of edges) {
      if (!adjacency.has(from)) adjacency.set(from, new Set());
      adjacency.get(from).add(to);
    }
    const parents = new Map([[owner, null]]);
    const queue = [owner];
    for (let i = 0; i < queue.length; i++) {
      const from = queue[i];
      for (const to of adjacency.get(from) ?? []) {
        if (parents.has(to)) continue;
        parents.set(to, from);
        queue.push(to);
        if (forbiddenImplementation(owner, to)) {
          const chain = [to];
          for (let p = from; p !== null; p = parents.get(p)) chain.push(p);
          violations.push({configuration, path: chain.reverse()});
        }
      }
    }
  }
  return violations;
}

export function readProductionSources(repository) {
  const owners = new Map();
  function ownerOf(directory) {
    if (directory === repository) throw Error('Production source has no module owner below ' + repository);
    if (!owners.has(directory)) {
      const module = ['build.gradle.kts', 'build.gradle'].some(name => fs.existsSync(path.join(directory, name)));
      owners.set(directory, module ? ':' + portable(path.relative(repository, directory)).replaceAll('/', ':')
        : ownerOf(path.dirname(directory)));
    }
    return owners.get(directory);
  }
  return authoredJvmFiles(repository).filter(file => !isTestSourcePath(portable(path.relative(repository, file))))
    .map(file => ({owner: ownerOf(path.dirname(file)), file: portable(path.relative(repository, file)),
      code: kotlinCode(fs.readFileSync(file, 'utf8'))}));
}

export function sourceViolations(rows) {
  const packages = new Map();
  for (const {owner, code} of rows) {
    const pkg = /^\s*package\s+([\w.]+)/m.exec(code)?.[1];
    if (pkg) {
      if (packages.has(pkg) && packages.get(pkg) !== owner) throw Error('Conflicting package owners for ' + pkg);
      packages.set(pkg, owner);
    }
  }
  const problems = [];
  for (const {owner, file, code} of rows) {
    // Agent-facing adapters also live in the composition project. The factories outside
    // this subtree are the legitimate construction sites for installed tools.
    const hostAdapter = file.startsWith('app/desktop-host/src/superagent/') ||
      file.startsWith('app/desktop-superagent-host/src/superagent/');
    const contract = owner === ':runtime:tool' || owner === ':runtime:platform' || owner === ':runtime:workspace';
    if (!implementationSide(owner) && !hostAdapter && !contract) continue;
    for (const [index, line] of code.split('\n').entries()) {
      if (/^\s*package\b/.test(line)) continue;
      for (const token of line.matchAll(/\b[A-Za-z_]\w*(?:[ \t]*\.[ \t]*(?:[A-Za-z_]\w*|\*))+/g)) {
        const symbol = token[0].replace(/\s/g, '');
        let pkg = symbol;
        while (pkg.includes('.') && !packages.has(pkg)) pkg = pkg.slice(0, pkg.lastIndexOf('.'));
        const target = packages.get(pkg);
        if (target && (forbiddenImplementation(owner, target) || hostAdapter && implementationSide(target) === 'tool' ||
            contract && implementationSide(target))) {
          problems.push({file, line: index + 1, from: owner, to: target, symbol});
        }
      }
    }
  }
  return problems;
}
