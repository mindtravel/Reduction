const assert = require('node:assert/strict');
const { mkdtemp, writeFile, rm } = require('node:fs/promises');
const os = require('node:os');
const path = require('node:path');

// Chromium reads real files through the browser's drag data store. Only the final host calls are captured.
module.exports = async function verifyMarkdownDrop(page) {
  const folder = await mkdtemp(path.join(os.tmpdir(), 'reduction-md-drop-'));
  const cdp = await page.context().newCDPSession(page);
  const first = '\uFEFF# First\r\n\r\n*正文* <sample>';
  const second = '## Second\nline two';
  const firstPath = path.join(folder, 'first.MD');
  const secondPath = path.join(folder, 'second.markdown');
  const picturePath = path.join(folder, 'pixel.png');
  const picture = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAE0lEQVR4nGMM7bjLAANMcBZeDgBW0AHC4KytUgAAAABJRU5ErkJggg==', 'base64');
  const firstFile = {name:'first.MD',mediaType:'text/markdown',base64:Buffer.from(first,'utf8').toString('base64')};
  const secondFile = {name:'second.markdown',mediaType:'text/markdown',base64:Buffer.from(second,'utf8').toString('base64')};
  const pictureFile = {name:'pixel.png',mediaType:'image/png',base64:picture.toString('base64')};
  try {
    await Promise.all([
      writeFile(firstPath, first), writeFile(secondPath, second),
      writeFile(picturePath, picture)
    ]);
    await page.evaluate(async () => {
      const ui = await import('./js/ui/ui.js');
      ui.showTextMode();
      window.dropCalls = [];
      window.acceptDropMessage = true;
      const original = window.Android;
      window.Android = new Proxy({}, {get(_, key) {
        if (key === 'submitText' || key === 'submitPictures' || key === 'submitVoice') return (...args) => {
          window.dropCalls.push([key, ...args]); return window.acceptDropMessage;
        };
        return original?.[key];
      }});
    });
    const input = page.locator('#textInput');
    const send = page.locator('#sendBtn');
    const names = page.locator('#pictureStrip .attachment-name');
    await input.fill('keep this draft');
    async function drop(files) {
      const box = await input.boundingBox();
      const at = {x: box.x + box.width/2, y: box.y + box.height/2, data: {items: [], files, dragOperationsMask: 1}};
      for (const type of ['dragEnter','dragOver','drop']) await cdp.send('Input.dispatchDragEvent',{type,...at});
      await page.waitForFunction(() => document.querySelector('#pictureStrip .attachment-name') || window.dropCalls.length);
    }
    await drop([firstPath, secondPath, picturePath]);
    assert.deepEqual(await page.evaluate(() => window.dropCalls), [], 'dropping files submitted a message');
    await page.waitForFunction(() => document.querySelectorAll('#pictureStrip button').length === 3);
    assert.equal(await input.inputValue(), 'keep this draft');
    assert.deepEqual(await names.allTextContents(), ['first.MD', 'second.markdown']);
    await page.locator('#pictureStrip button').nth(1).click();
    await page.evaluate(() => {window.acceptDropMessage=false;});
    await send.click();
    assert.equal(await input.inputValue(), 'keep this draft');
    assert.equal(await page.locator('#pictureStrip button').count(), 2);
    await page.evaluate(() => {window.acceptDropMessage=true;});
    await send.click();
    const calls = await page.evaluate(() => window.dropCalls);
    assert.equal(calls.length, 2);
    assert.deepEqual(calls[0], calls[1]);
    assert.equal(calls[1][0], 'submitPictures');
    assert.equal(calls[1][1], 'keep this draft');
    const payload = JSON.parse(calls[1][2]);
    assert.deepEqual(payload[0], firstFile);
    assert.equal(payload.length, 2);
    assert.deepEqual(payload[1], pictureFile);
    assert.deepEqual(Buffer.from(payload[0].base64,'base64'),Buffer.from(first,'utf8'));
    assert.deepEqual(Buffer.from(payload[1].base64,'base64'),picture);
    assert.equal(await input.inputValue(), '');
    assert.equal(await page.locator('#pictureStrip button').count(), 0);
    await drop([secondPath]);
    await names.first().waitFor();
    assert.equal(await send.isEnabled(), true);
    await send.click();
    const last = await page.evaluate(() => window.dropCalls.at(-1));
    assert.equal(last[1], '');
    assert.deepEqual(JSON.parse(last[2]), [secondFile]);
    assert.deepEqual(Buffer.from(JSON.parse(last[2])[0].base64,'base64'),Buffer.from(second,'utf8'));
    await drop([firstPath,picturePath]);
    await page.waitForFunction(() => document.querySelectorAll('#pictureStrip button').length === 2);
    await input.fill('typed draft stays separate');
    const submission = await page.evaluate(async () => {
      const {state} = await import('./js/core/state.js');
      window.voiceCapture = crypto.randomUUID();
      window.voiceSubmission = crypto.randomUUID();
      state.recId = window.voiceCapture;
      window.dropCalls = [];
      window.acceptDropMessage = false;
      window.Native.onCaptureText(window.voiceCapture,window.voiceSubmission,'识别出的文字');
      return window.voiceSubmission;
    });
    assert.equal(await page.locator('#pictureStrip button').count(),2);
    assert.equal(await input.inputValue(),'typed draft stays separate');
    await page.evaluate(() => {
      window.acceptDropMessage = true;
      window.Native.onCaptureText(window.voiceCapture,window.voiceSubmission,'识别出的文字');
      window.Native.onCaptureText(window.voiceCapture,window.voiceSubmission,'识别出的文字');
    });
    const voiceCalls = await page.evaluate(() => window.dropCalls);
    assert.equal(voiceCalls.length,2,'a repeated committed transcript resubmitted the message');
    assert.deepEqual(voiceCalls[0],voiceCalls[1]);
    assert.deepEqual(voiceCalls[1].slice(0,3),['submitVoice',submission,'识别出的文字']);
    const voiceAttachments = JSON.parse(voiceCalls[1][3]);
    assert.deepEqual(voiceAttachments,[firstFile,pictureFile]);
    assert.deepEqual(Buffer.from(voiceAttachments[0].base64,'base64'),Buffer.from(first,'utf8'));
    assert.deepEqual(Buffer.from(voiceAttachments[1].base64,'base64'),picture);
    assert.equal(await page.locator('#pictureStrip button').count(),0);
    assert.equal(await input.inputValue(),'typed draft stays separate');
    console.log('PASS Markdown drop and captured voice share complete attachment submission, rejection retention, and idempotent transcript delivery');
  } finally {
    await cdp.detach();
    await rm(folder, {recursive:true,force:true});
  }
};
