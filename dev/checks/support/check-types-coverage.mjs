#!/usr/bin/env node
// Fail when a production browser script is outside every tsconfig `include` pattern.
import {readFileSync, readdirSync} from 'node:fs';
import path from 'node:path';
import {fileURLToPath} from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const root = path.resolve(here, '../../..');
const tsconfig = JSON.parse(readFileSync(path.join(here, 'tsconfig.json'), 'utf8'));
const roots = ['app/desktop-host/resources', 'plugin/standard/ui/resources'];

const normalize = value => value.split(path.sep).join('/');
const escape = value => value.replace(/[.+^${}()|[\]\\]/g, '\\$&');

function globToRegExp(glob) {
  const pattern = normalize(glob);
  let source = '^';
  for (let index = 0; index < pattern.length; index++) {
    const char = pattern[index];
    if (char === '*') {
      if (pattern[index + 1] === '*') {
        index++;
        if (pattern[index + 1] === '/') {
          index++;
          source += '(?:.*/)?';
        } else {
          source += '.*';
        }
      } else {
        source += '[^/]*';
      }
    } else if (char === '?') {
      source += '[^/]';
    } else {
      source += escape(char);
    }
  }
  return new RegExp(source + '$');
}

const includes = (tsconfig.include || []).map(pattern => globToRegExp(path.resolve(here, pattern)));

function collect(directory) {
  const files = [];
  for (const entry of readdirSync(directory, {withFileTypes: true})) {
    if (entry.isDirectory()) {
      if (entry.name === 'vendor') continue;
      files.push(...collect(path.join(directory, entry.name)));
    } else if (entry.isFile() && entry.name.endsWith('.js')) {
      files.push(path.join(directory, entry.name));
    }
  }
  return files;
}

const files = roots.flatMap(relative => collect(path.join(root, relative)));
const uncovered = files.filter(file => !includes.some(pattern => pattern.test(normalize(file))));

if (uncovered.length) {
  console.error('Type-check coverage is missing these scripts:');
  for (const file of uncovered) console.error('  ' + path.relative(root, file));
  process.exit(1);
}

console.log(`Type-check coverage: ${files.length} browser scripts under tsconfig include patterns.`);
