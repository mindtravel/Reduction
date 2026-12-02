import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {fileURLToPath} from 'node:url';
import {resolve} from 'node:path';

export function checkRoleTable(markdown, defaults) {
  const roles = new Map();
  for (const line of markdown.split(/\r?\n/)) {
    const columns = line.split('|').map(cell => cell.trim());
    if (columns.length !== 6) continue;
    const role = /^`([A-Za-z][A-Za-z0-9]*)`$/.exec(columns[2])?.[1];
    if (!role) continue;
    assert(!roles.has(role), 'Duplicate role in docs: ' + role);
    const tools = columns[3] === '无' ? [] : columns[3].split('、').map(cell => {
      const tool = /^`([a-z][a-z0-9_]*)`$/.exec(cell)?.[1];
      assert(tool, 'Invalid capability in docs: ' + cell);
      return tool;
    });
    roles.set(role,tools.sort());
  }
  assert.deepEqual([...roles.keys()].sort(),Object.keys(defaults).sort(),'Documented role list differs from release policy');
  for (const [role, tools] of Object.entries(defaults)) {
    assert.deepEqual(roles.get(role),[...tools].sort(),'Documented tools differ for ' + role);
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  const doc = readFileSync(new URL('../../../../docs/plugin/tool/agent-tools.md',import.meta.url),'utf8');
  const policy = JSON.parse(readFileSync(new URL('../../../../runtime/permissions/resources/workflow/tools.json',import.meta.url),'utf8'));
  checkRoleTable(doc,policy);
  console.log('PASS role/tool documentation matches all ' + Object.keys(policy).length + ' release roles');
}
