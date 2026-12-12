import {repositoryRoot} from '../repository.cjs';
import {readFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {defineMachine} from './model.mjs';

const repository = repositoryRoot(import.meta.url);

// Find the diagram under the named Markdown heading. Other chapters may have overview diagrams.
export async function readDocumentedMachine(documentUrl, {section, labels}) {
  const filename = documentUrl instanceof URL ? fileURLToPath(documentUrl) : path.resolve(documentUrl);
  const source = path.relative(repository, filename).split(path.sep).join('/');
  const lines = (await readFile(filename, 'utf8')).split(/\r?\n/);
  const states = new Map(), operations = new Map(), terminal = new Set();
  let initial, headingLine, depth, fence, inSection = false, inDiagram = false;
  let diagrams = 0, sawKind = false;

  function fail(line, message) {
    throw new Error(`${source}:${line} (${section}): ${message}`);
  }

  for (const [index, raw] of lines.entries()) {
    const line = index + 1, text = raw.trim();
    const marker = /^(`{3,}|~{3,})(.*)$/.exec(text);
    if (fence) {
      if (marker && marker[1][0] === fence[0] && marker[1].length >= fence.length && !marker[2].trim()) {
        fence = undefined;
        inDiagram = false;
        continue;
      }
      if (!inDiagram) continue;
    } else {
      if (marker) {
        fence = marker[1];
        inDiagram = inSection && marker[2].trim() === 'mermaid';
        if (inDiagram && ++diagrams > 1) fail(line, 'Expected one state diagram in this section');
        continue;
      }
      const heading = /^(#{1,6})\s+(.+?)\s*#*\s*$/.exec(text);
      if (heading) {
        if (heading[2] === section) {
          if (headingLine) fail(line, 'Duplicate section heading');
          headingLine = line;
          depth = heading[1].length;
          inSection = true;
        } else if (heading[1].length <= depth) inSection = false;
      }
      continue;
    }

    if (!text || text.startsWith('%%')) continue;
    if (!sawKind) {
      if (text !== 'stateDiagram-v2') fail(line, 'Expected stateDiagram-v2');
      sawKind = true;
      continue;
    }
    if (/^direction (LR|RL|TB|BT)$/.test(text)) continue;
    const alias = /^state "[^"]+" as (\w+)$/.exec(text);
    if (alias) {
      if (states.has(alias[1])) fail(line, 'Duplicate state ' + alias[1]);
      states.set(alias[1], line);
      continue;
    }
    const start = /^\[\*\]\s*-->\s*(\w+)$/.exec(text);
    if (start) {
      if (initial) fail(line, 'Duplicate initial state');
      initial = start[1];
      continue;
    }
    const end = /^(\w+)\s*-->\s*\[\*\]$/.exec(text);
    if (end) {
      if (terminal.has(end[1])) fail(line, 'Duplicate terminal ' + end[1]);
      terminal.add(end[1]);
      continue;
    }
    const edge = /^(\w+)\s*-->\s*(\w+)\s*:\s*(.+)$/.exec(text);
    if (!edge) fail(line, 'Unsupported transition: ' + text);
    for (const label of edge[3].split(/<br\s*\/?>/i)) {
      const op = /^([A-Z]+[0-9]+)\s+(.+)$/.exec(label.trim());
      if (!op) fail(line, 'Expected a stable operation ID and its label: ' + label);
      const [,id,title] = op;
      if (operations.has(id)) fail(line, 'Duplicate transition ' + id);
      if (!Object.hasOwn(labels, id) || labels[id] !== title) fail(line, `[${id}] No matching test action for "${title}"`);
      operations.set(id, {id, from:edge[1], event:id, to:edge[2], line});
    }
  }
  if (!headingLine) fail(1, 'Section not found');
  if (inDiagram || !sawKind || !initial || !operations.size) fail(headingLine, 'Incomplete state diagram');
  if (!states.has(initial)) fail(headingLine, 'Undeclared initial state ' + initial);
  for (const id of Object.keys(labels)) {
    if (!operations.has(id)) fail(headingLine, `[${id}] Test action is absent from diagram`);
  }
  for (const edge of operations.values()) {
    if (!states.has(edge.from) || !states.has(edge.to)) fail(edge.line, `[${edge.id}] Undeclared state in ${edge.from} --> ${edge.to}`);
    if (terminal.has(edge.from)) fail(edge.line, `[${edge.id}] Outgoing transition from terminal ${edge.from}`);
  }
  for (const state of terminal) if (!states.has(state)) fail(headingLine, 'Undeclared terminal state ' + state);
  const model = defineMachine({initial, states:[...states.keys()], terminal:[...terminal], transitions:[...operations.values()]});
  const {unreachableStates, deadlocks} = model.coverage();
  if (unreachableStates.length) fail(states.get(unreachableStates[0]), 'Unreachable states: ' + unreachableStates.join(', '));
  if (deadlocks.length) fail(states.get(deadlocks[0]), 'Nonterminal states without an outgoing event: ' + deadlocks.join(', '));

  const location = id => operations.has(id)
    ? `${source}:${operations.get(id).line} [${id}]` : `${source}:${headingLine} (${section})`;

  function check(method, ...args) {
    try { return model[method](...args); }
    catch (cause) {
      const event = /\bevent ([^\s:]+)/.exec(cause.message)?.[1];
      const missing = /^Unobserved reachable transitions: (.+)/.exec(cause.message)?.[1].split(', ');
      const where = missing ? missing.map(location).join(', ') : location(event);
      throw new Error(where + ' — ' + cause.message, {cause});
    }
  }
  return {location, machine:Object.freeze({...model,
    verifyTrace:(...args) => check('verifyTrace', ...args),
    verifyCoverage:(...args) => check('verifyCoverage', ...args),
  })};
}
