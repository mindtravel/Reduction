// Private local subprocess adapter. Never reads a card library or writes output files.
import {createRequire} from 'node:module';
import {inspectHtml, projectHtml, inspectMarkdown, projectMarkdown, projectStandalone} from './privacy.js';
const require = createRequire(import.meta.url);
const marked = require('../../vendor/marked.umd.js');
const chunks = [];
for await (const chunk of process.stdin) chunks.push(chunk);
function execute(input) {
  if (!input || typeof input.source !== 'string' || !['html', 'markdown'].includes(input.format || 'html'))
    throw new Error('Invalid CARD privacy request');
  const markdown = input.format === 'markdown';
  const analysis = markdown ? inspectMarkdown(input.source, marked) : inspectHtml(input.source);
  const output = input.standalone === true ? projectStandalone(input.source, {format: input.format || 'html', marked, rejectMarked: input.rejectMarked === true})
    : markdown ? projectMarkdown(input.source, marked, input.rejectMarked === true)
    : projectHtml(input.source, input.rejectMarked === true);
  return {...analysis, public: output};
}
try {
  const input = JSON.parse(Buffer.concat(chunks).toString('utf8'));
  if (Array.isArray(input)) console.log(JSON.stringify(input.map(row => {
    try { return execute(row); } catch (error) { return {error: error.message}; }
  })));
  else console.log(JSON.stringify(execute(input)));
} catch (error) { console.log(JSON.stringify({error: error.message})); process.exitCode = 1; }
