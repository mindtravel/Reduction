import assert from 'node:assert/strict';

// Exercise the real CARD frame on an isolated desktop host. No translation service is needed.
export async function verifyPdfEditingGeometry(browser, host) {
  const fixture = await browser.newPage();
  const attachments = new Map();
  try {
    await fixture.setContent('<p>First page</p><p style="break-before:page">Second page</p>');
    const pdf = Buffer.from(await fixture.pdf()).toString('base64');
    await fixture.goto(host + '/?capture=1', {waitUntil:'domcontentloaded'});
    for (const width of [1180,390]) {
      const attachment = await fixture.evaluate(bytes => window.Android.stageCardAttachment('geometry.pdf','application/pdf',bytes), pdf);
      assert.match(attachment,/^[0-9a-f]{32}$/);
      attachments.set(width,attachment);
      const name = '测试/PDF 逐像素定位 ' + width;
      await fixture.evaluate((name,id)=>{
        const paragraphs = Array.from({length:22},(_,i)=>'<p>实验段落 '+i+'</p>').join('');
        const source = '<html><body>'+paragraphs+'<p id="probe">编辑定位</p>'+
          '<section data-pdf-group="test"><p data-pdf-version><a data-attachment="media:'+id+'">原文</a></p></section></body></html>';
        const write = {scope:window.Android.cardWriteScope(), operationId:crypto.randomUUID(), action:'create', path:name, content:source};
        if (JSON.parse(window.Android.submitCardWrite(JSON.stringify(write))).status !== 'created') throw Error('测试卡片写入失败');
      },name,attachment);
    }
  } finally {
    await fixture.close();
  }
  for (const width of [1180,390]) {
    const page = await browser.newPage();
    try {
      await page.setViewport({width,height:840});
      const name = '测试/PDF 逐像素定位 ' + width;
      await page.evaluateOnNewDocument(id => {
        const fetchFile = window.fetch.bind(window);
        let resume;
        const gate = new Promise(resolve => { resume = resolve; });
        window.releaseTestPdf = resume;
        window.testPdfRequests = 0;
        window.fetch = async (url, options) => {
          if (String(url).endsWith('/card-media/file/'+id)) {
            window.testPdfRequests++;
            await gate;
          }
          return fetchFile(url,options);
        };
      },attachments.get(width));
      await page.goto(host+'/?capture=1&view=card&card='+encodeURIComponent(name),{waitUntil:'domcontentloaded'});
      await page.waitForFunction(name => {
        const frame = document.querySelector('#cardBody iframe');
        return frame?.cardReady && frame.cardName === name && frame.contentDocument.querySelector('#probe');
      },{},name);
      const element = await page.$('#cardBody iframe');
      const frame = await element.contentFrame();
      await frame.waitForSelector('.card-inline-pdf');
      await frame.evaluate(()=>{
        document.dispatchEvent(new Event('wheel',{bubbles:true}));
        document.querySelector('#probe').scrollIntoView();
        document.scrollingElement.scrollTop -= 70;
      });
      await page.evaluate(()=>new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve))));
      await page.evaluate(()=>{
        const frame = document.querySelector('#cardBody iframe');
        const doc = frame.contentDocument;
        window.pdfGeometrySamples = [];
        function sample() {
          const view = frame.getBoundingClientRect();
          const text = doc.querySelector('#probe').getBoundingClientRect();
          const pdf = doc.querySelector('.card-inline-pdf').getBoundingClientRect();
          window.pdfGeometrySamples.push([view.x+text.x,view.y+text.y,view.x+pdf.x,view.y+pdf.y,
            view.y+pdf.bottom,doc.scrollingElement.scrollTop,frame===document.querySelector('#cardBody iframe')]);
          if (!window.finishPdfGeometry) requestAnimationFrame(sample);
        }
        sample();
      });
      await frame.click('#probe [data-reduction-field]');
      await page.keyboard.type(' X');
      assert.ok(await page.evaluate(()=>window.testPdfRequests>0),'Expected a pending PDF fetch');
      await page.evaluate(()=>window.releaseTestPdf());
      await frame.waitForSelector('.pdf-text span');
      await page.waitForFunction(name=>window.Android.readCard(name).includes('X'),{},name);
      const samples = await page.evaluate(()=>{window.finishPdfGeometry=true;return window.pdfGeometrySamples;});
      assert.ok(samples.length>1);
      assert.equal(samples[0].at(-1),true);
      for (const sample of samples) assert.deepEqual(sample,samples[0], 'Geometry changed at width '+width);
      const scroll = ()=>frame.evaluate(()=>document.scrollingElement.scrollTop);
      const before = await scroll();
      await page.keyboard.down('Alt');
      await page.keyboard.press('ArrowDown');
      assert.equal(await scroll(),before+1);
      await page.keyboard.press('ArrowUp');
      await page.keyboard.up('Alt');
      assert.equal(await scroll(),before);
      console.log('PASS CARD PDF edit geometry at '+width+' CSS px ('+samples.length+' frames), one-pixel scrolling');
    } finally {
      await page.close();
    }
  }
}
