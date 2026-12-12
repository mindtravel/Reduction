import {chromium} from 'playwright';
import {previewTaskActivity, resolveExecutablePath, startPreviewServer} from './preview-server.mjs';

export {previewTaskActivity};

async function createContext(browser, options) {
  return browser.newContext({
    viewport: options.viewport ?? {width:800, height:600},
    ...(options.deviceScaleFactor === undefined ? {} : {deviceScaleFactor:options.deviceScaleFactor}),
    ...(options.isMobile === undefined ? {} : {isMobile:options.isMobile}),
    ...(options.hasTouch === undefined ? {} : {hasTouch:options.hasTouch}),
  });
}

export async function openPreview({sourceAssets = false} = {}) {
  const server = await startPreviewServer({sourceAssets});
  const {origin} = server;
  const executablePath = resolveExecutablePath();
  let browser;
  try {
    browser = await chromium.launch({executablePath, headless:true, args:['--disable-dev-shm-usage']});
  } catch (error) {
    await server.close();
    throw error;
  }
  async function newPage(existingContext, options = {}) {
    let context = existingContext;
    let contextOptions = options;
    if (context && typeof context.newPage !== 'function') {
      contextOptions = context;
      context = undefined;
    }
    context ??= await createContext(browser, contextOptions);
    const page = await context.newPage();
    const errors = page.previewErrors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.on('response', response => {
      if (response.status() >= 400) errors.push(response.status() + ' ' + new URL(response.url()).pathname);
    });
    await page.route('**/*', route => {
      const url = new URL(route.request().url());
      const allowed = url.origin === origin || ['about:', 'data:', 'blob:'].includes(url.protocol);
      if (!allowed) errors.push('Unexpected external request to ' + url.origin);
      const action = allowed ? route.continue() : route.abort();
      action.catch(error => { if (!page.isClosed()) errors.push(error.message); });
    });
    return page;
  }
  return {origin, browser, newPage, assetMode:server.assetMode, async close() {
    try { await browser.close(); } finally { await server.close(); }
  }};
}
