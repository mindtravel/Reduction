import assert from 'node:assert/strict';

export async function describeDocument(page) {
  let timeout;
  try {
    return await Promise.race([page.evaluate(() => {
      const card = document.querySelector('#cardBody iframe');
      return {url: location.href, origin: performance.timeOrigin, document: document.readyState,
        cardId: card?.cardName ?? null, cardReady: card?.cardReady ?? null,
        cardDocument: card?.contentDocument?.readyState ?? null,
        loadEventEnd: performance.getEntriesByType('navigation')[0]?.loadEventEnd};
    }), new Promise((_, reject) => { timeout = setTimeout(() => reject(Error('DOM probe timed out')), 1000); })]);
  } catch (error) {
    return {url: page.url(), closed: page.isClosed(), unavailable: error.message};
  } finally {
    clearTimeout(timeout);
  }
}

// Let Puppeteer follow the main frame if Chromium swaps targets. An empty lifecycle
// list waits for navigation and its response without waiting for embedded PDF/media frames.
export async function navigateDocument(page, url) {
  // A new document aborts the old page's requests; Puppeteer does not report every such
  // abort, so the tracker would keep listing them as pending. Whoever owns the tracker
  // can reset it through this hook before the navigation starts.
  page._reductionBeforeNavigate?.();
  const previous = await page.evaluate(() => performance.timeOrigin);
  let phase = 'main-frame navigation response';
  try {
    const options = {waitUntil: []};
    const response = url === undefined ? await page.reload(options) : await page.goto(url, options);
    assert.ok(response && response.status() >= 200 && response.status() < 400,
      'Expected the main document HTTP response, got ' + response?.status());
    phase = 'new main document';
    await page.waitForFunction(before => performance.timeOrigin !== before && document.body !== null,
      {polling: 50}, previous);
  } catch (error) {
    throw Error(phase + ' failed for ' + (url ?? page.url()) + ' after ' + previous + ' — ' +
      JSON.stringify(await describeDocument(page)) + ' — ' + error.message, {cause: error});
  }
}
