import { hostCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import {readFile} from 'node:fs/promises';
import {describeDocument, navigateDocument} from '../../support/browser/journey-navigation.mjs';

const note = '附件独卡 · <b>原文 & 空格</b>';
const code = '#include <vector>\n  int value = 42;\n';
// A self-contained WebM clip, containing a single 8 × 8 red VP8 keyframe.
const video = 'GkXfo59ChoEBQveBAULygQRC84EIQoKEd2VibUKHgQJChYECGFOAZ0CHFUmpZqYq17GDD0JARImIQGkAAAAAAABNgIdmaXh0dXJlV0GHZml4dHVyZRZUrmubrpnXgQFzxYEBg4EBhoVWX1ZQOOCGsIEIuoEIH0O2dbfngQCjsoEAAIDQAQCdASoIAAgAAoBCJaACdLoB+AADsAD+73bX/hVuGIZqv/vYL7sF92C/1sAA';
const original = (name, type, bytes) => ({name, type, base64:Buffer.from(bytes).toString('base64')});

async function fixtures(page) {
  const sample = await page.browser().newPage();
  try {
    await sample.setContent('<p>Single attachment PDF</p>');
    const pdf = await sample.pdf();
    const wav = await readFile(new URL('../../../../plugin/standard/voice/resources/android/raw/ack_done.wav', import.meta.url));
    const png = await sample.evaluate(() => {
      const canvas = document.createElement('canvas');
      canvas.width = canvas.height = 8;
      const brush = canvas.getContext('2d');
      brush.fillRect(0, 0, 4, 8);
      return canvas.toDataURL('image/png').split(',')[1];
    });
    return [
      original('田野笔记.txt', 'text/plain', note),
      original('sample.cpp', '', code),
      {name:'透明原图.png', type:'image/png', base64:png},
      original('原声.wav', 'audio/wav', wav),
      {name:'影像.webm', type:'video/webm', base64:video},
      original('单页.pdf', 'application/pdf', pdf),
      original('观测.md', 'text/markdown', '# 观测主题\n\n- **结果为六**\n'),
      original('原件.unknown', 'application/octet-stream', [0, 71, 255, 23])
    ];
  } finally { await sample.close(); }
}

// Exercise the same input change and iframe drop listeners used by the picker and the editor.
function insertFiles(files, beforeParagraph) {
  const transfer = new DataTransfer();
  for (const file of files) {
    const bytes = Uint8Array.from(atob(file.base64), value => value.charCodeAt(0));
    transfer.items.add(new File([bytes], file.name, {type:file.type}));
  }
  if (beforeParagraph) {
    const doc = document.querySelector('#cardBody iframe').contentDocument;
    const before = [...doc.body.children].find(el => el.textContent.includes(beforeParagraph));
    if (!before) throw Error('Drop target is missing');
    const field = before.getBoundingClientRect();
    doc.body.dispatchEvent(new DragEvent('drop', {bubbles:true, cancelable:true,
      dataTransfer:transfer, clientY:field.top + Math.min(1, field.height / 4)}));
  } else {
    const picker = document.getElementById('cardMediaInput');
    picker.files = transfer.files;
    picker.dispatchEvent(new Event('change', {bubbles:true}));
  }
}

function rendering(name, source, plain) {
  const doc = document.querySelector('#cardBody iframe')?.contentDocument;
  if (!doc?.body) return false;
  const visible = node => node?.checkVisibility({visibilityProperty:true}) && node.getBoundingClientRect().height > 0;
  const ext = name.split('.').pop();
  if (ext === 'txt') return [...doc.querySelectorAll('p')].some(p => visible(p) && p.innerText.includes(plain));
  if (ext === 'md') return visible(doc.querySelector('h1')) && doc.querySelector('li strong')?.textContent === '结果为六';
  if (ext === 'cpp') {
    const block = doc.querySelector('pre[data-card-source]');
    return visible(block) && block.dataset.cardSource === name && block.querySelector('code')?.textContent === source;
  }
  if (ext === 'pdf') {
    const reader = doc.querySelector('.card-inline-pdf');
    return visible(reader) && reader.querySelector('.pdf-text')?.textContent.replace(/\s+/g, '').includes('SingleattachmentPDF');
  }
  if (ext === 'unknown') {
    const link = doc.querySelector('a[data-attachment]');
    return visible(link) && link.textContent.includes(name) && link.download === name &&
      new URL(link.href).pathname.startsWith('/card-media/file/');
  }
  if (ext === 'png') {
    const image = doc.querySelector('img[data-attachment]');
    return visible(image) && image.complete && image.naturalWidth === 8 && image.naturalHeight === 8;
  }
  const player = doc.querySelector(ext === 'wav' ? 'audio' : 'video');
  return visible(player) && player.controls && player.readyState >= 1 && (ext === 'wav' || player.videoWidth === 8);
}

async function reopenCard(page, base, id) {
  await navigateDocument(page, base + '/?view=card&card=' + encodeURIComponent(id));
  try {
    await page.waitForFunction(expected => {
      const frame = document.querySelector('#cardBody iframe');
      return frame?.cardReady && frame.cardName === expected;
    }, {polling: 50}, id);
  } catch (error) {
    throw Error('Card frame did not open ' + id + ' — ' + JSON.stringify(await describeDocument(page)) +
      ' — ' + error.message, {cause: error});
  }
}

async function readVideoFrame(page) {
  const sample = await page.waitForFunction(() => {
    const doc = document.querySelector('#cardBody iframe').contentDocument;
    const player = doc.querySelector('video');
    if (player.error) throw Error(player.error.message || 'The video could not be decoded');
    if (player.seeking || !player.videoWidth || !player.videoHeight) return false;
    if (player.readyState < player.HAVE_CURRENT_DATA && !player.ended) return false;
    // This clip has a single keyframe. Its decoded pixels are available even while paused.
    const canvas = doc.createElement('canvas');
    canvas.width = player.videoWidth;
    canvas.height = player.videoHeight;
    const ctx = canvas.getContext('2d');
    ctx.drawImage(player, 0, 0);
    const center = [...ctx.getImageData(3, 3, 1, 1).data];
    // This opaque VP8 clip leaves the transparent canvas untouched until a decoded frame is drawable.
    return center[3] ? {width: canvas.width, height: canvas.height, center} : false;
  }, {polling: 50});
  try {
    const frame = await sample.jsonValue();
    assert.equal(frame.width, 8);
    assert.equal(frame.height, 8);
    const [red, green, blue, alpha] = frame.center;
    assert.ok(red > 180 && green < 70 && blue < 70 && alpha === 255,
      'The reopened video must decode the original red frame: ' + frame.center);
    return frame;
  } finally { await sample.dispose(); }
}

async function verifyVideoFrame(page) {
  await page.evaluate(() => {
    const player = document.querySelector('#cardBody iframe').contentDocument.querySelector('video');
    if (!player.ended && player.readyState < player.HAVE_CURRENT_DATA) {
      player.preload = 'auto';
      player.load();
    }
  });
  const first = await readVideoFrame(page);
  // Seek the short, paused fixture to EOF so both sampling paths work without a playback promise.
  await page.evaluate(() => {
    const player = document.querySelector('#cardBody iframe').contentDocument.querySelector('video');
    player.currentTime = player.duration;
  });
  await page.waitForFunction(() => {
    const player = document.querySelector('#cardBody iframe').contentDocument.querySelector('video');
    return player.ended && !player.seeking && player.currentTime === player.duration;
  }, {polling: 50});
  const ended = await readVideoFrame(page);
  assert.deepEqual(ended, first, 'The one-frame clip must retain its original pixels at EOF');
  return {...first, endedCenter: ended.center};
}

export async function verifyAttachmentCards({page, host}) {
  const files = await fixtures(page);
  const prefix = '附件验收-' + randomUUID().slice(0, 8);
  const names = [];
  let videoFrame;
  for (const file of files) {
    const cardName = prefix + '/' + file.name;
    await page.evaluate(async name => {
      document.getElementById('tabCards').click();
      const cards = await import('/js/features/cards/cards.js');
      cards.newCard();
      document.getElementById('cardNameInput').value = name;
    }, cardName);
    await page.evaluate(insertFiles, [file]);
    let phase = 'save the attachment-only document';
    try {
      await page.waitForFunction(name => /media:/.test(window.Android.readCard(name) || ''), {}, cardName);
      const stored = await host.call('readCard', [cardName]);
      const {blocks, refs} = await page.evaluate(source => {
        const body = new DOMParser().parseFromString(source, 'text/html').body;
        return {blocks:body.children.length, refs:[...body.querySelectorAll('[data-attachment]')]
          .map(node => node.getAttribute('data-attachment').replace(/^media:/, ''))};
      }, stored);
      assert.equal(blocks, 1, 'The only authored block must be the attached file');
      assert.equal(new Set(refs).size, 1, 'One input must own one original');
      phase = 'read the original bytes';
      const id = refs[0];
      const response = await fetch(host.base + '/card-media/' + (id.includes('.') ? '' : 'file/') + id);
      assert.equal(response.status, 200);
      const hash = bytes => createHash('sha256').update(bytes).digest('hex');
      assert.equal(hash(Buffer.from(await response.arrayBuffer())), hash(Buffer.from(file.base64, 'base64')), 'Kept original changed');
      const idOfCard = await host.call('resolveCardLink', [cardName]);
      phase = 'open the target card in a new document';
      await reopenCard(page, host.base, idOfCard);
      phase = 'render the reopened card';
      await page.waitForFunction(rendering, {}, file.name, code, note);
      if (file.type === 'video/webm') {
        phase = 'decode the original video frame';
        videoFrame = await verifyVideoFrame(page);
      }
      if (!names.length) {
        const advertised = JSON.parse(await host.call('cardExportFormats', []));
        const shown = await page.$eval('#cardExport', menu => [...menu.options].filter(option => option.value)
          .map(option => ({format:option.value, label:option.text})));
        assert.deepEqual(shown, advertised, 'The CARD menu must show exactly the registered delivery routes');
      }
      names.push(file.name);
    } catch (error) { throw new Error(file.name + ' could not ' + phase + ': ' + error.message, {cause:error}); }
  }

  // Drop two files at one position; preserve the input order and the following authored block.
  const positioned = prefix + '/位置';
  assert(await hostCards(host).put(positioned, '', '<!doctype html><html><body><p>BEFORE</p><p>AFTER</p></body></html>'));
  const id = await host.call('resolveCardLink', [positioned]);
  await reopenCard(page, host.base, id);
  await page.waitForFunction(id => {
    const frame = document.querySelector('#cardBody iframe');
    return frame?.cardReady && frame.cardName === id && frame.contentDocument.body.innerText.includes('AFTER');
  }, {}, id);
  await page.evaluate(async () => (await import('/js/features/cards/cards.js')).editCard());
  await page.waitForFunction(() => document.querySelector('#cardBody iframe')?.boundForEditing);
  await page.evaluate(insertFiles, files.slice(0, 2), 'AFTER');
  await page.waitForFunction(name => {
    const html = window.Android.readCard(name);
    const doc = new DOMParser().parseFromString(html, 'text/html');
    const children = [...doc.body.children];
    return children.length === 4 && children[0].textContent === 'BEFORE' &&
      children[1].textContent.includes('田野笔记.txt') && children[2].textContent.includes('int value = 42;') &&
      children[3].textContent === 'AFTER';
  }, {}, positioned);
  return {singleAttachments:names, orderedDrop:true, videoFrame};
}
