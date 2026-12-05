import fs from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const docsRoot = path.resolve(path.dirname(fileURLToPath(import.meta.url)), '../../..', 'docs');
const repository = path.dirname(docsRoot);
const exceptions = new Set(['overview', 'archive', 'dev']);
const forbidden = /\b(chief|staff)\b/i;
const linkPattern = /!?\[[^\]]*\]\(\s*(<[^>]+>|[^)\s]+)(?:\s+["'][^"']*["'])?\s*\)/g;
const referencePattern = /^\s*\[[^\]]+\]:\s*(\S+)/gm;
const htmlPattern = /(?:href|src)\s*=\s*"([^"]+)"/g;

function markdownFiles(directory) {
  const files = [];
  for (const entry of fs.readdirSync(directory, {withFileTypes: true}).sort((a, b) => a.name.localeCompare(b.name))) {
    const full = path.join(directory, entry.name);
    if (entry.isDirectory()) files.push(...markdownFiles(full));
    else if (entry.isFile() && entry.name.endsWith('.md')) files.push(full);
  }
  return files;
}

function stripCode(markdown) {
  return markdown
    .replace(/```[\s\S]*?```/g, '')
    .replace(/~~~[\s\S]*?~~~/g, '');
}

// Wording checks apply to prose, not code samples, routes, file names or link targets.
function stripProse(markdown) {
  return stripCode(markdown)
    .replace(/`[^`\n]*`/g, '')
    .replace(/!?\[[^\]]*\]\([^)]*\)/g, '')
    .replace(/^\s*\[[^\]]+\]:.*$/gm, '')
    .replace(/(?:href|src)\s*=\s*"[^"]*"/g, '');
}

function linksIn(markdown) {
  const text = stripCode(markdown);
  const links = [];
  for (const pattern of [linkPattern, referencePattern, htmlPattern]) {
    pattern.lastIndex = 0;
    let match;
    while ((match = pattern.exec(text))) links.push(match[1]);
  }
  return links;
}

function external(target) {
  return /^(?:[a-z][a-z0-9+.-]*:|\/\/)/i.test(target) || target.startsWith('#');
}

function cleanTarget(target) {
  let value = target.trim();
  if (value.startsWith('<') && value.endsWith('>')) value = value.slice(1, -1);
  const cut = value.search(/[?#]/);
  if (cut >= 0) value = value.slice(0, cut);
  try { value = decodeURIComponent(value); } catch { /* keep raw */ }
  return value;
}

function exists(target) {
  try { fs.statSync(target); return true; } catch { return false; }
}

function relative(from, to) {
  return path.relative(from, to).split(path.sep).join('/');
}

function topLevelErrors() {
  const errors = [];
  const modules = new Set(fs.readdirSync(repository, {withFileTypes: true})
    .filter(entry => entry.isDirectory() && !entry.name.startsWith('.'))
    .map(entry => entry.name));
  for (const entry of fs.readdirSync(docsRoot, {withFileTypes: true})) {
    if (entry.isFile()) {
      if (!['README.md', 'README.en.md'].includes(entry.name)) {
        errors.push(`docs/${entry.name}: only README.md and README.en.md may live at the docs root`);
      }
      continue;
    }
    if (!exceptions.has(entry.name) && !modules.has(entry.name)) {
      errors.push(`docs/${entry.name}: first-level path has no matching repository module`);
    }
  }
  return errors;
}

function run() {
  const files = markdownFiles(docsRoot);
  const broken = [];
  let total = 0;
  for (const file of files) {
    // Archived pages are frozen records: a link to a file that was later removed is history,
    // not an error. Wording and translation checks below already leave the archive alone.
    if (relative(repository, file).startsWith('docs/archive/')) continue;
    const markdown = fs.readFileSync(file, 'utf8');
    for (const raw of linksIn(markdown)) {
      if (external(raw)) continue;
      const target = cleanTarget(raw);
      if (!target) continue;
      total += 1;
      const resolved = target.startsWith('/')
        ? path.join(repository, target)
        : path.resolve(path.dirname(file), target);
      if (!exists(resolved)) {
        broken.push(`${relative(repository, file)} -> ${raw} (resolved ${relative(repository, resolved)})`);
      }
    }
  }

  const forbiddenHits = [];
  for (const file of files) {
    const relativeFile = relative(repository, file);
    if (relativeFile.startsWith('docs/archive/')) continue;
    const text = stripProse(fs.readFileSync(file, 'utf8'));
    const lines = text.split(/\r?\n/);
    lines.forEach((line, index) => {
      if (forbidden.test(line)) forbiddenHits.push(`${relativeFile}:${index + 1}: ${line.trim()}`);
    });
  }

  const missingTranslations = [];
  for (const file of files) {
    const relativeFile = relative(repository, file);
    if (relativeFile.startsWith('docs/archive/') || relativeFile.endsWith('.en.md')) continue;
    if (relativeFile === 'docs/README.md') {
      if (!exists(path.join(docsRoot, 'README.en.md'))) missingTranslations.push(relativeFile);
      continue;
    }
    const english = file.replace(/\.md$/, '.en.md');
    if (!exists(english)) missingTranslations.push(relativeFile);
  }

  const structure = topLevelErrors();
  if (structure.length) {
    for (const error of structure) console.error(`FAIL structure: ${error}`);
  }
  if (broken.length) {
    for (const error of broken) console.error(`FAIL link: ${error}`);
  }
  if (forbiddenHits.length) {
    for (const hit of forbiddenHits) console.error(`FAIL wording: ${hit}`);
  }
  for (const file of missingTranslations) console.log(`WARN translation missing English: ${file}`);
  console.log(`Checked ${files.length} Markdown files, ${total} relative links, ${broken.length} broken, ${forbiddenHits.length} outdated terms, ${missingTranslations.length} missing translations.`);
  if (!structure.length && !broken.length && !forbiddenHits.length) {
    console.log(`PASS docs: links resolve, first-level paths map to modules, and wording is current${missingTranslations.length ? `; ${missingTranslations.length} translations are reported as warnings` : ''}.`);
  } else {
    process.exitCode = 1;
  }
}

run();
