import fs from 'node:fs';
import path from 'node:path';

// The filesystem inventory is independent of the compiler report, so a missing project
// or an accidentally excluded source cannot vanish from both sides of the comparison.
const settings = fs.readFileSync(new URL('../../../settings.gradle.kts', import.meta.url), 'utf8');
const declaredRoots = /listOf\(([^)]*)\)\.forEach \{ registerModules/.exec(settings)?.[1];
// settings.gradle.kts is the one truth for which directories are Gradle production roots.
export const moduleRoots = declaredRoots
  ? [...declaredRoots.matchAll(/"([^"]+)"/g)].map(row => row[1])
  : ['app', 'platform', 'runtime', 'data', 'logging', 'plugin'];
const moduleTrees = [...moduleRoots, 'tests', 'dev/checks/integration'];
const outputDirectories = new Set(['.git', '.gradle', '.kotlin', 'node_modules', 'dist', '__pycache__']);

export function authoredJvmFiles(repository) {
  const files = [];
  function visit(directory) {
    if (!fs.existsSync(directory)) return;
    const project = ['build.gradle', 'build.gradle.kts'].some(name => fs.existsSync(path.join(directory, name)));
    for (const entry of fs.readdirSync(directory, {withFileTypes: true})) {
      const child = path.join(directory, entry.name);
      if (entry.isSymbolicLink()) throw Error('BM09: symbolic link in module sources ' + path.relative(repository, child));
      if (entry.isDirectory()) {
        if (!outputDirectories.has(entry.name) && !(entry.name === 'build' &&
            (project || !directory.split(path.sep).some(part => ['src', 'platform-src'].includes(part))))) visit(child);
      } else if (entry.isFile() && /\.(kt|java)$/.test(entry.name)) files.push(child);
    }
  }
  for (const tree of moduleTrees) visit(path.join(repository, tree));
  return files;
}

const portable = value => value.replaceAll('\\', '/');
const within = (file, directory) => file === directory || file.startsWith(directory + '/');
export function isTestSourcePath(relative) {
  return relative.startsWith('dev/checks/integration/') || relative.split('/').some(part =>
    /^(?:tests?|testFixtures|androidTest|instrumentation|(?:common|jvm|androidUnit)Test)$/i.test(part));
}
export function sourceOwnershipProblems(report) {
  const root = portable(fs.realpathSync(report.repository));
  const production = new Map();
  const tests = new Map();
  const issues = [];
  function record(owners, rows) {
    for (const owner of rows) for (const file of owner.sourceFiles) {
      const key = portable(file);
      if (owners.has(key) && owners.get(key) !== owner.id)
        issues.push({file:key, reason:'multiple compiler owners', owners:[owners.get(key), owner.id]});
      owners.set(key, owner.id);
    }
  }
  record(production, report.sourceOwners);
  // Check modules may own main sources (for example the delivery-benchmarks runner). These
  // are real compiler inputs, but they are not production modules of the product.
  record(production, report.checkSourceOwners ?? []);
  record(tests, report.testOwners ?? []);
  const modules = [...report.sourceOwners, ...(report.checkSourceOwners ?? []), ...(report.testOwners ?? [])].map(owner =>
    ({id:owner.id, directory:portable(owner.directory)})).sort((a,b) => b.directory.length - a.directory.length);
  for (const file of authoredJvmFiles(root)) {
    const key = portable(file), relative = portable(path.relative(root, file));
    const mirrored = relative.startsWith('tests/');
    // Report membership is authoritative: a check module's main source set is production
    // even when its path lives under dev/checks/integration.
    const productionOwned = production.has(key);
    const testOwned = tests.has(key);
    const test = testOwned && !productionOwned ? true : productionOwned ? false : isTestSourcePath(relative);
    const owner = (test ? tests : production).get(key);
    const candidate = mirrored ? root + '/' + relative.slice('tests/'.length) : key;
    const expected = modules.find(module => within(candidate, module.directory));
    if (!owner) issues.push({file:relative, reason:test ? 'test source has no compiler owner' : 'production source has no compiler owner'});
    else if (!expected || owner !== expected.id) issues.push({file:relative, reason:'wrong compiler owner', owner, expected:expected?.id});
    if (tests.has(key) && production.has(key)) issues.push({file:relative, reason:'source compiled as both production and test'});
  }
  return issues;
}


// A small lexical pass, not a Kotlin compiler. Keep executable interpolation
// expressions, but remove comment/string contents (including nested comments).
export function kotlinCode(source, keepStrings = false) {
  const out = source.split('');
  const blank = (start, end) => { for (let n = start; n < end; n++) if (out[n] !== '\n' && out[n] !== '\r') out[n] = ' '; };
  function code(start, interpolation = false) {
    let i = start, depth = 0;
    while (i < source.length) {
      if (source.startsWith('//', i)) {
        const end = source.indexOf('\n', i); const next = end < 0 ? source.length : end;
        blank(i, next); i = next; continue;
      }
      if (source.startsWith('/*', i)) {
        const begin = i; i += 2; let nesting = 1;
        while (i < source.length && nesting) {
          if (source.startsWith('/*', i)) { nesting++; i += 2; }
          else if (source.startsWith('*/', i)) { nesting--; i += 2; }
          else i++;
        }
        blank(begin, i); continue;
      }
      if (source[i] === '"' || source[i] === "'") {
        const begin = i, quote = source.startsWith('"""', i) ? '"""' : source[i];
        i += quote.length;
        if (!keepStrings) blank(begin, i);
        while (i < source.length) {
          if (source.startsWith(quote, i)) { if (!keepStrings) blank(i, i + quote.length); i += quote.length; break; }
          if (quote !== "'" && source.startsWith('${', i)) {
            if (!keepStrings) blank(i, i + 2);
            i = code(i + 2, true); continue;
          }
          if (quote !== '"""' && source[i] === '\\') { if (!keepStrings) blank(i, i + 2); i += 2; }
          else { if (!keepStrings) blank(i, i + 1); i++; }
        }
        continue;
      }
      if (interpolation) {
        if (source[i] === '{') depth++;
        if (source[i] === '}') { if (depth === 0) { if (!keepStrings) blank(i, i + 1); return i + 1; } depth--; }
      }
      i++;
    }
    return i;
  }
  code(0);
  return out.join('');
}
