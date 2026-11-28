const esbuild = require('esbuild');
const {randomUUID} = require('node:crypto');
const {mkdirSync, renameSync, rmSync, writeFileSync} = require('node:fs');
const path = require('node:path');

const outfile = path.join(__dirname, 'build', 'puppeteer.cjs');
const {outputFiles: [bundle]} = esbuild.buildSync({
  entryPoints: [require.resolve('puppeteer-core')],
  outfile,
  write: false,
  bundle: true,
  platform: 'node',
  format: 'cjs',
  target: 'node20',
  legalComments: 'inline',
});
mkdirSync(path.dirname(outfile), {recursive:true});
const pending = outfile + '.' + randomUUID() + '.tmp';
try {
  writeFileSync(pending, bundle.contents);
  renameSync(pending, outfile);
} finally {
  rmSync(pending, {force: true});
}
