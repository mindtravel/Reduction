import puppeteer from 'puppeteer-core';
import {previewTaskActivity, resolveExecutablePath, startPreviewServer} from './preview-server.mjs';

export {previewTaskActivity};

export async function openPreview({sourceAssets = false} = {}) {
  const server = await startPreviewServer({sourceAssets});
  const {origin} = server;
  const executablePath = resolveExecutablePath();
  let browser;
  try {
    browser = await puppeteer.launch({executablePath, headless:true, args:['--disable-dev-shm-usage']});
  } catch (error) {
    await server.close();
    throw error;
  }
  async function newPage(existingContext) {
    const context = existingContext ?? await browser.createBrowserContext();
    const page = await context.newPage();
    const errors = page.previewErrors = [];
    page.on('pageerror', error => errors.push(error.message));
    page.on('response', response => {
      if (response.status() >= 400) errors.push(response.status() + ' ' + new URL(response.url()).pathname);
    });
    await page.setRequestInterception(true);
    page.on('request', request => {
      const url = new URL(request.url());
      const allowed = url.origin === origin || ['about:', 'data:', 'blob:'].includes(url.protocol);
      if (!allowed) errors.push('Unexpected external request to ' + url.origin);
      const action = allowed ? request.continue() : request.abort();
      action.catch(error => { if (!page.isClosed()) errors.push(error.message); });
    });
    return page;
  }
  return {origin, browser, newPage, assetMode:server.assetMode, async close() {
    try { await browser.close(); } finally { await server.close(); }
  }};
}
