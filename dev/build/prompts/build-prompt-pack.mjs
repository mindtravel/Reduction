import { createHash } from 'node:crypto';
import { mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const identifier = /^[a-z][a-z0-9-]*(?:\/[a-z][a-z0-9-]*)*$/;

function skillDescription(source, name, path) {
  const front = /^---\nname: ([^\n]+)\ndescription: ([^\n]+)\n---\n+([\s\S]+)$/.exec(source.replace(/\r\n?/g, '\n'));
  if (!front || front[1] !== name || !front[2].trim() || !front[3].trim()) throw new Error('Invalid skill metadata or body: ' + path);
  return front[2].trim();
}

export function readPack(root) {
  const skillRoot = join(root, 'plugin/skill');
  const manifest = JSON.parse(readFileSync(join(skillRoot, 'prompt-pack.json'), 'utf8'));
  if (manifest.schemaVersion !== 1 || !Array.isArray(manifest.workflowPrompts))
    throw new Error('Invalid prompt source manifest');
  function sourcePath(relative) {
    if (typeof relative !== 'string' || relative.startsWith('/') || relative.includes('\\') ||
        relative.split('/').some(part => !part || part === '.' || part === '..') || /^[A-Za-z]:/.test(relative))
      throw new Error('Invalid prompt source path: ' + relative);
    return join(root, ...relative.split('/'));
  }
  const resources = new Map();
  const skills = [...manifest.skills, ...(manifest.featureSkills ?? [])];
  for (const name of skills) {
    if (!identifier.test(name) || name.includes('/')) throw new Error(`Invalid skill name: ${name}`);
    const id = 'skill/' + name;
    if (resources.has(id)) throw new Error('Duplicate resource: ' + id);
    const path = join(skillRoot, name, 'SKILL.md');
    const source = readFileSync(path, 'utf8').replace(/\r\n?/g, '\n').trimEnd();
    if (!source.trim()) throw new Error('Empty resource: ' + path);
    const description = skillDescription(source,name,path);
    const hash = createHash('sha256').update(source).digest('hex');
    resources.set(id, { id, kind:'SKILL', description, source, hash, configPath:null });
  }
  // Existing workflow files are already their declaration; do not duplicate or rewrite their text.
  function workflowResource(id, kind, configPath, source, description = '') {
    if (resources.has(id)) throw new Error('Duplicate resource: ' + id);
    if (!source.trim()) throw new Error('Empty resource: ' + configPath);
    resources.set(id,{id,kind,description,source,hash:createHash('sha256').update(source).digest('hex'),configPath});
  }
  const workflowByName = new Map();
  for (const entry of manifest.workflowPrompts) {
    const name = entry.name;
    if (typeof name !== 'string' || !identifier.test(name) || name.includes('/')) throw new Error('Invalid workflow prompt: ' + name);
    if (workflowByName.has(name)) throw new Error('Duplicate resource: workflow/' + name);
    workflowByName.set(name, sourcePath(entry.source));
  }
  // Preserve the original full-filename sort: assistant-dialogue.txt precedes assistant.txt.
  for (const file of [...workflowByName.keys()].map(name => name + '.txt').sort()) {
    const name = file.slice(0, -4);
    workflowResource('workflow/'+name,'WORKFLOW','workflow/prompts/'+name+'.txt',
      readFileSync(workflowByName.get(name),'utf8'));
  }
  const researchPath = 'workflow/skills/alphaxiv-research/SKILL.md';
  const researchSource = readFileSync(join(skillRoot,'alphaxiv-research/SKILL.md'),'utf8');
  workflowResource('skill/alphaxiv-research','SKILL',researchPath,researchSource,
    skillDescription(researchSource,'alphaxiv-research',researchPath));
  return { resources, skills:manifest.skills.map(name=>'skill/'+name) };
}

// JSON string syntax is also valid for this Kotlin input subset after quoting dollar signs.
const literal = value => JSON.stringify(value).replaceAll('$', '\\$');
export function generate(root, outputDirectory) {
  const { resources, skills } = readPack(root);
  const objects = [...resources.values()].map(r => '    PromptResource(' + literal(r.id) + ', PromptKind.' + r.kind + ', ' +
    [r.description, r.hash, r.source].map(literal).join(', ') + ', ' + (r.configPath === null ? 'null' : literal(r.configPath)) + '),');
  const output = [
    '// Generated from the unchanged prompt pack and workflow source files.',
    'package com.mindtravel.reduction.plugin.skill', '',
    'import com.mindtravel.reduction.runtime.api.prompt.PromptKind',
    'import com.mindtravel.reduction.runtime.api.prompt.PromptResource', '',
    'internal val packagedResources = listOf(', ...objects, ')', '',
    'internal val packagedSkillIds = listOf(' + skills.map(literal).join(', ') + ')', '',
  ].join('\n');
  mkdirSync(outputDirectory, { recursive: true });
  writeFileSync(join(outputDirectory, 'PackagedPrompts.kt'), output);
}
if (process.argv[1] && fileURLToPath(import.meta.url) === resolve(process.argv[1])) {
  generate(resolve(process.argv[2]), resolve(process.argv[3]));
}
