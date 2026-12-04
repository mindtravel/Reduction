import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';

// Sample a painted row above the first message. This measures both paper rules after
// Chrome has positioned the gradient and keeps the test independent of its CSS stops.
async function paintedRuleRight(page, clip) {
  const png = await page.screenshot({clip, encoding:'base64'});
  const right = await page.evaluate(async bytes => {
    const image = new Image();
    image.src = 'data:image/png;base64,' + bytes;
    await image.decode();
    const canvas = document.createElement('canvas');
    canvas.width = image.width;
    canvas.height = 1;
    const context = canvas.getContext('2d');
    context.drawImage(image, 0, 0);
    const pixels = context.getImageData(0, 0, canvas.width, 1).data;
    const paper = pixels.slice(-4);
    for (let x = canvas.width - 2; x >= 0; x--) {
      if ([0, 1, 2].some(channel => Math.abs(pixels[x * 4 + channel] - paper[channel]) >= 25)) return x + 1;
    }
    return 0;
  }, png);
  assert(right > 0, 'The screenshot must show a vertical rule on the writing paper');
  return clip.x + right;
}

export async function verifyLetterSpacing(browser, origin, output) {
  const cases = [
    {name:'desktop-full', width:1920, height:1080, layout:'split', full:true},
    {name:'desktop-narrow-column', width:1920, height:1080, layout:'split', full:true, share:30},
    {name:'desktop-single', width:899, height:800, layout:'single'},
    {name:'phone', width:390, height:844, layout:'single', touch:true},
    {name:'phone-small', width:320, height:680, layout:'single', touch:true}
  ];
  const results = [];
  let page, touch;
  try {
    for (const view of cases) {
      if (!page || touch !== !!view.touch) {
        if (page) await page.close();
        page = await browser.newPage();
        touch = !!view.touch;
      }
      await page.bringToFront();
      await page.setViewport({width:view.width, height:view.height, deviceScaleFactor:1,
        isMobile:!!view.touch, hasTouch:!!view.touch});
      if (page.url() === 'about:blank') {
        await page.goto(origin, {waitUntil:'load'});
        if (!view.touch) await page.addStyleTag({url:origin + '/desktop.css'});
        await page.addScriptTag({url:origin + '/vendor/marked.umd.js'});
        await page.addScriptTag({url:origin + '/vendor/purify.min.js'});
        await page.addScriptTag({url:origin + '/js/components/html/markdown-renderer.js'});
      }
      const geometry = await page.evaluate(async view => {
        const ui = await import('/js/ui/ui.js');
        const root = document.documentElement, app = document.querySelector('.app');
        root.dataset.skin = 'handwritten_letter';
        root.classList.toggle('desktop-client', !view.touch);
        root.classList.toggle('panel-full', !!view.full);
        // The desktop now opens on the conversation alone; split views must ask for panes.
        ui.setPaneChoice(view.layout === 'split' ? 'split' : 'single');
        if (view.share) {
          app.style.setProperty('--stream-share', view.share + 'fr');
          app.style.setProperty('--card-share', (100 - view.share) + 'fr');
        }
        document.getElementById('splash')?.remove();
        ui.applyPanes();
        if (!ui.els.messages.childElementCount) {
          ui.appendMessage('user', '请把这段文字写在信纸上。');
          ui.appendMessage('assistant',
            '信纸上的第一行应与左侧竖线保持间距。\n\n' + '收窄窗口后，这一段自动折行，正文仍应完整可读。'.repeat(6));
        }
        await document.fonts.ready;
        const paper = ui.els.messages, bounds = paper.getBoundingClientRect();
        const bubble = paper.querySelector('.assistant .bubble');
        const lines = [...bubble.querySelectorAll('p')].flatMap(paragraph => {
          const text = document.createRange();
          text.selectNodeContents(paragraph.firstChild);
          return [...text.getClientRects()];
        });
        return {layout:ui.effectivePaneLayout(), paperLeft:bounds.left, paperWidth:bounds.width,
          bubbleLeft:bubble.getBoundingClientRect().left, textLeft:Math.min(...lines.map(line=>line.left)),
          lines:lines.length, fontSize:parseFloat(getComputedStyle(bubble).fontSize),
          overflow:paper.scrollWidth - paper.clientWidth,
          clip:{x:Math.ceil(bounds.left), y:Math.ceil(bounds.top) + 4,
                width:Math.min(110, Math.floor(bounds.width) - 1), height:1}};
      }, view);
      const {clip, ...measured} = geometry;
      const ruleRight = await paintedRuleRight(page, clip);
      const screenshot = 'letter-spacing-' + view.name + '.png';
      await page.screenshot({path:path.join(output, screenshot)});
      const bubbleGap = measured.bubbleLeft - ruleRight, textGap = measured.textLeft - ruleRight;
      const paperRule = ruleRight - measured.paperLeft;
      // Changing the desktop divider must bring the ruling inward without a window resize.
      const resized = !view.share || (measured.paperWidth < results[0].paperWidth && paperRule < results[0].paperRule - 1);
      const passed = resized && measured.layout === view.layout && measured.lines > 2 && measured.overflow <= 1 &&
        bubbleGap >= measured.fontSize * .75 - 1 && textGap >= measured.fontSize - 1;
      const row = {name:view.name, ...measured, ruleRight, paperRule, bubbleGap, textGap, screenshot, passed};
      results.push(row);
      console.log(`${passed ? 'PASS' : 'FAIL'} ${view.name}: paper=${measured.paperWidth}px, bubble gap=${bubbleGap}px, text gap=${textGap}px`);
    }
  } finally { if (page) await page.close(); }
  await fs.writeFile(path.join(output, 'letter-spacing.json'), JSON.stringify(results, null, 2) + '\n');
  assert.deepEqual(results.filter(row => !row.passed).map(row => row.name), [], 'Writing crosses or crowds the handwritten_letter margin');
}
