// Render the same sanitized component document as the card reader, in an isolated browser.
import {mkdtemp, readFile} from 'node:fs/promises';
import path from 'node:path';
import {existsSync} from 'node:fs';
import {fileURLToPath} from 'node:url';

const chunks = [];
for await (const chunk of process.stdin) chunks.push(chunk);
const task = JSON.parse(Buffer.concat(chunks));
const programRoot = fileURLToPath(new URL('../../../', import.meta.url));
// Source files live under app/desktop-host/card. Installed bundles retain card-runtime/desktop/card.
const sourceLayout = path.basename(programRoot) === 'app';
const root = path.resolve(programRoot, ['app','device','platform'].includes(path.basename(programRoot)) ? '..' : '.');
const catalogPath = sourceLayout
  ? 'plugin/standard/cards/format/resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json'
  : 'shared/card/src/main/resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json';
const catalog = JSON.parse(await readFile(path.join(root, catalogPath), 'utf8'));
const route = catalog.formats.find(item => item.id === task.format && item.hosts.includes('windows'));
if (route?.pipeline !== 'visual' || Object.hasOwn(task,'pipeline') && task.pipeline !== route.pipeline ||
    Object.hasOwn(task,'view') && task.view !== route.view) {
  throw Error('此格式无法走 CARD 视觉导出路径：' + task.format);
}
const modules = new Set(JSON.parse(await readFile(new URL('./modules.json', import.meta.url), 'utf8')));
for (const pathname of modules) {
  if (typeof task.modules?.[pathname] !== 'string' || !task.modules[pathname]) {
    throw Error('缺少宿主渲染资源：' + pathname);
  }
}
const {default:puppeteer} = await import('./build/puppeteer.cjs');
const systemBrowser = process.platform === 'win32'
  ? [process.env['ProgramFiles(x86)'], process.env.ProgramFiles, process.env.LOCALAPPDATA]
      .filter(Boolean).map(dir => path.join(dir, 'Microsoft/Edge/Application/msedge.exe')).find(existsSync)
  : '/usr/bin/google-chrome';
if (!process.env.CHROME_PATH && !systemBrowser) throw Error('请安装 Microsoft Edge 或设置 CHROME_PATH。');
const pdfExport = task.format === 'pdf';
const disposablePdfBrowser = process.platform === 'win32' && pdfExport;
const browser = await puppeteer.launch({
  executablePath: process.env.CHROME_PATH || systemBrowser,
  ...(disposablePdfBrowser ? {userDataDir:await mkdtemp(path.join(task.dir, '.pdf-browser-'))} : {}),
  args: ['--disable-dev-shm-usage', ...(process.env.CHROME_NO_SANDBOX === '1' ? ['--no-sandbox'] : [])],
});
let pdfWritten = false;
try {
  const page = await browser.newPage();
  await page.setViewport({width:1000,height:800,deviceScaleFactor:1});
  await page.setRequestInterception(true);
  page.on('request', request => {
    const url = new URL(request.url());
    if (url.origin === 'http://card.invalid' && modules.has(url.pathname)) {
      return request.respond({contentType:'text/javascript',body:task.modules[url.pathname]});
    }
    if (url.href === 'http://card.invalid/') return request.respond({contentType:'text/html',body:'<!doctype html><main></main>'});
    if (url.protocol === 'data:' || url.protocol === 'about:') return request.continue();
    return request.abort();
  });
  await page.goto('http://card.invalid/');
  await page.addScriptTag({url:'/vendor/purify.min.js'});
  async function attachmentHref(id) {
    if (!Object.hasOwn(task.files,id)) throw Error('缺失附件 ' + id);
    const [file,meta] = task.files[id];
    return 'data:' + meta.type + ';base64,' + (await readFile(file)).toString('base64');
  }
  const files = {};
  // Interactive HTML embeds downloads. Static output reads attachments when the document uses them.
  const embedDownloads = route.view === 'interactive';
  for (const [id,[,meta]] of Object.entries(task.files)) {
    // A packaged PDF links to the archive-relative original so the link survives extraction.
    files[id] = {name:meta.name, archive:pdfExport ? meta.archive : undefined};
    if (embedDownloads) files[id].href = await attachmentHref(id);
  }
  if (!embedDownloads) await page.exposeFunction('cardAttachmentHref', attachmentHref);
  const archiveLinks = pdfExport;
  const html = await page.evaluate(async (source,files,view,cardName,archiveLinks) => {
    const {mountCard} = await import('/plugins/card/renderer.js');
    const {attachmentId} = await import('/plugins/card/components.js');
    const {prepareStaticMedia} = await import('/plugins/card/static-media.js');
    const {applyCardPresentation} = await import('/js/features/cards/card-presentation.js');
    const doc = await new Promise(resolve => mountCard(document.querySelector('main'), source, {
      DOMPurify: window.DOMPurify, scrollTables: view === 'interactive', ready: resolve,
      prepare: document => applyCardPresentation(document, cardName)
    }));
    const used = new Set();
    const assetKey = el => {
      const asset = el.dataset.asset;
      if (asset) return /^a_[A-Za-z0-9._-]{1,200}$/.test(asset) ? asset.slice(2) : null;
      return attachmentId(el.dataset.attachment);
    };
    for (const el of doc.querySelectorAll('[data-attachment],[data-asset]')) {
      const key = assetKey(el);
      if (!key) {
        if (el.dataset.asset) el.title = '在当前电脑的工作区';
        el.removeAttribute('data-asset');
        el.removeAttribute('data-attachment');
        continue;
      }
      if (!files[key]) throw Error('缺失附件 ' + key);
      used.add(key);
      const file = files[key];
      if (!file.href) file.href = await window.cardAttachmentHref(key);
      const target = el.tagName === 'A' && archiveLinks && file.archive ? file.archive : file.href;
      el.setAttribute(el.tagName === 'A' ? 'href' : 'src',target);
      if (el.tagName !== 'A' && archiveLinks && file.archive) {
        // Embedded originals stay visible and also link to their packaged file in the PDF.
        const shown = el.tagName === 'SOURCE' ? el.parentElement : el;
        if (shown && !shown.closest('a')) {
          const link = doc.createElement('a');
          link.href = file.archive;
          shown.replaceWith(link);
          link.append(shown);
        }
      }
      if (view === 'interactive' && el.tagName === 'A') el.download = file.name;
      el.removeAttribute('data-asset');
      el.removeAttribute('data-attachment');
    }
    for (const link of doc.querySelectorAll('a[data-path]')) {
      link.removeAttribute('href');
      link.title = link.dataset.path;
    }
    if (view === 'static') prepareStaticMedia(doc);
    for (const [key,file] of Object.entries(files)) {
      if (used.has(key)) continue;
      const p = doc.createElement('p');
      const link = doc.createElement('a');
      link.textContent = file.name;
      if (view === 'interactive') { link.href = file.href; link.download = file.name; }
      else if (archiveLinks && file.archive) link.href = file.archive;
      p.append(link); doc.body.append(p);
    }
    doc.querySelectorAll('meta,script,base,link,[contenteditable]').forEach(el=>{
      if (el.hasAttribute('contenteditable')) el.removeAttribute('contenteditable'); else el.remove();
    });
    const policy = doc.createElement('meta');
    policy.httpEquiv='Content-Security-Policy';
    policy.content="default-src 'none'; img-src data:; media-src data:; style-src 'unsafe-inline'; font-src data:; form-action 'none'; base-uri 'none'";
    doc.head.prepend(policy);
    const encoding = doc.createElement('meta');
    encoding.setAttribute('charset','utf-8');
    const viewport = doc.createElement('meta');
    viewport.name = 'viewport';
    viewport.content = 'width=device-width,initial-scale=1';
    doc.head.prepend(encoding,viewport);
    const printStyle = doc.createElement('style');
    printStyle.textContent='@media print { thead{display:table-header-group} figure,tr{break-inside:avoid} caption,h1,h2,h3{break-after:avoid} }';
    doc.head.append(printStyle);
    return '<!doctype html>\n'+doc.documentElement.outerHTML;
  }, task.html, files, route.view, task.name, archiveLinks);
  const output = name=>path.join(task.dir,name);
  const article = ['png','jpg'].includes(task.format) && /<html\b[^>]*\sdata-card-template="wechat"/i.test(html);
  const width = article ? 540 : 1000;
  const scale = task.format === 'jpg' ? (article ? 3 : 2) : (article ? 2 : 1);
  await page.setViewport({width,height:800,deviceScaleFactor:scale});
  await page.setContent(html,{waitUntil:'load'});
  await page.evaluate(async()=>{await document.fonts.ready;await Promise.all([...document.images].map(im=>im.decode()))});
  if (task.format === 'pdf') {
    await page.pdf({path:output('output.pdf'),format:'A4',printBackground:true,waitForFonts:false,
      margin:{top:'12mm',bottom:'12mm',left:'12mm',right:'12mm'}});
    pdfWritten = true;
  } else if (route.mime === 'image/png' || route.mime === 'image/jpeg') {
    const height = await page.evaluate(()=>Math.max(document.body.scrollHeight,document.documentElement.scrollHeight));
    const limit = 8000 / scale;
    for (let y=0, i=1;y<height;y+=limit,i++) {
      const name = height<=limit && task.format!=='jpg'?'output.png':'part-'+String(i).padStart(6,'0')+'.png';
      await page.screenshot({path:output(name),captureBeyondViewport:true,clip:{x:0,y,width,height:Math.min(limit,height-y)}});
    }
  } else throw Error('未知的 CARD 输出编码：' + route.mime);
} finally {
  // After writing the PDF, Puppeteer's disconnected cleanup reaps the isolated Windows browser tree.
  // The per-job profile is removed with the export staging directory after that tree exits.
  if (disposablePdfBrowser && pdfWritten) await browser.disconnect();
  await browser.close();
}
