import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import test from 'node:test';
import {repositoryRoot} from '../support/repository.cjs';
import {dependencyViolations, implementationSide, readProductionSources, sourceViolations} from './agent-tool-independence.mjs';

const agent = ':plugin:harness:superagent:runtime', tool = ':plugin:tool:search';
const contract = ':runtime:tool', host = ':app:desktop-host';
const sample = (owner, edges) => [{owner, configuration: 'runtimeClasspath', edges}];

test('the host can install both sides and both can depend on a common contract', () => {
  const edges = [[host, agent], [host, tool], [agent, contract], [tool, contract]];
  assert.deepEqual(dependencyViolations([agent, tool, host].flatMap(owner => sample(owner, edges))), []);
});
for (const [from, to] of [[agent, tool], [tool, agent], [':plugin:harness:superagent:runtime', ':plugin:standard:cards:tools']]) {
  test('reject direct and mediated dependency from ' + from + ' to ' + to, () => {
    for (const chain of [[from, to], [from, ':bridge', to]]) {
      const edges = chain.slice(1).map((end, i) => [chain[i], end]);
      assert.deepEqual(dependencyViolations(sample(from, edges)), [{configuration: 'runtimeClasspath', path: chain}]);
    }
  });
}
test('each selected configuration is checked separately, including cycles', () => {
  const left = sample(agent, [[agent, ':bridge'], [':bridge', agent]]);
  const unrelated = [{owner: agent, configuration: 'compileClasspath', edges: [[':bridge', tool]]}];
  assert.deepEqual(dependencyViolations([...left, ...unrelated]), []);
});

test('a contract cannot introduce settings storage or application composition transitively', () => {
  for (const owner of [agent, tool, ':plugin:standard:cards:tools']) {
    for (const implementation of [':plugin:standard:settings', host]) {
      const edges = [[owner, contract], [contract, implementation]];
      assert.deepEqual(dependencyViolations(sample(owner, edges)), [
        {configuration: 'runtimeClasspath', path: [owner, contract, implementation]}
      ]);
    }
  }
});
test('tool providers cannot import each other, even through a shared intermediary', () => {
  const other = ':plugin:tool:workspace';
  assert.deepEqual(dependencyViolations(sample(tool, [[tool, contract], [contract, other]]))[0].path,
    [tool, contract, other]);
});

test('tools can be used by chat while their registry has no dependency on chat', () => {
  const chat = ':runtime:chat', middle = ':runtime:bridge';
  assert.deepEqual(dependencyViolations(sample(chat, [[chat, contract]])), []);
  assert.deepEqual(dependencyViolations(sample(contract, [[contract, middle], [middle, chat]])), [
    {configuration: 'runtimeClasspath', path: [contract, middle, chat]}
  ]);
});
test('actual package owner catches aliases, star imports and fully qualified cross-boundary types', () => {
  const sources = [
    {owner:agent, file:'policy.kt', code:'package sample.plan\nclass Policy'},
    {owner:tool, file:'lookup.kt', code:'package sample.lookup\nclass Lookup'},
  ];
  for (const [owner, code, target] of [[agent,'import sample.lookup.Lookup as Find',tool],
    [tool,'import sample.plan.*',agent], [tool,'val policy: sample.plan.Policy',agent]]) {
    const rows = [...sources, {owner, file:'edge.kt', code}];
    assert.deepEqual(sourceViolations(rows).map(({from, to}) => [from,to]), [[owner,target]]);
  }
  const use = 'import sample.lookup.Lookup';
  assert.equal(sourceViolations([...sources,{owner:host,file:'app/desktop-host/src/host/Assembly.kt',code:use}]).length,0);
  assert.equal(sourceViolations([...sources,{owner:host,file:'app/desktop-host/src/superagent/Binding.kt',code:use}]).length,1);
});

test('current production sources keep Agent and Tool implementations separate', () => {
  const root = repositoryRoot(import.meta.url);
  const rows = readProductionSources(root);
  const owners = new Set(rows.map(row => row.owner));
  for (const expected of [agent, tool, ':plugin:harness:superagent:runtime', ':plugin:standard:cards:tools']) assert(owners.has(expected), expected);
  const issues = sourceViolations(rows);
  if (process.env.REDUCTION_INDEPENDENCE_EVIDENCE)
    fs.writeFileSync(path.join(process.env.REDUCTION_INDEPENDENCE_EVIDENCE, 'source-edges.json'), JSON.stringify(issues,null,2)+'\n');
  assert.equal(issues.length, 0, issues.slice(0,20).map(e => e.file+':'+e.line+' '+e.from+' -> '+e.to+' '+e.symbol).join('\n'));
});
if (process.env.REDUCTION_AGENT_TOOL_GRAPH) {
  test('actual resolved Gradle production classpaths contain no Agent/Tool implementation path', () => {
    const graph = JSON.parse(fs.readFileSync(process.env.REDUCTION_AGENT_TOOL_GRAPH, 'utf8'));
    const implementations = new Set(readProductionSources(repositoryRoot(import.meta.url))
      .map(row => row.owner).filter(implementationSide));
    assert(implementations.has(tool) && implementations.has(agent));
    implementations.add(contract);
    for (const owner of implementations) {
      for (const name of ['compileClasspath','runtimeClasspath'])
        assert(graph.some(row => row.owner === owner && row.configuration === name), owner+' '+name);
    }
    const issues = dependencyViolations(graph);
    assert.equal(issues.length,0,issues.map(v => v.configuration+' '+v.path.join(' -> ')).join('\n'));
    console.log('Resolved Agent/Tool checks across '+new Set(graph.filter(r=>implementationSide(r.owner)).map(r=>r.owner)).size+' modules');
  });
}
