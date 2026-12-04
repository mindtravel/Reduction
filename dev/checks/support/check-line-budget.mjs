import fs from 'node:fs';
import path from 'node:path';
import {pathToFileURL} from 'node:url';
import {repositoryRoot} from './repository.cjs';

const configFile = root => path.join(root, 'dev/checks/support/line-budget.json');
const dayMs = 24 * 60 * 60 * 1000;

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

/** Ledger entries used to be plain numbers; keep reading them as their maximum. */
function ledgerBudget(value) {
  return typeof value === 'number' ? {max: value} : value;
}

function utcDay(date = new Date()) {
  return Date.UTC(date.getUTCFullYear(), date.getUTCMonth(), date.getUTCDate());
}

function deadlineDay(deadline) {
  return Date.parse(`${deadline}T00:00:00Z`);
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
  const today = utcDay();
  const entries = Object.entries(allowed);
  const ledgerMaxTotal = entries.reduce((sum, [, value]) => sum + ledgerBudget(value).max, 0);
  const ledgerActualTotal = entries.reduce((sum, [file]) => sum + (sizes.get(file) ?? 0), 0);

  for (const [file, lines] of sizes) {
    if (lines <= limit) continue;
    if (!Object.hasOwn(allowed, file)) {
      errors.push(`${file}: ${lines} lines exceeds the ${limit}-line limit; split it or add it to the ledger`);
      continue;
    }
    const budget = ledgerBudget(allowed[file]);
    if (lines > budget.max) {
      errors.push(`${file}: ${lines} lines, ledger allows ${budget.max}; files on the ledger may only get shorter`);
    } else if (lines < budget.max) {
      errors.push(`${file}: ${lines} lines, down from ${budget.max}; lower its ledger max to ${lines}`);
    }
    if (typeof budget.target !== 'number' || budget.deadline === undefined) continue;
    const deadline = deadlineDay(budget.deadline);
    if (Number.isNaN(deadline)) {
      errors.push(`${file}: ledger deadline ${budget.deadline} is not a valid UTC date`);
    } else if (today > deadline) {
      if (lines > budget.target)
        errors.push(`${file}: ${lines} lines exceeds its ${budget.target}-line target after the ${budget.deadline} deadline`);
    } else if (lines > budget.target) {
      const days = Math.round((deadline - today) / dayMs);
      hints.push(`${file}: ${lines} lines is above its ${budget.target}-line target with ${days} days remaining until ${budget.deadline}`);
    } else {
      hints.push(`${file}: ${lines} lines is at or below its ${budget.target}-line target; lower its ledger max and target`);
    }
  }
  for (const file of Object.keys(allowed)) {
    const lines = sizes.get(file);
    if (lines === undefined) {
      errors.push(`${file}: ledger entry has no managed file; remove it`);
    } else if (lines <= limit) {
      errors.push(`${file}: ${lines} lines is within the ${limit}-line limit; remove its ledger entry`);
    }
  }
  if (typeof config.total === 'number') {
    if (ledgerMaxTotal > config.total)
      errors.push(`ledger max total ${ledgerMaxTotal} lines exceeds the total ceiling ${config.total}; lower the ledger entries`);
    else if (ledgerMaxTotal < config.total)
      errors.push(`total ceiling ${config.total} is above the ledger max total ${ledgerMaxTotal}; lower it to ${ledgerMaxTotal}`);
    if (ledgerActualTotal > config.total)
      errors.push(`ledger files total ${ledgerActualTotal} lines exceeds the total ceiling ${config.total}`);
  }
  return {ok: errors.length === 0, errors, hints, files: files.length, ledger: entries.length, limit, total: config.total, ledgerMaxTotal};
}

if (process.argv[1] && pathToFileURL(process.argv[1]).href === import.meta.url) {
  try {
    const report = checkLineBudget();
    for (const hint of report.hints) console.log(`HINT line budget: ${hint}`);
    if (report.ok) {
      const total = report.total === undefined ? '' : `, total ceiling ${report.total}`;
      console.log(`PASS line budget: ${report.files} files, ${report.ledger} over ${report.limit} on the ledger${total}`);
    } else {
      for (const message of report.errors) console.error(`FAIL line budget: ${message}`);
      process.exitCode = 1;
    }
  } catch (error) {
    console.error(error.message);
    process.exitCode = 1;
  }
}
