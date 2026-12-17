import assert from 'node:assert/strict';
import {createRequire} from 'node:module';
import path from 'node:path';
import {currentAssets} from '../../../../../../dev/checks/support/browser/read-asset.mjs';

const assets = await currentAssets();
const require = createRequire(new URL('../../../../../../dev/checks/package.json', import.meta.url));
const origin = 'http://card.test';
const editorModules = new Set([
  'js/features/cards/html-fields.js', 'js/features/cards/card-block-html.js',
  'js/features/cards/card-block-merge.js', 'js/features/cards/card-block-notice.js',
  'js/features/cards/caret-navigation.js', 'js/features/cards/text-format.js',
  'js/features/cards/privacy-controls.js', 'js/features/cards/table-selection.js',
  'js/features/cards/image-edit.js', 'js/features/cards/image-paste.js', 'js/features/cards/attachment-insertion.js',
  'js/components/html/source.js', 'js/core/bridge.js', 'js/core/bridge-contract.js', 'js/core/pictures.js',
  'js/components/html/copy-targets.js',
  'js/features/cards/slide-format.js', 'js/features/cards/card-lifecycle.js', 'js/ui/folder-row-decorations.js', 'js/features/cards/merge.js',
  'js/core/card-media.js', 'js/features/cards/multilingual-pdf/pdf-card-protocol.js',
  'js/features/cards/multilingual-pdf/pdf-layout-blocks.js', 'js/features/cards/card-write.js',
  'js/features/cards/card-write-queue.js', 'js/features/cards/card-write-contract.js',
  'js/core/host-payload.js', 'js/core/settings-defaults.js', 'js/core/settings-template.js',
]);

function browserPath() {
  if (process.env.CHROME_PATH || process.env.REDUCTION_TEST_BROWSER) return process.env.CHROME_PATH || process.env.REDUCTION_TEST_BROWSER;
  if (process.platform === 'win32') return path.join(process.env['ProgramFiles(x86)'] || 'C:/Program Files (x86)', 'Microsoft/Edge/Application/msedge.exe');
  if (process.platform === 'darwin') return '/Applications/Google Chrome.app/Contents/MacOS/Google Chrome';
  return '/usr/bin/google-chrome';
}

/** Serve only the plugin and sanitizer. Editing tests opt in to the production editor's explicit import graph. */
export async function withCardPage(run, {browser, editor = false, reader = false, nativeOrigin} = {}) {
  const pageOrigin = nativeOrigin || origin;
  const owned = !browser;
  browser ??= await require('puppeteer-core').launch({
    executablePath:browserPath(), headless:true, args:['--disable-dev-shm-usage', '--unsafely-treat-insecure-origin-as-secure=' + origin],
  });
  try {
    const page = await browser.newPage();
    try {
      const errors = [];
      page.on('pageerror', error => errors.push(error.message));
      await page.setRequestInterception(true);
      page.on('request', async request => {
        try {
          const url = new URL(request.url());
          if (['about:', 'data:', 'blob:'].includes(url.protocol)) return await request.continue();
          if (nativeOrigin && url.origin === nativeOrigin && url.pathname === '/copy') return await request.continue();
          if (url.origin !== pageOrigin) throw Error('Unexpected origin: ' + url.origin);
          if (url.pathname === '/') return await request.respond({contentType:'text/html; charset=utf-8',
            body:'<!doctype html><meta charset=utf-8><main></main><script src="/purify.min.js"></script>'});
          if (url.pathname === '/favicon.ico') return await request.respond({status:204});
          let file = url.pathname.slice(1);
          if (file === 'purify.min.js') file = 'vendor/purify.min.js';
          else if (!/^plugins\/card\/[\w-]+\.js$/.test(file) && !(editor && editorModules.has(file)) &&
            !(reader && ['js/components/html/index.js','js/features/cards/source-markdown-reader.js','js/core/text-size.js',
              'js/features/cards/card-presentation.js','css/markdown.css','css/text-field.css','vendor/katex/katex.min.css'].includes(file)) &&
            !(reader && /^vendor\/katex\/fonts\/[\w.-]+\.woff2$/.test(file))) {
            throw Error('Unexpected host dependency: ' + url.pathname);
          }
          await request.respond({contentType:file.endsWith('.woff2') ? 'font/woff2' : (file.endsWith('.css') ? 'text/css' : 'text/javascript') + '; charset=utf-8', body:assets.get(file)});
        } catch (error) {
          errors.push(error.message);
          await request.abort().catch(() => {});
        }
      });
      await page.goto(pageOrigin);
      const result = await run(page);
      assert.deepEqual(errors, [], 'CARD should render without browser errors or unexpected requests');
      return result;
    } finally { await page.close(); }
  } finally { if (owned) await browser.close(); }
}
