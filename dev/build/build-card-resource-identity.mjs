import assert from 'node:assert/strict';
import {readFile, writeFile} from 'node:fs/promises';

const source = new URL('../../plugin/standard/cards/format/resources/com/mindtravel/reduction/plugin/standard/cards/format/card-resource-identity.json', import.meta.url);
const loopback = new URL('../../runtime/api/resources/network/loopback-hosts.properties', import.meta.url);
const target = new URL('../../plugin/standard/cards/ui/render/resource-address.js', import.meta.url);
const begin = '// BEGIN GENERATED CARD RESOURCE IDENTITY\n';
const end = '// END GENERATED CARD RESOURCE IDENTITY';
const definition = JSON.parse(await readFile(source, 'utf8'));
assert.equal(definition.schema, 1);
assert.equal(typeof definition.attachmentId, 'string');
assert(Array.isArray(definition.hosts) && definition.hosts.every(host => typeof host === 'string' && host.length));
const properties = Object.fromEntries((await readFile(loopback, 'utf8')).split(/\r?\n/)
  .map(line => line.trim()).filter(line => line && !line.startsWith('#'))
  .map(line => {
    const at = line.indexOf('=');
    assert(at > 0, 'Invalid loopback host property: ' + line);
    return [line.slice(0, at).trim(), line.slice(at + 1).trim()];
  }));
for (const key of ['name', 'ipv4', 'ipv6']) assert(properties[key], 'Missing loopback ' + key);
const hosts = [properties.name, properties.ipv4, '[' + properties.ipv6 + ']', ...definition.hosts];
const block = begin +
  'export const attachmentIdPattern = ' + JSON.stringify(definition.attachmentId) + ';\n' +
  'export const attachmentIdExpression = new RegExp("^(?:" + attachmentIdPattern + ")$");\n' +
  'export const resourceHosts = new Set(' + JSON.stringify(hosts) + ');\n' +
  end;
const current = await readFile(target, 'utf8');
const start = current.indexOf(begin);
const stop = current.indexOf(end, start);
assert(start >= 0 && stop >= 0, 'Missing generated CARD resource identity markers');
const output = current.slice(0, start) + block + current.slice(stop + end.length);
if (process.argv.includes('--check')) assert.equal(current, output, 'Generated CARD resource identity is stale');
else await writeFile(target, output);
