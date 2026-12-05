import fs from 'node:fs';
import path from 'node:path';
import {execFileSync} from 'node:child_process';
import {fileURLToPath, pathToFileURL} from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const repository = path.resolve(here, '../../..');
const allowlistPath = path.join(here, 'role-name-allowlist.json');
const selfPath = path.join(here, 'check-role-names.mjs');
const testPath = path.join(here, 'role-name-check.test.mjs');
// Match the retired words as a word part: at the start of a token, after a
// lowercase-to-uppercase camelCase boundary, or next to `_`, `-` or a digit.
// A letter immediately before the word hides it (as in "mischief"); a lowercase
// suffix such as "staffing" still counts. Case is matched without the `i` flag so
// the camelCase lookahead can require a genuinely uppercase first letter.
const roleName = /(?:(?<![A-Za-z])|(?<=[a-z])(?=[CHS]))(?:[Cc][Hh][Ii][Ee][Ff]|[Ss][Tt][Aa][Ff][Ff])/;

// Archive trees are frozen records: historical wording there is not current vocabulary.
const skippedDirectory = /^(?:archive|docs\/archive)\//;
// The inventory and this checker necessarily spell the old words; they describe the rule itself.
const skippedFiles = new Set([allowlistPath, selfPath, testPath, path.join(repository, 'docs/dev/role-names.md')]
  .map(value => path.relative(repository, value).split(path.sep).join('/')));

export function globToRegExp(glob) {
  let source = '';
  for (let index = 0; index < glob.length; index++) {
    const character = glob[index];
    if (character === '*') {
      if (glob[index + 1] === '*') {
        source += '.*';
        index += 1;
      } else {
        source += '[^/]*';
      }
    } else if (character === '?') {
      source += '[^/]';
    } else {
      source += /[\\^$.|+(){}[\]]/.test(character) ? '\\' + character : character;
    }
  }
  return new RegExp('^' + source + '$');
}

function compile(allowlist) {
  return allowlist.map((entry, index) => {
    if (!entry || typeof entry.glob !== 'string' || typeof entry.pattern !== 'string' ||
        !['A', 'B'].includes(entry.class) || typeof entry.reason !== 'string') {
      throw new Error(`allow-list entry ${index} needs glob, pattern, reason and class A or B`);
    }
    return {...entry, index, matcher: globToRegExp(entry.glob), word: new RegExp(entry.pattern, 'i'), used: 0};
  });
}

export function scan({root, files, allowlist}) {
  const entries = compile(allowlist);
  const errors = [];
  let hits = 0;
  for (const relative of files) {
    const portable = relative.split(path.sep).join('/');
    if (skippedDirectory.test(portable) || skippedFiles.has(portable)) continue;
    const allow = text => entries.filter(entry => entry.matcher.test(portable) && entry.word.test(text));

    if (roleName.test(portable)) {
      hits += 1;
      const matched = allow(portable);
      if (!matched.length) errors.push(`PATH ${portable}: not covered by an allow-list entry`);
      else for (const entry of matched) entry.used += 1;
    }

    let content;
    try {
      content = fs.readFileSync(path.join(root, portable));
    } catch {
      continue;
    }
    if (content.includes(0)) continue;
    const lines = content.toString('utf8').split(/\r?\n/);
    lines.forEach((line, index) => {
      if (!roleName.test(line)) return;
      hits += 1;
      const matched = allow(line);
      if (!matched.length) errors.push(`${portable}:${index + 1}: ${line.trim().slice(0, 200)}`);
      else for (const entry of matched) entry.used += 1;
    });
  }
  const unused = entries.filter(entry => entry.used === 0)
    .map(entry => `allow-list entry ${entry.index} matches nothing: ${entry.glob} :: ${entry.pattern} (${entry.class})`);
  return {files: files.length, hits, errors, unused};
}

function trackedFiles(root) {
  const output = execFileSync('git', ['ls-files', '-z'], {cwd: root, encoding: 'buffer', maxBuffer: 1 << 28});
  return output.toString('utf8').split('\0').filter(Boolean);
}

export function run(root = repository) {
  const files = trackedFiles(root);
  const allowlist = JSON.parse(fs.readFileSync(path.join(root, 'dev/checks/docs/role-name-allowlist.json'), 'utf8'));
  const result = scan({root, files, allowlist});
  for (const error of result.errors) console.error(`FAIL role-name: ${error}`);
  for (const warning of result.unused) console.error(`FAIL role-name: ${warning}`);
  console.log(`Checked ${result.files} tracked files, ${result.hits} role-name hits, ${result.errors.length + result.unused.length} uncovered.`);
  if (!result.errors.length && !result.unused.length) {
    console.log('PASS role-name: every remaining chief/staff occurrence is listed as class A (legacy reader) or B (wire/stored name).');
    return 0;
  }
  return 1;
}

if (process.argv[1] && import.meta.url === pathToFileURL(path.resolve(process.argv[1])).href) {
  process.exitCode = run();
}
