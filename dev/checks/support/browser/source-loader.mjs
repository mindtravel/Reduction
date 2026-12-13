import {readFile} from 'node:fs/promises';

const prefix = 'reduction-src:///';
const root = new URL('../../../../', import.meta.url);
const vmRoot = new URL('dev/checks/support/browser/.source/', root);
let sources;

async function layout() {
  if (!sources) {
    const manifest = JSON.parse(await readFile(new URL('dev/build/web-layout.json', root), 'utf8'));
    sources = new Map(manifest.assets.map(({url, source}) => [url, source]));
  }
  return sources;
}

function packaged(url) {
  return url.startsWith(vmRoot.href) ? prefix + url.slice(vmRoot.href.length) : null;
}

export async function resolve(specifier, context, nextResolve) {
  const parent = context.parentURL;
  if (specifier.startsWith(prefix)) {
    return {url: new URL(specifier).href, shortCircuit: true};
  }
  if (specifier.startsWith('file:')) {
    const target = packaged(new URL(specifier).href);
    if (target) return {url: target, shortCircuit: true};
  }
  if (parent?.startsWith(prefix) || parent?.startsWith(vmRoot.href)) {
    if (specifier.startsWith('.') || specifier.startsWith('/')) {
      const target = packaged(new URL(specifier, parent).href);
      if (target) return {url: target, shortCircuit: true};
    }
  }
  return nextResolve(specifier, context);
}

export async function load(url, context, nextLoad) {
  if (!url.startsWith(prefix)) return nextLoad(url, context);
  const name = new URL(url).pathname.replace(/^\/+/, '');
  const source = (await layout()).get(name);
  if (!source) throw new Error('No current source for packaged asset: ' + name);
  return {format: 'module', source: await readFile(new URL(source, root)), shortCircuit: true};
}
