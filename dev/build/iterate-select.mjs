// Choose the Gradle work for a set of changed files. The project graph is produced by
// iterate.gradle from the live Gradle model, so the project list and dependency edges are
// never kept in this file. This module stays free of Gradle so it can be unit tested with a
// fake graph (see dev/checks/dev/build/iterate-select.test.mjs).
import {readFileSync, writeFileSync} from 'node:fs';
import path from 'node:path';

const COMPILE_TASKS = [
  'compileKotlin', 'compileJava', 'compileTestKotlin', 'compileTestJava',
  'compileDebugKotlin', 'compileReleaseKotlin', 'compileDebugJavaWithJavac', 'compileReleaseJavaWithJavac',
];

/** Nearest registered project directory that contains the file, or null. */
export function projectForFile(file, projects) {
  const absolute = path.resolve(file);
  let nearest = null;
  for (const project of projects) {
    const directory = path.resolve(project.dir);
    if (absolute === directory || absolute.startsWith(directory + path.sep)) {
      if (!nearest || directory.length > path.resolve(nearest.dir).length) nearest = project;
    }
  }
  return nearest;
}

/** Select changed projects, every project that depends on them, and their tasks. */
export function select({root, files, projects, mode = 'test'}) {
  const known = new Map(projects.map(project => [project.path, {
    ...project,
    dir: path.resolve(root, project.dir),
    dependencies: project.dependencies || [],
    testTasks: project.testTasks || [],
    compileTasks: project.compileTasks || [],
  }]));
  const dependents = new Map();
  for (const project of known.values()) {
    for (const dependency of project.dependencies) {
      if (!dependents.has(dependency)) dependents.set(dependency, new Set());
      dependents.get(dependency).add(project.path);
    }
  }

  const changed = [];
  const unmapped = [];
  const changedProjects = new Set();
  for (const file of files) {
    const project = projectForFile(path.resolve(root, file), [...known.values()]);
    if (!project) { unmapped.push(file); continue; }
    changed.push({file, project: project.path});
    changedProjects.add(project.path);
  }

  const selected = new Set(changedProjects);
  const dependentsOfChanged = new Set();
  const queue = [...changedProjects];
  while (queue.length > 0) {
    const current = queue.shift();
    for (const dependent of dependents.get(current) || []) {
      if (selected.has(dependent)) continue;
      selected.add(dependent);
      dependentsOfChanged.add(dependent);
      queue.push(dependent);
    }
  }

  const tasks = [];
  const skipped = [];
  for (const projectPath of [...selected].sort()) {
    const project = known.get(projectPath);
    if (mode === 'compile') {
      const names = COMPILE_TASKS.filter(name => project.compileTasks.includes(name));
      if (names.length === 0) skipped.push(projectPath);
      for (const name of names) tasks.push(`${projectPath}:${name}`);
    } else if (project.testTasks.includes('test')) {
      tasks.push(`${projectPath}:test`);
    } else if (project.testTasks.includes('jvmTest')) {
      tasks.push(`${projectPath}:jvmTest`);
    } else {
      skipped.push(projectPath);
    }
  }

  return {
    root,
    mode,
    files,
    changed,
    changedProjects: [...changedProjects].sort(),
    dependents: [...dependentsOfChanged].sort(),
    projects: [...selected].sort(),
    tasks,
    skipped,
    unmapped,
  };
}

function argument(name) {
  const index = process.argv.indexOf(name);
  return index === -1 ? undefined : process.argv[index + 1];
}

function main() {
  const graphPath = argument('--graph');
  const filesPath = argument('--files');
  const planPath = argument('--plan');
  if (!graphPath || !filesPath || !planPath) {
    console.error('usage: iterate-select.mjs --graph GRAPH --files FILES --mode test|compile --plan PLAN');
    process.exit(2);
  }
  const graph = JSON.parse(readFileSync(graphPath, 'utf8'));
  const files = readFileSync(filesPath, 'utf8').split('\n').filter(Boolean);
  const plan = select({root: graph.root, files, projects: graph.projects, mode: argument('--mode') || 'test'});
  writeFileSync(planPath, JSON.stringify(plan, null, 2) + '\n');

  if (process.argv.includes('--quiet')) return;
  for (const {file, project} of plan.changed) console.log(`iterate: ${file} -> ${project}`);
  for (const project of plan.dependents) console.log(`iterate: dependent ${project}`);
  if (plan.skipped.length > 0) console.log(`iterate: no ${plan.mode} task in ${plan.skipped.join(', ')}`);
  if (plan.unmapped.length > 0) console.log(`iterate: outside any Gradle project: ${plan.unmapped.join(', ')}`);
  console.log(plan.tasks.length === 0 ? 'iterate: no Gradle tasks selected' :
    `iterate: tasks ${plan.tasks.join(' ')}`);
}

if (import.meta.url === `file://${process.argv[1]}`) main();
