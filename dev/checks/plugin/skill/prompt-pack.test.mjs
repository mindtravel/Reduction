import {repositoryRoot} from '../../support/repository.cjs';
import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { cpSync, existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, unlinkSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { dirname, join } from 'node:path';
import { fileURLToPath } from 'node:url';
import { afterEach, beforeEach, test } from 'node:test';
import { generate, readPack } from '../../../../dev/build/prompts/build-prompt-pack.mjs';

const repository = repositoryRoot(import.meta.url);
let root;
const promptManifest = () => JSON.parse(readFileSync(join(root, 'plugin/skill/prompt-pack.json'), 'utf8'));
const workflowSource = name => promptManifest().workflowPrompts.find(entry => entry.name === name).source;
beforeEach(() => {
  root = mkdtempSync(join(tmpdir(), 'reduction-prompt-pack-'));
  const manifestFile = 'plugin/skill/prompt-pack.json';
  const manifest = JSON.parse(readFileSync(join(repository, manifestFile), 'utf8'));
  mkdirSync(join(root, 'plugin/skill'), { recursive: true });
  cpSync(join(repository, manifestFile), join(root, manifestFile));
  for (const entry of readdirSync(join(repository, 'plugin/skill'), { withFileTypes: true })) {
    if (entry.isDirectory() && existsSync(join(repository, 'plugin/skill', entry.name, 'SKILL.md')))
      cpSync(join(repository, 'plugin/skill', entry.name), join(root, 'plugin/skill', entry.name), { recursive: true });
  }
  for (const source of [...Object.values(manifest.promptSources), ...manifest.workflowPrompts.map(entry => entry.source)]) {
    mkdirSync(dirname(join(root, source)), { recursive: true });
    cpSync(join(repository, source), join(root, source));
  }
});
afterEach(() => rmSync(root, { recursive: true, force: true }));

test('all shipped resources have reproducible digests across checkouts', () => {
  const pack = readPack(root);
  for (const resource of pack.resources.values()) {
    assert.equal(resource.hash, createHash('sha256').update(resource.source).digest('hex'));
  }
  const skill = join(root, 'plugin/skill/reduction-evidence/SKILL.md');
  writeFileSync(skill, readFileSync(skill, 'utf8').replace(/\r?\n/g, '\r\n'));
  assert.deepEqual(readPack(root), pack);
  generate(root, join(root, 'build'));
  const module = readFileSync(join(root, 'build/PackagedPrompts.kt'), 'utf8');
  for (const name of ['chat','assistant-dialogue','consult','report','question-wording']) {
    const resource = pack.resources.get('workflow/'+name);
    const source = readFileSync(join(root,workflowSource(name)),'utf8');
    assert.equal(resource.source, source, name);
    assert.equal(resource.configPath, 'workflow/prompts/'+name+'.txt');
    const entry = module.split('\n').find(line => line.includes('PromptResource("workflow/'+name+'"'));
    assert.ok(entry?.includes(JSON.stringify(source).replaceAll('$', '\\$')), name);
  }
  assert.ok(module.includes(pack.resources.get('skill/reduction-evidence').hash));
  assert.ok(!module.includes('skill/reduction-ledger'));
  assert.ok(!module.includes('run_agent'));
});

test('existing pack hashes and profiles remain unchanged while workflow definitions join the same catalog', () => {
  const manifest = JSON.parse(readFileSync(join(root,'plugin/skill/prompt-pack.json'),'utf8'));
  const pack = readPack(root);
  assert.deepEqual(pack.profiles,manifest.profiles);
  assert.deepEqual(pack.skills,manifest.skills.map(name=>'skill/'+name));
  for (const [kind,names] of [['prompt',manifest.prompts],['skill',manifest.skills]]) for (const name of names) {
    const id=kind==='prompt'?name:'skill/'+name;
    const path=kind==='prompt'?join(root,manifest.promptSources[name]):join(root,'plugin/skill',name,'SKILL.md');
    const previous=readFileSync(path,'utf8').replace(/\r\n?/g,'\n').trimEnd();
    assert.equal(pack.resources.get(id).source,previous);
    assert.equal(pack.resources.get(id).hash,createHash('sha256').update(previous).digest('hex'));
  }
  const plan=pack.resources.get('workflow/plan');
  assert.equal(plan.kind,'WORKFLOW');
  assert.equal(plan.source,readFileSync(join(root,workflowSource('plan')),'utf8'));
  assert.equal(plan.configPath,'workflow/prompts/plan.txt');
  assert.equal(pack.resources.has('workflow/windows-work'), false);
  assert.equal(pack.resources.has('workflow/windows-build'), false);
  const research=pack.resources.get('skill/alphaxiv-research');
  assert.equal(research.kind,'SKILL');
  assert.equal(research.source,readFileSync(join(root,'plugin/skill/alphaxiv-research/SKILL.md'),'utf8'));
  assert.equal(research.configPath,'workflow/skills/alphaxiv-research/SKILL.md');
  assert(!pack.skills.includes(research.id),'Reading a Chief resource must not expand Staff-selectable skills');
});
test('each selectable product skill binds its own packaged source without changing Staff selection', () => {
  const catalog = JSON.parse(readFileSync(join(repository,'plugin/standard/ui/resources/plugins/skill-catalog.json'),'utf8'));
  const pack = readPack(root);
  const manifest = JSON.parse(readFileSync(join(root,'plugin/skill/prompt-pack.json'),'utf8'));
  assert.deepEqual(catalog.map(item=>item.id).sort(), [...manifest.featureSkills].sort());
  for (const item of catalog) {
    const resource = pack.resources.get(item.resource);
    assert.equal(item.resource, 'skill/'+item.id);
    assert.equal(resource.kind, 'SKILL');
    assert.equal(resource.source, readFileSync(join(root,'plugin/skill',item.id,'SKILL.md'),'utf8').replace(/\r\n?/g,'\n').trimEnd());
    assert(!pack.skills.includes(resource.id));
  }
  delete manifest.featureSkills;
  writeFileSync(join(root,'plugin/skill/prompt-pack.json'), JSON.stringify(manifest));
  assert.deepEqual(readPack(root).skills, pack.skills);
});

test('a missing or empty part and invalid skill metadata fail before compilation', () => {
  const delivery = join(root, promptManifest().promptSources['team/delivery']);
  writeFileSync(delivery, ' \n');
  assert.throws(() => readPack(root), /Empty resource/);
  unlinkSync(delivery);
  assert.throws(() => readPack(root), /delivery\.md/);
  writeFileSync(delivery, 'voice');
  writeFileSync(join(root, 'plugin/skill/reduction-evidence/SKILL.md'), 'missing frontmatter');
  assert.throws(() => readPack(root), /Invalid skill metadata/);
});
test('invalid role references, repeated IDs and traversal fail package validation', () => {
  const index = join(root, 'plugin/skill/prompt-pack.json');
  const manifest = JSON.parse(readFileSync(index, 'utf8'));
  manifest.profiles.staff.push('missing');
  writeFileSync(index, JSON.stringify(manifest));
  assert.throws(() => readPack(root), /Unknown prompt/);
  manifest.skills.push(manifest.skills[0]);
  writeFileSync(index, JSON.stringify(manifest));
  assert.throws(() => readPack(root), /Duplicate resource/);
  manifest.skills[0] = '../hidden';
  writeFileSync(index, JSON.stringify(manifest));
  assert.throws(() => readPack(root), /Invalid skill name/);
});
