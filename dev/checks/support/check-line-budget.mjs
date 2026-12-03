import fs from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {repositoryRoot} from './repository.cjs';

const configFile = root => path.join(root, 'dev/checks/support/line-budget.json');

/** Count displayed lines; a trailing newline terminates the last line, it does not add one. */
export function lineCount(file) {
  const text = fs.readFileSync(file, 'utf8');
  if (!text) return 0;
  const lines = text.split('\n');
  return text.endsWith('\n') ? lines.length - 1 : lines.length;
}

function managedFiles(root, config) {
  const found = new Set();
  for (const scope of config.scopes)
    for (const file of fs.globSync(scope, {cwd: root, exclude: config.exclude ?? []}))
      found.add(file.split(path.sep).join('/'));
  return [...found].sort();
}

/** Authored frontend scripts and tests may only get shorter once they pass the line limit. */
export function checkLineBudget(root = repositoryRoot(import.meta.url)) {
  const config = JSON.parse(fs.readFileSync(configFile(root), 'utf8'));
  const limit = config.limit;
  const allowed = config.allowed ?? {};
  const files = managedFiles(root, config);
  const sizes = new Map(files.map(file => [file, lineCount(path.join(root, file))]));
  const errors = [];
  const hints = [];
  for (const [file, lines] of sizes) {
    if (lines <= limit) continue;
    if (!Object.hasOwn(allowed, file)) {
      errors.push(`${file}: ${lines} lines exceeds the ${limit}-line limit; split it or add it to the ledger`);
      continue;
    }
    const budget = allowed[file];
    if (lines > budget) errors.push(`${file}: ${lines} lines, ledger allows ${budget}; files on the ledger may only get shorter`);
    else if (lines < budget) hints.push(`${file}: ${lines} lines, down from ${budget}; lower its ledger entry to ${lines}`);
  }
  for (const file of Object.keys(allowed)) {
    const lines = sizes.get(file);
    if (lines === undefined) {
      errors.push(`${file}: ledger entry has no managed file; remove it`);
    } else if (lines <= limit) {
      errors.push(`${file}: ${lines} lines is within the ${limit}-line limit; remove its ledger entry`);
    }
  }
  return {ok: errors.length === 0, errors, hints, files: files.length, ledger: Object.keys(allowed).length, limit};
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  try {
    const report = checkLineBudget();
    for (const hint of report.hints) console.log(`HINT line budget: ${hint}`);
    if (report.ok) {
      console.log(`PASS line budget: ${report.files} files, ${report.ledger} over ${report.limit} on the ledger`);
    } else {
      for (const message of report.errors) console.error(`FAIL line budget: ${message}`);
      process.exitCode = 1;
    }
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
