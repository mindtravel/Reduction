import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import path from 'node:path';
import {spawnSync} from 'node:child_process';
import test from 'node:test';
import {repositoryRoot} from './repository.cjs';

const repository = repositoryRoot(import.meta.url);
const ignoredSegments = new Set(['node_modules', 'archive', 'build']);

const allowList = [
  {
    path: 'platform/windows/public-sync/owner.ps1',
    rule: 'scheduled-task-console-host',
    reason: 'replaced by task/relay-wire',
  },
  {
    path: 'dev/checks/platform/windows/pet-tray.ps1',
    reason: 'The real pet window and notification-area icon are the thing under test and need a live Explorer shell, which a private desktop lacks. Runs on the release desktop for now; to be bound to the pet shell contents so it only runs when that code changes.',
  },
  {
    path: 'dev/checks/platform/windows/workspace-folder-dialog.ps1',
    reason: 'A real IFileDialog owned by a live shell is the thing under test; a private desktop has no Explorer controls to drive. Not part of the release acceptance.',
  },
];

function codeLine(source, index) {
  return source.slice(0, index).split('\n').length;
}

function previousNonSpace(text) {
  for (let index = text.length - 1; index >= 0; index -= 1) {
    if (!/\s/.test(text[index])) return text[index];
  }
  return '';
}

function logicalStatements(source) {
  const statements = [];
  let index = 0;
  let line = 1;
  let state = 'normal';
  let parens = 0;
  let buffer = '';
  let code = '';
  let startLine = 1;

  const append = (character, isCode) => {
    if (buffer.length === 0) startLine = line;
    buffer += character;
    code += isCode || character === '\n' ? character : ' ';
  };
  const flush = () => {
    if (code.trim()) statements.push({startLine, code});
    buffer = '';
    code = '';
  };

  while (index < source.length) {
    const character = source[index];
    const next = source[index + 1];

    if (state === 'block-comment') {
      if (character === '#' && next === '>') {
        append('#', false);
        append('>', false);
        index += 2;
        state = 'normal';
        continue;
      }
      append(character, false);
      if (character === '\n') line += 1;
      index += 1;
      continue;
    }

    if (state === 'single-quote') {
      append(character, false);
      if (character === "'") {
        if (next === "'") {
          append(next, false);
          index += 2;
          continue;
        }
        state = 'normal';
      }
      if (character === '\n') line += 1;
      index += 1;
      continue;
    }

    if (state === 'double-quote') {
      append(character, false);
      if (character === '`' && index + 1 < source.length) {
        append(source[index + 1], false);
        if (source[index + 1] === '\n') line += 1;
        index += 2;
        continue;
      }
      if (character === '"') state = 'normal';
      if (character === '\n') line += 1;
      index += 1;
      continue;
    }

    if (state === 'here-single' || state === 'here-double') {
      const quote = state === 'here-double' ? '"' : "'";
      if (character === quote && next === '@' && (index === 0 || source[index - 1] === '\n')) {
        append(character, false);
        append(next, false);
        index += 2;
        state = 'normal';
        continue;
      }
      append(character, false);
      if (character === '\n') line += 1;
      index += 1;
      continue;
    }

    if (character === '<' && next === '#') {
      append(character, false);
      append(next, false);
      index += 2;
      state = 'block-comment';
      continue;
    }

    if (character === '#') {
      while (index < source.length && source[index] !== '\n') {
        append(source[index], false);
        index += 1;
      }
      continue;
    }

    if (character === '@' && (next === '"' || next === "'") &&
        (source[index + 2] === '\n' || source[index + 2] === '\r')) {
      append(character, false);
      append(next, false);
      index += 2;
      state = next === '"' ? 'here-double' : 'here-single';
      continue;
    }

    if (character === '"') {
      append(character, false);
      index += 1;
      state = 'double-quote';
      continue;
    }

    if (character === "'") {
      append(character, false);
      index += 1;
      state = 'single-quote';
      continue;
    }

    if (character === '(') parens += 1;
    if (character === ')') parens = Math.max(0, parens - 1);

    if (character === '\n') {
      if (previousNonSpace(code) === '`' || parens > 0) {
        append(character, true);
        line += 1;
        index += 1;
        continue;
      }
      flush();
      line += 1;
      index += 1;
      continue;
    }

    if (character === ';' && parens === 0) {
      append(character, true);
      flush();
      index += 1;
      continue;
    }

    append(character, true);
    index += 1;
  }

  flush();
  return statements;
}

function startProcessViolations(source, file = 'fixture.ps1') {
  const violations = [];
  for (const statement of logicalStatements(source)) {
    const matches = [...statement.code.matchAll(/\bStart-Process\b/gi)];
    matches.forEach((match, position) => {
      const end = position + 1 < matches.length ? matches[position + 1].index : statement.code.length;
      const segment = statement.code.slice(match.index, end);
      if (!/-(?:WindowStyle[\s:=']+["']?Hidden["']?|NoNewWindow)\b/i.test(segment)) {
        violations.push({
          file,
          rule: 'start-process-window',
          line: statement.startLine + (statement.code.slice(0, match.index).match(/\n/g) || []).length,
          message: 'Start-Process needs -WindowStyle Hidden or -NoNewWindow',
        });
      }
    });
  }
  return violations;
}

function consoleHost(text) {
  return /(?:^|[\\/\s"'`])(?:powershell|pwsh|cmd|java)(?:\.exe)?(?=$|[\s"'`<>),;/])/i.test(text);
}

function assignedValue(source, name) {
  const pattern = new RegExp(`\\$${name}\\s*=\\s*([^\\r\\n;]+)`, 'gi');
  return [...source.matchAll(pattern)].map(match => match[1]);
}

function commandUsesConsoleHost(command, source) {
  if (consoleHost(command)) return true;
  const variables = [...command.matchAll(/\$([A-Za-z_][A-Za-z0-9_]*)/g)].map(match => match[1]);
  return variables.some(name => assignedValue(source, name).some(value => consoleHost(value)));
}

function scheduledTaskViolations(source, file = 'fixture.ps1') {
  const violations = [];
  if (!source.includes('Register-ScheduledTask')) return violations;
  for (const task of source.matchAll(/<Task\b[\s\S]*?<\/Task>/gi)) {
    const block = task[0];
    const blockIndex = task.index;
    const settings = /<Settings\b[^>]*>([\s\S]*?)<\/Settings>/i.exec(block);
    if (!settings || !/<Hidden>\s*true\s*<\/Hidden>/i.test(settings[1])) {
      const at = settings ? block.indexOf('<Settings') : block.indexOf('<Task');
      violations.push({
        file,
        rule: 'scheduled-task-hidden',
        line: codeLine(source, blockIndex + at),
        message: 'Scheduled task XML needs <Hidden>true</Hidden> in <Settings>',
      });
    }
    const actions = /<Actions\b[^>]*>([\s\S]*?)<\/Actions>/i.exec(block);
    if (!actions) continue;
    const actionsContent = actions.index + actions[0].indexOf('>') + 1;
    for (const command of actions[1].matchAll(/<Command\b[^>]*>([\s\S]*?)<\/Command>/gi)) {
      if (commandUsesConsoleHost(command[1], source)) {
        violations.push({
          file,
          rule: 'scheduled-task-console-host',
          line: codeLine(source, blockIndex + actionsContent + command.index),
          message: 'Scheduled task action runs a console host instead of a windowless host',
        });
      }
    }
  }
  return violations;
}

function csharpSlice(source, start) {
  let index = start;
  let parens = 0;
  let braces = 0;
  let brackets = 0;
  let state = 'normal';
  while (index < source.length && index - start < 8000) {
    const character = source[index];
    const next = source[index + 1];
    if (state === 'line-comment') {
      if (character === '\n') state = 'normal';
      index += 1;
      continue;
    }
    if (state === 'block-comment') {
      if (character === '*' && next === '/') {
        state = 'normal';
        index += 2;
        continue;
      }
      index += 1;
      continue;
    }
    if (state === 'string') {
      if (character === '\\') {
        index += 2;
        continue;
      }
      if (character === '"') state = 'normal';
      index += 1;
      continue;
    }
    if (state === 'character') {
      if (character === '\\') {
        index += 2;
        continue;
      }
      if (character === "'") state = 'normal';
      index += 1;
      continue;
    }
    if (character === '/' && next === '/') {
      state = 'line-comment';
      index += 2;
      continue;
    }
    if (character === '/' && next === '*') {
      state = 'block-comment';
      index += 2;
      continue;
    }
    if (character === '"') {
      state = 'string';
      index += 1;
      continue;
    }
    if (character === "'") {
      state = 'character';
      index += 1;
      continue;
    }
    if (character === '(') parens += 1;
    else if (character === ')') parens = Math.max(0, parens - 1);
    else if (character === '{') braces += 1;
    else if (character === '}') braces = Math.max(0, braces - 1);
    else if (character === '[') brackets += 1;
    else if (character === ']') brackets = Math.max(0, brackets - 1);
    if (character === ';' && parens === 0 && braces === 0 && brackets === 0) {
      index += 1;
      break;
    }
    index += 1;
  }
  return source.slice(start, index);
}

function processStartInfoViolations(source, file = 'fixture.cs') {
  const violations = [];
  for (const match of source.matchAll(/new\s+ProcessStartInfo\b/g)) {
    const slice = csharpSlice(source, match.index);
    if (/\bCreateNoWindow\s*=\s*true\b/i.test(slice)) continue;
    const shellExecute = /\bUseShellExecute\s*=\s*true\b/i.test(slice);
    const lineEnd = source.indexOf('\n', match.index + slice.length);
    const context = source.slice(Math.max(0, match.index - 300), match.index) + slice +
      source.slice(match.index + slice.length, lineEnd === -1 ? source.length : lineEnd);
    const documented = /(?:\/\/[^\n]*\S|\/\*[\s\S]*?\S)/.test(context);
    if (!shellExecute || !documented) {
      violations.push({
        file,
        rule: 'process-start-info-window',
        line: codeLine(source, match.index),
        message: shellExecute
          ? 'UseShellExecute = true needs a documented reason when CreateNoWindow is absent'
          : 'ProcessStartInfo needs CreateNoWindow = true',
      });
    }
  }
  return violations;
}

function applyAllowList(violations, entries) {
  const allowed = entries
    .filter(entry => typeof entry.reason === 'string' && entry.reason.trim())
    .map(entry => ({path: entry.path, rule: entry.rule}));
  return violations.filter(violation => !allowed.some(entry =>
    entry.path === violation.file && (!entry.rule || entry.rule === violation.rule)));
}

function trackedFiles() {
  const result = spawnSync('git', ['-C', repository, 'ls-files', '-z'], {encoding: 'utf8', maxBuffer: 64 * 1024 * 1024});
  assert.equal(result.status, 0, `git ls-files failed: ${result.stderr}`);
  return result.stdout.split('\0').filter(Boolean)
    .filter(file => !file.split('/').some(segment => ignoredSegments.has(segment)));
}

function format(violations) {
  return violations.map(violation => `${violation.file}:${violation.line}: ${violation.message}`).join('\n');
}

test('Start-Process is hidden, including backtick and parenthesised statements', () => {
  assert.deepEqual(startProcessViolations('Start-Process -FilePath app.exe -WindowStyle Hidden\n'), []);
  assert.deepEqual(startProcessViolations('Start-Process -FilePath app.exe -NoNewWindow\n'), []);

  const bare = startProcessViolations('Write-Host start\nStart-Process -FilePath app.exe\n');
  assert.equal(bare.length, 1);
  assert.equal(bare[0].line, 2);

  const continued = 'Start-Process -FilePath app.exe `\n  -ArgumentList test `\n';
  assert.equal(startProcessViolations(continued).length, 1);
  assert.equal(startProcessViolations(`${continued}  -WindowStyle Hidden\n`).length, 0);

  const parenthesised = '$probe = (Start-Process -FilePath app.exe\n  -WindowStyle Hidden\n  -PassThru)\n';
  assert.deepEqual(startProcessViolations(parenthesised), []);

  const missingInParentheses = '$probe = (Start-Process -FilePath app.exe\n  -PassThru)\n';
  assert.equal(startProcessViolations(missingInParentheses).length, 1);
});

test('scheduled tasks need a hidden setting and a windowless action host', () => {
  const hidden = '<Task><Settings><Hidden>true</Hidden></Settings><Actions><Exec><Command>javaw.exe</Command></Exec></Actions></Task>';
  const missing = '<Task><Settings><Enabled>false</Enabled></Settings><Actions><Exec><Command>javaw.exe</Command></Exec></Actions></Task>';
  const console = '<Task><Settings><Hidden>true</Hidden></Settings><Actions><Exec><Command>C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe</Command></Exec></Actions></Task>';
  const variable = '$powershell=Join-Path $env:SystemRoot \'System32\\WindowsPowerShell\\v1.0\\powershell.exe\'\n';
  const indirect = '<Task><Settings><Hidden>true</Hidden></Settings><Actions><Exec><Command>$(&amp; $escape $powershell)</Command></Exec></Actions></Task>';

  assert.deepEqual(scheduledTaskViolations(`${hidden}\nRegister-ScheduledTask -TaskName sample -Xml $xml\n`), []);
  const absent = scheduledTaskViolations(`${missing}\nRegister-ScheduledTask -TaskName sample -Xml $xml\n`);
  assert.equal(absent.length, 1);
  assert.match(absent[0].message, /Hidden/);
  assert.equal(scheduledTaskViolations(`${console}\nRegister-ScheduledTask -TaskName sample -Xml $xml\n`).length, 1);
  assert.equal(scheduledTaskViolations(`${variable}${indirect}\nRegister-ScheduledTask -TaskName sample -Xml $xml\n`).length, 1);
});

test('ProcessStartInfo is windowless unless a shell launch is documented', () => {
  assert.deepEqual(processStartInfoViolations('var info = new ProcessStartInfo(exe) { CreateNoWindow = true };\n'), []);
  assert.equal(processStartInfoViolations('var info = new ProcessStartInfo(exe) { UseShellExecute = false };\n').length, 1);
  assert.deepEqual(processStartInfoViolations('var info = new ProcessStartInfo(url) { UseShellExecute = true }; // opens the user browser\n'), []);
  assert.equal(processStartInfoViolations('var info = new ProcessStartInfo(url) { UseShellExecute = true };\n').length, 1);
});

test('an allow-list entry suppresses only when it carries a reason', () => {
  const findings = [{file: 'dev/checks/sample.ps1', rule: 'start-process-window', line: 1, message: 'window'}];
  assert.equal(applyAllowList(findings, []).length, 1);
  assert.equal(applyAllowList(findings, [{path: 'dev/checks/sample.ps1', reason: '   '}]).length, 1);
  assert.equal(applyAllowList(findings, [{path: 'dev/checks/sample.ps1', reason: 'private desktop only'}]).length, 0);
  assert.equal(applyAllowList(findings, [{path: 'dev/checks/sample.ps1', rule: 'other-rule', reason: 'private desktop only'}]).length, 1);
});

test('tracked checks start every process without a window', () => {
  const files = trackedFiles();
  const violations = [];
  for (const file of files) {
    if (file.endsWith('.ps1')) {
      const source = readFileSync(path.join(repository, file), 'utf8');
      if (file.startsWith('dev/checks/') || file.startsWith('dev/release/') || file.startsWith('platform/windows/')) {
        violations.push(...startProcessViolations(source, file));
      }
      violations.push(...scheduledTaskViolations(source, file));
    } else if (file.endsWith('.cs') && file.startsWith('dev/checks/platform/windows/')) {
      const source = readFileSync(path.join(repository, file), 'utf8');
      violations.push(...processStartInfoViolations(source, file));
    }
  }
  for (const entry of allowList) {
    assert.ok(files.includes(entry.path), `allow-list path is not tracked: ${entry.path}`);
    assert.ok(entry.reason.trim(), `allow-list reason is empty: ${entry.path}`);
  }
  const remaining = applyAllowList(violations, allowList);
  assert.deepEqual(remaining, [], format(remaining));
});
