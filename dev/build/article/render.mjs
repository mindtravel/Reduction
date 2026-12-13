#!/usr/bin/env node
// Renders an article to the long picture it is published as.
//
//   node dev/build/article/render.mjs <article.md|.html> [-o out.png] [--media <dir>] [--html out.html]
//
// It puts together the page that builds the article by itself — article/builder.html with the libraries,
// the build script, the template, the stylesheets and the article inside — and has
// harness/render-article.sh draw it with this computer's Chrome. That is the very page and the very
// script the assistant's render_article tool uses, and the build script is the one the app's preview
// runs: one way of setting an article, whoever asks.
//
// --media names the folder the article's attached pictures ("media:<id>") are read from.
// --html also keeps the builder page: it stands on its own and opens in any browser.
// --html-only builds that page without invoking the PNG capture.
// The template is the bundled one; --template and --style name others.
import fs from 'node:fs';
import path from 'node:path';
import { createHash } from 'node:crypto';
import { attachmentId } from '../../../plugin/standard/cards/ui/render/components.js';
import { projectStandalone } from '../../../plugin/standard/cards/ui/render/privacy.js';
import { createRequire } from 'node:module';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const here = path.dirname(fileURLToPath(import.meta.url));
const repo = path.resolve(here, '../../..');
const layout = JSON.parse(fs.readFileSync(path.join(repo, 'dev/build/web-layout.json'), 'utf8'));
const sources = new Map(layout.assets.map(row => [row.url, row.source]));
const assets = process.env.REDUCTION_WEB_ASSETS ? path.resolve(process.env.REDUCTION_WEB_ASSETS) : null;
const assetPath = name => assets ? path.join(assets, name) : path.join(repo, sources.get(name) ?? (() => {
  throw Error('Unknown article asset: ' + name);
})());
const args = process.argv.slice(2);
const take = (flag) => { const at = args.indexOf(flag); return at < 0 ? '' : args.splice(at, 2)[1]; };
const out = take('-o'), mediaDir = take('--media'), htmlOut = take('--html'), templateFile = take('--template'), styleFile = take('--style');
const htmlOnly = args.includes('--html-only');
if (htmlOnly) args.splice(args.indexOf('--html-only'), 1);
if (htmlOnly && !htmlOut) throw Error('--html-only 需要 --html 输出路径');
const source = args[0];
if (!source) { console.error('usage: render.mjs <article.md|.html> [-o out.png] [--media <dir>] [--html out.html] [--template t.html] [--style s.css]'); process.exit(2); }
const catalog = JSON.parse(fs.readFileSync(path.resolve(here,
  '../../../plugin/standard/cards/format/resources/com/mindtravel/reduction/plugin/standard/cards/format/export-routes.json'), 'utf8'));
const profile = catalog.profiles.find(row => row.id === 'article');
const format = catalog.formats.find(row => row.id === profile?.format);
if (format?.pipeline !== 'visual' || format.view !== 'static' || format.mime !== 'image/png') {
  throw Error('文章出图需要静态 PNG 路由');
}
const target = path.resolve(out || source.replace(/\.[^.]*$/, '') + '.' + format.id);
const asset = (name) => fs.readFileSync(assetPath(name), 'utf-8');
let text = fs.readFileSync(source, 'utf-8');
const markdown = createRequire(import.meta.url)(assetPath('vendor/marked.umd.js'));
const sourceIsHtml = /\.html?$/i.test(source) || /^\s*<(?:!doctype\s+html\b|(?:html|head|body)(?=[\s>]))/i.test(text);
text = projectStandalone(text, {format: sourceIsHtml ? 'html' : 'markdown', marked: markdown});

// The same filling-in the app does (feature/article/ArticleBuilder.kt).
const script = (code) => code.replace(/<\/script/gi, '<\\/script');
const carried = (value) => Buffer.from(value, 'utf-8').toString('base64');
const katexStyle = asset('vendor/katex/katex.min.css').replace(/url\(([^)]+)\)/g, (_, file) =>
  file.endsWith('.woff2') ? 'url(data:font/woff2;base64,' + fs.readFileSync(assetPath('vendor/katex/' + file)).toString('base64') + ')' : 'url(data:,)');
const media = Object.create(null);
const missing = [];
// An unpacked CARD supplies its own attachment inventory, paths, MIME types and digests.
const cardDir = path.dirname(path.resolve(source));
const manifest = path.join(cardDir, 'manifest.json');
const hasManifest = path.basename(source) === 'card.html' && fs.existsSync(manifest);
const refs = hasManifest
  ? JSON.parse(fs.readFileSync(manifest, 'utf8')) : [];
const attachments = new Map(refs.map(row => [row.id, row]));
if (refs.length !== attachments.size) throw Error('CARD 附件清单有重复 ID');
const isDocument = /^\s*<(?:!doctype\s+html\b|(?:html|body|head)(?=[\s>]))/i.test(text);
function attachmentIds() {
  if (!text.includes('data-asset') && !text.includes('media:') && !text.includes('&')) return [];
  const html = isDocument ? text : createRequire(import.meta.url)(assetPath('vendor/marked.umd.js')).parse(text);
  // A portable runtime can install Python beside its Node directory.
  const windows = process.platform === 'win32';
  const pythonName = windows ? 'python.exe' : 'bin/python3';
  const besideNode = path.resolve(path.dirname(process.execPath), '..', '..', 'python', pythonName);
  const python = process.env.REDUCTION_PYTHON || (fs.existsSync(besideNode) ? besideNode : windows ? 'python' : 'python3');
  const result = spawnSync(python, [path.join(here, 'attachment-ids.py')], {input:html, encoding:'utf8'});
  if (result.error || result.status !== 0) throw Error('无法确认文章附件引用：' + (result.error?.message || result.stderr));
  return [...new Set(JSON.parse(result.stdout).map(attachmentId).filter(Boolean))];
}
for (const id of attachmentIds()) {
  const ref = attachments.get(id);
  if (ref) {
    const folder = path.join(cardDir, 'attachments', id);
    const components = typeof ref.path === 'string' ? ref.path.split('/') : [];
    if (components.length !== 3 || components[0] !== 'attachments' || components[1] !== id ||
        !components[2] || /[\\:\x00-\x1f]/.test(components[2]) || ['.', '..'].includes(components[2]) ||
        !/^[\w.+-]+\/[\w.+-]+$/.test(ref.type)) throw Error('CARD 附件清单无效');
    const file = fs.realpathSync(path.join(folder, components[2]));
    if (path.dirname(file) !== path.join(fs.realpathSync(cardDir), 'attachments', id)) throw Error('CARD 附件路径越界');
    const bytes = fs.readFileSync(file);
    if (bytes.length !== ref.size || createHash('sha256').update(bytes).digest('hex') !== ref.sha256) {
      throw Error('CARD 附件校验失败：' + id);
    }
    media[id] = 'data:' + ref.type + ';base64,' + bytes.toString('base64');
    continue;
  }
  if (hasManifest || !id.includes('.')) { missing.push(id); continue; }
  const kind = id.split('.').pop();
  if (!/^(jpg|jpeg|png|webp|gif|svg)$/.test(kind) || media[id]) continue;
  const file = mediaDir ? path.join(mediaDir, id) : '';
  if (file && fs.existsSync(file)) {
    const original = fs.realpathSync(file);
    if (path.dirname(original) !== fs.realpathSync(mediaDir)) throw Error('附件路径越界');
    media[id] = 'data:image/' + (kind === 'jpg' ? 'jpeg' : kind === 'svg' ? 'svg+xml' : kind) + ';base64,' + fs.readFileSync(original).toString('base64');
  }
  else missing.push(id);
}
let page = asset('article/builder.html');
for (const [place, value] of [
  ['[[libraries]]', script([
    'vendor/marked.umd.js', 'vendor/purify.min.js', 'vendor/katex/katex.min.js',
    'js/rendering/markdown-renderer.js'
  ].map(asset).join('\n;\n'))],
  ['[[chart]]', carried(asset('plugins/card/chart-table.js'))],
  ['[[tables]]', carried(asset('plugins/card/text-tables.js'))],
  ['[[static-media]]', carried(asset('plugins/card/static-media.js'))],
  ['[[resource-address]]', carried(asset('plugins/card/resource-address.js'))],
  ['[[build]]', carried(asset('article/build.js'))],
  ['[[components]]', script(asset('plugins/card/components.js'))],
  ['[[template]]', carried(templateFile ? fs.readFileSync(templateFile, 'utf-8') : asset('article/template.html'))],
  ['[[style]]', carried(styleFile ? fs.readFileSync(styleFile, 'utf-8') : asset('article/article.css'))],
  ['[[markdown-style]]', carried(asset('css/markdown.css'))],
  ['[[katex-style]]', carried(katexStyle)],
  ['[[data]]', carried(JSON.stringify({ source: text, media }))]
]) {
  const at = page.lastIndexOf(place);
  if (at < 0) throw new Error('builder.html has no ' + place);
  page = page.slice(0, at) + value + page.slice(at + place.length);
}
if (htmlOut) fs.writeFileSync(htmlOut, page);
if (missing.length) console.error('这些附件没有取到：' + missing.join('、'));
if (htmlOnly) process.exit(0);

const name = path.basename(target).replace(/\.png$/i, '');
const renderScript = path.resolve(here, '../../../plugin/tool/src/main/resources/harness/render-article.sh');
const made = spawnSync('sh', [renderScript, name], { input: page, encoding: 'utf-8', maxBuffer: 64 * 1024 * 1024 });
const said = (made.stdout || '').split('\n=====IMAGE')[0];
const kept = (said.match(/^PATH (.+)$/m) || [])[1];
const size = said.match(/^SIZE (\d+) (\d+)$/m);
if (!kept || !size) { console.error(said.trim() || made.stderr || '出图失败'); process.exit(1); }
if (path.resolve(kept) !== target) fs.copyFileSync(kept, target);
console.log(`${target}: ${size[1]} x ${size[2]}`);
