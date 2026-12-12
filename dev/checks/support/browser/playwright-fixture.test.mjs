import assert from 'node:assert/strict';
import test from 'node:test';
import {openPreview} from './playwright-fixture.mjs';

test('playwright fixture serves the preview, reads the title, and releases its port', async () => {
  const preview = await openPreview();
  const {origin} = preview;
  try {
    const page = await preview.newPage();
    await page.goto(origin, {waitUntil:'load'});
    assert.equal(await page.title(), 'Reduction');
    assert.deepEqual(page.previewErrors, []);
  } finally {
    await preview.close();
  }
  await assert.rejects(fetch(origin, {signal:AbortSignal.timeout(5000)}));
});
