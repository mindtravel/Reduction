import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {readFile, stat, writeFile} from 'node:fs/promises';
import http from 'node:http';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import puppeteer from 'puppeteer-core';
import {readDocumentedMachine} from '../../support/model/documented-machine.mjs';

const build = path.resolve(process.env.REDUCTION_DOCS_BUILD || fileURLToPath(new URL('../../../docs-site/build/site', import.meta.url)));
const cardDiagramSource = await readFile(new URL('../../../../plugin/standard/cards/format/process-states.md', import.meta.url), 'utf8');
let cardFence, expectedCardDiagrams = 0;
for (const line of cardDiagramSource.split(/\r?\n/)) {
  const marker = /^\s*(`{3,}|~{3,})(.*)$/.exec(line);
  if (!marker) continue;
  if (cardFence) {
    if (marker[1][0] === cardFence[0] && marker[1].length >= cardFence.length && !marker[2].trim()) cardFence = undefined;
  } else {
    cardFence = marker[1];
    if (marker[2].trim() === 'mermaid') expectedCardDiagrams++;
  }
}
assert(expectedCardDiagrams > 0, 'The CARD process document must declare its diagrams');
const mime = {
  '.html':'text/html; charset=utf-8', '.js':'application/javascript; charset=utf-8',
  '.css':'text/css; charset=utf-8', '.json':'application/json; charset=utf-8',
  '.svg':'image/svg+xml', '.png':'image/png', '.woff2':'font/woff2',
};

async function serveBuild() {
  const server = http.createServer(async (request, response) => {
    try {
      if (request.method !== 'GET') return response.writeHead(405).end();
      const pathname = decodeURIComponent(new URL(request.url, 'http://localhost').pathname);
      if (pathname === '/favicon.ico') return response.writeHead(204).end();
      let file = path.resolve(build, '.' + pathname);
      if (file !== build && !file.startsWith(build + path.sep)) return response.writeHead(403).end();
      if ((await stat(file)).isDirectory()) file = path.join(file, 'index.html');
      const data = await readFile(file);
      response.writeHead(200, {'Content-Type':mime[path.extname(file)] ?? 'application/octet-stream'}).end(data);
    } catch (error) {
      response.writeHead(error.code === 'ENOENT' ? 404 : 400).end();
    }
  });
  await new Promise((resolve, reject) => server.once('error', reject).listen(0, '127.0.0.1', resolve));
  return {url:'http://127.0.0.1:' + server.address().port, close:() => server.close()};
}

async function follow(page, selector) {
  const visible=await page.waitForFunction(target=>{
    for(const element of document.querySelectorAll(target)){
      const box=element.getBoundingClientRect();
      if(box.width>0&&box.height>0&&getComputedStyle(element).visibility==='visible')return element;
    }
    return false;
  },{},selector);
  const link=visible.asElement();
  await link.evaluate(element=>element.scrollIntoView({block:'center',inline:'nearest'}));
  await page.waitForFunction(element=>{
    const box=element.getBoundingClientRect(),x=box.left+box.width/2,y=box.top+box.height/2;
    const hit=document.elementFromPoint(x,y);
    return hit===element||element.contains(hit);
  },{},link);
  const href = await link.evaluate(element => element.href);
  await link.click();
  await page.waitForFunction(target => {
    const expected = new URL(target);
    return location.pathname === expected.pathname && location.hash === expected.hash;
  }, {}, href).catch(error=>{throw new Error('Navigation failed for '+selector+': expected '+href+', got '+page.url(),{cause:error});});
}

const languageContract = await readDocumentedMachine(new URL('../../../../docs/dev/documentation-languages.md', import.meta.url), {
  section:'语言切换状态',
  labels:{L01:'切换到已同步译文',L02:'切换到未核对或过时译文',L03:'对应语言尚无正文',
    L04:'返回原语言并保留章节',L05:'打开中文原文',L06:'返回中文原文核对'},
});
const languageTraces=[];
const viewportEvidence=[];
const diagnosticEvidence=[];
const modelBoundaryEvidence=[];
const addedStateEvidence=[];
const protocolSource=await readFile(new URL('../../../../docs/plugin/harness/model-harness-protocol.md',import.meta.url),'utf8');
const translationReviews=JSON.parse(await readFile(new URL('../../../docs-site/translations.json',import.meta.url),'utf8'));
const protocolSourceSha256=createHash('sha256').update(protocolSource.replace(/\r\n/g,'\n')).digest('hex');
const protocolReviewedSha256=translationReviews['docs/plugin/harness/model-harness-protocol.md']?.sourceSha256;
const protocolTranslation={sourceSha256:protocolSourceSha256,reviewedSha256:protocolReviewedSha256,
  expectedState:!protocolReviewedSha256?'unreviewed':protocolReviewedSha256===protocolSourceSha256?'synchronized':'stale'};

async function switchLanguage(page,locale,width) {
  if(width===390) {
    await page.click('button.navbar__toggle');
    await page.waitForSelector('.navbar-sidebar',{visible:true});
    if(await page.$('.navbar-sidebar__items--show-secondary')){
      await page.waitForFunction(()=>{
        const back=document.querySelector('.navbar-sidebar__back'),box=back?.getBoundingClientRect();
        return box&&box.x>=-1&&back.contains(document.elementFromPoint(box.x+box.width/2,box.y+box.height/2));
      });
      await page.evaluate(()=>document.querySelector('.navbar-sidebar__back').click());
      await page.waitForFunction(()=>!document.querySelector('.navbar-sidebar__items--show-secondary'));
    }
    const opened=await page.evaluate(()=>{
      const link=[...document.querySelectorAll('.navbar-sidebar .menu__link--sublist')]
        .find(node=>/Languages|语言/.test(node.textContent));
      link?.click(); return Boolean(link);
    });
    assert(opened,'Mobile navigation must offer language selection');
  } else {
    await page.hover('.navbar__item.dropdown');
  }
  const selector=(width===390?'.navbar-sidebar ':'')+'a[lang="'+locale+'"]';
  await follow(page,selector);
  await page.waitForFunction(expected=>document.documentElement.lang===expected,{},locale);
}

async function checkLanguages(page,url,width) {
  const synchronized='/plugin';
  const synchronizedFragment='#'+encodeURIComponent('审阅顺序');
  await page.goto(url+synchronized+synchronizedFragment);
  await switchLanguage(page,'en',width);
  assert.equal(new URL(page.url()).pathname,'/en'+synchronized);
  assert.equal(decodeURIComponent(new URL(page.url()).hash),'#审阅顺序');
  await page.waitForSelector('main article #审阅顺序');
  assert.match(await page.$eval('main article #审阅顺序',node=>node.textContent),/Review order/);
  assert.match(await page.$eval('main article',node=>node.textContent),/Translation status: synchronized/);
  assert.match(await page.$eval('.navbar__title',node=>node.textContent),/Developer Docs/);
  await page.screenshot({path:path.join(build,'language-'+width+'.png'),fullPage:false});
  const translated=[{event:'L01',state:'Translated'}];
  await switchLanguage(page,'zh-Hans',width);
  assert.equal(new URL(page.url()).pathname,synchronized);
  assert.equal(decodeURIComponent(new URL(page.url()).hash),'#审阅顺序');
  assert.match(await page.$eval('main article #审阅顺序',node=>node.textContent),/审阅顺序/);
  translated.push({event:'L04',state:'Reading'});
  languageContract.machine.verifyTrace(translated); languageTraces.push(translated);

  const protocol='/plugin/harness/model-harness-protocol';
  const fragment='#'+encodeURIComponent('声明工具');
  await page.goto(url+protocol+fragment);
  await page.waitForFunction(()=>document.querySelectorAll('main article .docusaurus-mermaid-container > svg').length===2);
  await switchLanguage(page,'en',width);
  assert.equal(new URL(page.url()).pathname,'/en'+protocol);
  assert.equal(decodeURIComponent(new URL(page.url()).hash),'#声明工具');
  await page.waitForSelector('main article #声明工具');
  assert((await page.$eval('main article',node=>node.textContent)).includes('Translation status: '+protocolTranslation.expectedState),
    'Protocol translation status must match the source bytes and independently recorded review');
  const protocolTrace=[];
  if(protocolTranslation.expectedState==='synchronized') {
    assert.match(await page.$eval('main article #声明工具',node=>node.textContent),/Declaring tools/);
    await page.waitForFunction(()=>document.querySelectorAll('main article .docusaurus-mermaid-container > svg').length===2);
    protocolTrace.push({event:'L01',state:'Translated'});
    await switchLanguage(page,'zh-Hans',width);
    protocolTrace.push({event:'L04',state:'Reading'});
  } else {
    assert.match(await page.$eval('main article #声明工具',node=>node.textContent),/Source section: 声明工具/);
    protocolTrace.push({event:'L02',state:'Stale'});
    if(await page.$eval('main article #声明工具',node=>!node.closest('details').open)) {
      await page.click('main article details > summary');
    }
    await follow(page,'main article a[href="'+protocol+fragment+'"]');
    protocolTrace.push({event:'L06',state:'Reading'});
  }
  assert.equal(new URL(page.url()).pathname,protocol);
  assert.equal(decodeURIComponent(new URL(page.url()).hash),'#声明工具');
  assert.match(await page.$eval('main article #声明工具',node=>node.textContent),/声明工具/);
  languageContract.machine.verifyTrace(protocolTrace); languageTraces.push(protocolTrace);

  await page.goto(url+'/overview/architecture#'+encodeURIComponent('核心模块'));
  await switchLanguage(page,'en',width);
  assert.equal(new URL(page.url()).pathname,'/en/overview/architecture');
  assert.match(await page.$eval('main article',node=>node.textContent),/No English translation is available/);
  assert(await page.$('main article #核心模块'));
  const missing=[{event:'L03',state:'Missing'}];
  const source=await page.evaluate(()=>{
    const link=[...document.querySelectorAll('main article a')].find(a=>
      new URL(a.href).pathname==='/overview/architecture'&&decodeURIComponent(new URL(a.href).hash)==='#核心模块');
    return link?.href;
  });
  assert(source);
  await page.goto(source);
  assert.equal(new URL(page.url()).pathname,'/overview/architecture');
  assert.equal(decodeURIComponent(new URL(page.url()).hash),'#核心模块');
  missing.push({event:'L05',state:'Reading'});
  languageContract.machine.verifyTrace(missing); languageTraces.push(missing);

  await page.goto(url+'/plugin/skill/agent-principles');
  await switchLanguage(page,'en',width);
  assert.match(await page.$eval('main article',node=>node.textContent),/Translation status: unreviewed/);
  const unchecked=[{event:'L02',state:'Stale'}];
  await follow(page,'main article blockquote a[href="/plugin/skill/agent-principles"]');
  assert.equal(new URL(page.url()).pathname,'/plugin/skill/agent-principles');
  unchecked.push({event:'L06',state:'Reading'});
  languageContract.machine.verifyTrace(unchecked);languageTraces.push(unchecked);
  console.log('Verified language switching, sections and explicit translation status at '+width+'px');
}


async function checkAddedStateDocuments(page,base,width,errors) {
  const targets=[
    {prefix:'AF',route:'/plugin/standard/chat/attachments',heading:'保存状态',diagrams:2,index:0,inspect:[0,1],edges:3},
    {prefix:'MR',route:'/plugin/standard/settings/model-resolution',heading:'状态机',diagrams:2,index:0,inspect:[0,1],edges:8},
    {prefix:'CE',route:'/data/storage/card-management',heading:'网页卡片编辑会话',diagrams:6,index:5,inspect:[5],edges:15},
    {prefix:'MT',route:'/plugin/model/model-harness-boundary',heading:'模型传输状态机',diagrams:4,index:3,inspect:[3],edges:6},
  ];
  const failures=[];
  for(const target of targets) {
    const evidence={prefix:target.prefix,heading:target.heading,width};
    try {
      await page.goto(new URL(target.route+'#'+encodeURIComponent(target.heading),base).href);
      await page.waitForFunction(expected=>document.querySelectorAll('main article .docusaurus-mermaid-container > svg').length===expected,{},target.diagrams);
      await page.evaluate(async()=>{await document.fonts.ready;await new Promise(requestAnimationFrame);});
      Object.assign(evidence,await page.evaluate(target=>{
        const diagrams=[...document.querySelectorAll('main article .docusaurus-mermaid-container > svg')];
        const heading=document.getElementById(target.heading);
        return {pageWidth:document.documentElement.scrollWidth,headingText:heading?.textContent,
          headingTop:heading?.getBoundingClientRect().top,diagrams:diagrams.length,
          errorDiagrams:diagrams.filter(svg=>svg.querySelector('.error-icon')).length,
          emptyDiagrams:diagrams.filter(svg=>!svg.querySelector('g.node,g.statediagram-state')).length,
          inspected:target.inspect.map(index=>{
            const svg=diagrams[index],panel=svg.parentElement,box=svg.getBoundingClientRect(),view=svg.viewBox.baseVal;
            const overflow=panel.scrollWidth-panel.clientWidth;
            panel.scrollLeft=overflow;const reached=panel.scrollLeft;panel.scrollLeft=0;
            const labels=[...svg.querySelectorAll('text,.nodeLabel,.edgeLabel')];
            const boxes=[...svg.querySelectorAll('g.edgeLabel,g.node,g.statediagram-state')].map(element=>({element,
              box:element.getBoundingClientRect(),label:element.textContent.trim().slice(0,140)}));
            const overlaps=[];
            for(let a=0;a<boxes.length;a++)for(let b=a+1;b<boxes.length;b++){
              const left=boxes[a],right=boxes[b];
              if(left.element.contains(right.element)||right.element.contains(left.element))continue;
              if(Math.min(left.box.right,right.box.right)-Math.max(left.box.left,right.box.left)>2&&
                 Math.min(left.box.bottom,right.box.bottom)-Math.max(left.box.top,right.box.top)>2)overlaps.push([left.label,right.label]);
            }
            return {index,labels:svg.textContent,overlaps,panelWidth:panel.clientWidth,overflow,reached,
              smallestFont:Math.min(...labels.map(label=>parseFloat(getComputedStyle(label).fontSize)*
                Math.min(box.width/view.width,box.height/view.height)))};
          })};
      },target));
      await page.screenshot({path:path.join(build,'state-'+target.prefix+'-'+width+'.png'),fullPage:false});
      const svg=await page.$$eval('main article .docusaurus-mermaid-container > svg',
        (nodes,index)=>new XMLSerializer().serializeToString(nodes[index]),target.index);
      await writeFile(path.join(build,'state-'+target.prefix+'-'+width+'.svg'),svg);
      assert.equal(evidence.diagrams,target.diagrams);
      assert.equal(evidence.errorDiagrams,0);assert.equal(evidence.emptyDiagrams,0);
      assert.equal(evidence.headingText.replaceAll('\u200b',''),target.heading);
      assert(evidence.headingTop>=0&&evidence.headingTop<=180,target.prefix+' anchor moved after rendering: '+evidence.headingTop);
      assert(evidence.pageWidth<=width+1,target.prefix+' page must not overflow');
      const state=evidence.inspected.find(item=>item.index===target.index);
      for(let edge=1;edge<=target.edges;edge++) assert(state.labels.includes(target.prefix+String(edge).padStart(2,'0')),
        'Rendered '+target.prefix+' diagram omitted '+target.prefix+String(edge).padStart(2,'0'));
      for(const diagram of evidence.inspected) {
        assert.deepEqual(diagram.overlaps,[],target.prefix+' labels must not overlap states or labels');
        assert(diagram.smallestFont>=15.9,target.prefix+' labels must retain 16px glyphs: '+diagram.smallestFont);
        assert(diagram.panelWidth<=width+1&&Math.abs(diagram.reached-diagram.overflow)<=1,
          target.prefix+' diagram must scroll within its own panel');
      }
      assert.deepEqual(errors,[],target.prefix+' documentation must load without browser/resource errors');
      evidence.status='passed';
    } catch(error) {
      evidence.status='failed';evidence.error=error.stack;failures.push(target.prefix+': '+error.message);
      await page.screenshot({path:path.join(build,'state-'+target.prefix+'-failure-'+width+'.png'),fullPage:false});
    }
    addedStateEvidence.push(evidence);
    await writeFile(path.join(build,'added-state-check.json'),JSON.stringify(addedStateEvidence,null,2)+'\n');
  }
  assert.deepEqual(failures,[],'New state diagrams must satisfy their full rendering and overlap contract');
}


const tooltipEvidence = [];
const tooltipOnly = process.env.REDUCTION_DOCS_TOOLTIP_ONLY === '1';

async function checkMermaidTooltips(page, base, errors) {
  const routes = ['/plugin/model/model-harness-boundary', '/plugin/harness/tool-access',
    '/plugin/model/model-harness-boundary'];
  for (const [visit, route] of routes.entries()) {
    const evidence = {route, navigation:visit ? 'client-link' : 'cold-load', diagrams:[]};
    tooltipEvidence.push(evidence);
    const previousHeading = visit ? await page.$eval('main article h1', node => node.textContent) : null;
    if (!visit) await page.goto(new URL(route, base).href);
    else {
      await page.evaluate(target => {
        window.__mermaidTooltipNavigation = 'same-document';
        const link = [...document.querySelectorAll('a')].find(a =>
          new URL(a.href).pathname.replace(/\/$/, '') === target);
        if (!link) throw new Error('No existing internal link to ' + target);
        link.click();
      }, route);
      await page.waitForFunction(target => location.pathname.replace(/\/$/, '') === target, {}, route);
      assert.equal(await page.evaluate(() => window.__mermaidTooltipNavigation), 'same-document',
        'The regression must exercise client-side navigation, not replace it with page.goto');
    }
    if (visit) await page.waitForFunction(previous => document.querySelector('main article h1')?.textContent !== previous, {}, previousHeading);
    await page.waitForSelector('main article h1');
    evidence.title = await page.$eval('main article h1', node => node.textContent);
    for (const summary of await page.$$('main article details > summary')) {
      if (await summary.evaluate(node => !node.parentElement.open)) await summary.click();
    }
    await page.waitForFunction(() => {
      const diagrams = [...document.querySelectorAll('main article .docusaurus-mermaid-container > svg')];
      return ['flowchart-v2', 'stateDiagram'].every(role =>
        diagrams.some(svg => svg.getAttribute('aria-roledescription') === role && svg.querySelector('g.node')));
    });
    await page.evaluate(async () => { await document.fonts.ready; await new Promise(requestAnimationFrame); });
    for (const role of ['flowchart-v2', 'stateDiagram']) {
      const svg = await page.$('main article svg[aria-roledescription="' + role + '"]');
      assert.equal(await svg.evaluate(node => node.querySelectorAll('.error-icon,.error-text').length), 0);
      const node = await svg.$('g.node');
      await page.mouse.move(1, 1);
      await node.evaluate(element => element.scrollIntoView({block:'center', inline:'center'}));
      const originalTitle = await node.evaluate(element => element.getAttribute('title'));
      const row = {role, originalTitle}; evidence.diagrams.push(row);
      // Ordinary nodes have no tooltip title, but their native mouseout still needs transition().
      await node.hover(); await page.mouse.move(1, 1);
      await page.evaluate(() => new Promise(requestAnimationFrame));
      row.errorsAfterUntitledLeave = [...errors];
      assert.deepEqual(errors, [], 'Mermaid tooltip mouseout must not throw on a rendered ' + role);
      // Exercise the existing Mermaid listener's show and hide paths, not just an absent title.
      const title = 'Mermaid tooltip regression ' + role;
      try {
        await node.evaluate((element, value) => element.setAttribute('title', value), title);
        await node.hover();
        await page.waitForFunction(expected => [...document.querySelectorAll('.mermaidTooltip')].some(tip =>
          tip.textContent === expected && Number(getComputedStyle(tip).opacity) > 0.5), {}, title);
        row.tooltipShown = true;
        await page.mouse.move(1, 1);
        await page.waitForFunction(() => [...document.querySelectorAll('.mermaidTooltip')].every(tip =>
          Number(getComputedStyle(tip).opacity) < 0.01));
        row.tooltipHidden = true;
      } finally {
        await node.evaluate((element, value) => value === null ?
          element.removeAttribute('title') : element.setAttribute('title', value), originalTitle);
      }
      assert.deepEqual(errors, [], 'Mermaid tooltip show/hide must not throw on a rendered ' + role);
    }
    evidence.status = 'passed';
  }
}

const chrome = process.env.CHROME_PATH || process.env.REDUCTION_TEST_BROWSER ||
  (process.platform === 'win32' ? path.join(process.env['ProgramFiles(x86)'] || 'C:/Program Files (x86)',
    'Microsoft/Edge/Application/msedge.exe') : '/usr/bin/google-chrome');
const preview = process.argv[2] ? {url:process.argv[2], close:() => {}} : await serveBuild();
let browser;
try {
  browser = await puppeteer.launch({executablePath:chrome, headless:true, args:['--disable-dev-shm-usage']});
  const origin = new URL(preview.url).origin;
  for (const width of (tooltipOnly ? [1440] : [1440, 390])) {
    const page = await browser.newPage();
    try {
      await page.setViewport({width, height:900, isMobile:width === 390, hasTouch:width === 390});
      const errors = [];
      page.on('pageerror', error => errors.push(error.message));
      page.on('response', response => {
        if (response.status() >= 400 && !response.url().endsWith('/favicon.ico')) {
          errors.push(response.status() + ' ' + response.url());
        }
      });
      await page.setRequestInterception(true);
      page.on('request', request => {
        const url = new URL(request.url());
        if (url.origin === origin || ['data:', 'blob:'].includes(url.protocol)) return request.continue();
        errors.push('Unexpected external request to ' + url.origin);
        return request.abort();
      });
      const home = await page.goto(preview.url);
      assert.equal(home.status(), 200, 'The built documentation homepage must open');
      if (width === 1440) await checkMermaidTooltips(page,preview.url,errors);
      if (tooltipOnly) continue;
      await checkLanguages(page,preview.url,width);
      await page.goto(preview.url);
      await follow(page, 'main article a[href*="/overview/card-lifecycle"]');
      await follow(page, 'main article a[href*="/plugin/standard/cards/format/process-states"][href*="#06"]');
      await page.waitForFunction(expected => {
        const heading = document.getElementById(decodeURIComponent(location.hash.slice(1)));
        let next = heading?.nextElementSibling, diagram;
        while (next && !/^H[1-6]$/.test(next.tagName)) {
          diagram = next.querySelector('.docusaurus-mermaid-container > svg') || next.querySelector('svg');
          if (diagram) break;
          next = next.nextElementSibling;
        }
        return diagram?.querySelector('g.node') &&
          document.querySelectorAll('main article .docusaurus-mermaid-container > svg').length === expected;
      }, {}, expectedCardDiagrams);
      await page.evaluate(async () => {
        await document.fonts.ready;
        await new Promise(requestAnimationFrame);
      });

      const detail = await page.evaluate(() => {
        const heading = document.getElementById(decodeURIComponent(location.hash.slice(1)));
        const diagrams = [...document.querySelectorAll('main article .docusaurus-mermaid-container > svg')];
        let next = heading.nextElementSibling, selected;
        while (next && !/^H[1-6]$/.test(next.tagName)) {
          selected = next.querySelector('.docusaurus-mermaid-container > svg') || next.querySelector('svg');
          if (selected) break;
          next = next.nextElementSibling;
        }
        if (!selected) throw new Error('The selected CARD section has no rendered diagram');
        const panel = selected.parentElement;
        const svg = selected.getBoundingClientRect();
        const scale = svg.width / selected.viewBox.baseVal.width;
        const labels = [...selected.querySelectorAll('g.node.main, g.node.result')]
          .map(node => node.querySelector('text, .nodeLabel') ?? node);
        const font = Math.min(...labels.map(label => parseFloat(getComputedStyle(label).fontSize) * scale));
        const clipped = labels.some(label => {
          const bounds = label.getBoundingClientRect();
          return bounds.left < svg.left - 2 || bounds.right > svg.right + 2;
        });
        const overflow = panel.scrollWidth - panel.clientWidth;
        panel.scrollLeft = overflow;
        return {
          heading:heading?.textContent,
          headingTop:heading?.getBoundingClientRect().top,
          diagrams:diagrams.filter(diagram => diagram.querySelector('g.node')).length,
          errorDiagrams:diagrams.filter(diagram => diagram.querySelector('.error-icon')).length,
          width:document.documentElement.scrollWidth,
          font, labels:labels.length, clipped, overflow, scrolled:panel.scrollLeft,
        };
      });
      assert.match(detail.heading, /^06\s/);
      assert.ok(detail.headingTop >= 0 && detail.headingTop <= 180,
        width + 'px: section 06 moved after the diagrams loaded, top=' + detail.headingTop);
      assert.equal(detail.diagrams, expectedCardDiagrams, 'All CARD diagrams declared in the source must render actual nodes');
      assert.equal(detail.errorDiagrams, 0);
      if (width === 390) {
        assert.ok(detail.width <= width + 1, 'A wide diagram must scroll within the page layout');
        assert.ok(detail.labels && detail.font >= 16 && !detail.clipped,
          'Wide diagram main labels must be legible and contained, font=' + detail.font);
        assert.ok(detail.overflow > 0 && Math.abs(detail.scrolled - detail.overflow) <= 1,
          'The wide diagram must allow horizontal scrolling to its far edge');
      }
      assert.deepEqual(errors, [], 'Documentation should load without browser or resource errors');
      viewportEvidence.push({width,...detail});
      console.log('Verified CARD documentation at ' + width + 'px: ' + JSON.stringify(detail));
      await page.goto(new URL('/logging/diagnostics/#' + encodeURIComponent('完整性状态机'), preview.url).href);
      await page.waitForFunction(() => document.querySelectorAll('main article .docusaurus-mermaid-container > svg').length === 3);
      await page.evaluate(async () => { await document.fonts.ready; await new Promise(requestAnimationFrame); });
      const diagnostic = await page.evaluate(() => {
        const diagrams = [...document.querySelectorAll('main article .docusaurus-mermaid-container > svg')];
        const heading = document.getElementById('完整性状态机');
        return {heading:heading?.textContent, headingTop:heading?.getBoundingClientRect().top,
          diagrams:diagrams.length, errors:diagrams.filter(svg=>svg.querySelector('.error-icon')).length,
          labels:diagrams.map(svg=>svg.textContent), width:document.documentElement.scrollWidth,
          smallestFont:Math.min(...diagrams.flatMap(svg=>[...svg.querySelectorAll('text,.nodeLabel,.edgeLabel')].map(label=>
            parseFloat(getComputedStyle(label).fontSize)*Math.min(svg.getBoundingClientRect().width/svg.viewBox.baseVal.width,
              svg.getBoundingClientRect().height/svg.viewBox.baseVal.height)))),
          overflow:diagrams.map(svg=>svg.parentElement.scrollWidth-svg.parentElement.clientWidth)};
      });
      assert.equal(diagnostic.heading.replaceAll('\u200b', ''), '完整性状态机');
      assert.equal(diagnostic.diagrams, 3); assert.equal(diagnostic.errors, 0);
      assert.match(diagnostic.labels[0], /DL01/); assert.match(diagnostic.labels[0], /DL06/);
      assert.match(diagnostic.labels[1], /PX01/); assert.match(diagnostic.labels[1], /PX04/);
      assert.match(diagnostic.labels[2], /DR01/); assert.match(diagnostic.labels[2], /DR06/);
      assert.ok(diagnostic.headingTop >= 0 && diagnostic.headingTop <= 180, 'Diagnostic section anchor must remain visible after rendering');
      assert.ok(diagnostic.width <= width + 1, 'Diagnostic tables and diagrams must stay inside the viewport');
      assert.ok(diagnostic.smallestFont >= 16, 'Diagnostic state labels must remain readable: ' + diagnostic.smallestFont);
      if (width === 390) assert.ok(diagnostic.overflow.every(value=>value>0), 'Phone diagrams must scroll within their panels');
      assert.deepEqual(errors, [], 'Diagnostic documentation should load without browser or resource errors');
      await page.screenshot({path:path.join(build,'diagnostics-'+width+'.png'),fullPage:false});
      diagnosticEvidence.push({width,...diagnostic});
      console.log('Verified diagnostic specification and three state diagrams at ' + width + 'px');
      await checkAddedStateDocuments(page,preview.url,width,errors);
      for (const locale of ['zh','en']) {
        const route=(locale==='en'?'/en':'')+'/plugin/model/model-harness-boundary';
        const expectedBoundaryDiagrams=locale==='zh'?4:3;
        await page.goto(new URL(route,preview.url).href);
        await page.waitForFunction(expected=>document.querySelectorAll('main article .docusaurus-mermaid-container > svg').length===expected,{},expectedBoundaryDiagrams);
        await page.evaluate(async()=>{await document.fonts.ready;await new Promise(requestAnimationFrame);});
        const boundary=await page.evaluate(()=>{
          const diagrams=[...document.querySelectorAll('main article .docusaurus-mermaid-container > svg')];
          return {pageWidth:document.documentElement.scrollWidth,diagrams:diagrams.map(svg=>{
            const panel=svg.parentElement,box=svg.getBoundingClientRect(),view=svg.viewBox.baseVal;
            const overflow=panel.scrollWidth-panel.clientWidth;
            panel.scrollLeft=overflow;const reached=panel.scrollLeft;panel.scrollLeft=0;
            const labels=[...svg.querySelectorAll('text,.nodeLabel,.edgeLabel')];
            const boxes=[...svg.querySelectorAll('g.edgeLabel,g.node')].map(element=>({element,
              box:element.getBoundingClientRect(),label:element.textContent.trim().slice(0,100)}));
            const overlaps=[];
            for(let left=0;left<boxes.length;left++)for(let right=left+1;right<boxes.length;right++){
              const a=boxes[left],b=boxes[right];
              if(a.element.contains(b.element)||b.element.contains(a.element))continue;
              if(Math.min(a.box.right,b.box.right)-Math.max(a.box.left,b.box.left)>2&&
                Math.min(a.box.bottom,b.box.bottom)-Math.max(a.box.top,b.box.top)>2)overlaps.push([a.label,b.label]);
            }
            return {errors:svg.querySelectorAll('.error-icon').length,panelWidth:panel.clientWidth,overflow,reached,
              overlaps,
              labels:labels.map(label=>label.textContent).join(' '),
              smallestFont:Math.min(...labels.map(label=>parseFloat(getComputedStyle(label).fontSize)*
                Math.min(box.width/view.width,box.height/view.height)))};
          })};
        });
        assert(boundary.pageWidth<=width+1,'Model documentation must not overflow the page');
        assert.equal(boundary.diagrams.length,expectedBoundaryDiagrams);
        if(locale==='zh') for(let edge=1;edge<=6;edge++) assert(boundary.diagrams[3].labels.includes('MT'+String(edge).padStart(2,'0')),
          'Rendered transport diagram omitted MT'+String(edge).padStart(2,'0'));
        for(let edge=1;edge<=13;edge++) assert(boundary.diagrams[1].labels.includes('MA'+String(edge).padStart(2,'0')),
          'Rendered model diagram omitted MA'+String(edge).padStart(2,'0'));
        for(let edge=1;edge<=9;edge++) assert(boundary.diagrams[2].labels.includes('MS'+String(edge).padStart(2,'0')),
          'Rendered session diagram omitted MS'+String(edge).padStart(2,'0'));
        for(const diagram of boundary.diagrams){
          assert.equal(diagram.errors,0);
          assert.deepEqual(diagram.overlaps,[],'Model diagram labels must not overlap states or other labels');
          assert(diagram.smallestFont>=15.9,'Model state labels must retain 16px glyphs: '+diagram.smallestFont);
          assert(diagram.panelWidth<=width+1&&Math.abs(diagram.reached-diagram.overflow)<=1,
            'Wide state diagrams must scroll to the far edge inside their own panel');
        }
        assert.deepEqual(errors,[],'Model documentation should load without browser or resource errors');
        await page.screenshot({path:path.join(build,'model-harness-'+locale+'-'+width+'.png'),fullPage:false});
        modelBoundaryEvidence.push({locale,width,...boundary});
        console.log('Verified model/Harness diagrams in '+locale+' at '+width+'px');
      }
    } catch(error) {
      await page.screenshot({path:path.join(build,'failure-'+width+'.png'),fullPage:false});
      console.error(JSON.stringify(await page.evaluate(()=>({url:location.href,
        sidebars:[...document.querySelectorAll('.navbar-sidebar__items')].map(n=>n.className),
        links:[...document.querySelectorAll('.navbar-sidebar a,.navbar-sidebar button')].slice(0,15).map(n=>({
          text:n.textContent,aria:n.getAttribute('aria-expanded'),class:n.className,
          rect:{x:n.getBoundingClientRect().x,y:n.getBoundingClientRect().y,w:n.getBoundingClientRect().width,h:n.getBoundingClientRect().height}
        }))}))));
      throw error;
    } finally {
      await page.close();
    }
  }
  await writeFile(path.join(build,'tooltip-check.json'),JSON.stringify({checkedAt:new Date().toISOString(),tooltipEvidence},null,2)+'\n');
  if (!tooltipOnly) {
  const languageEdges=languageContract.machine.verifyCoverage(languageTraces);
  assert.throws(()=>languageContract.machine.verifyTrace([{event:'L03',state:'Translated'}]),/L03/);
  await writeFile(path.join(build,'documentation-check.json'),JSON.stringify({
    checkedAt:new Date().toISOString(),languageEdges,languageTraces,viewportEvidence,diagnosticEvidence,modelBoundaryEvidence,addedStateEvidence,protocolTranslation,tooltipEvidence,
    negativeControl:'L03 cannot claim a missing translation is translated',
  },null,2)+'\n');
  }
} finally {
  try { await browser?.close(); } finally { preview.close(); }
}

