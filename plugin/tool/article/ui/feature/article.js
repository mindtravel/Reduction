import { decodeTemplate } from "../../core/host-payload.js";
import { callBridge } from '../../core/bridge.js';
import { ArticleBuild } from '../../../article/runtime.js';

// An article in the app: the card's text set by article/build.js in the template in use, and shown.
// The same script, with the same template, sets the page the long picture is drawn from, so the preview
// here and the published picture are one page. The card's text is read and nothing more.

export const {WIDTH, SCALE} = ArticleBuild;

const KATEX_CSS = new URL('../../../vendor/katex/katex.min.css', import.meta.url).href;
const BUNDLED = new URL('../../../article/', import.meta.url).href;
let katexStyle = null;

/** KaTeX's stylesheet, its fonts named by their full addresses: the page is shown from wherever it is put. */
async function formulaStyle() {
  if (katexStyle === null) {
    const got = await fetch(KATEX_CSS);
    const base = KATEX_CSS.slice(0, KATEX_CSS.lastIndexOf('/') + 1);
    katexStyle = got.ok ? (await got.text()).replace(/url\(([^)]+)\)/g, (_, file) => 'url(' + base + file + ')') : '';
  }
  return katexStyle;
}

const text = async (name) => { const got = await fetch(BUNDLED + name); if (!got.ok) throw new Error('取不到 ' + name); return got.text(); };

/** The template and stylesheet in use: the user's own cards when there are any, the bundled ones otherwise. */
async function inUse() {
  try {
    const told = decodeTemplate(JSON.parse(callBridge('articleTemplate')), 'articleTemplate');
    if (told && told.template && told.style) return told;
  } catch (_) { /* the bundled ones, below */ }
  return { template: await text('template.html'), style: await text('article.css'), problem: null };
}

export async function publicSource(source) {
  const projected = callBridge('projectPublicCard', source);
  if (typeof projected !== 'string') throw Error('无法确认公开内容的隐私规则');
  return projected;
}

/** The whole page of an article. [media] turns the id of something attached into an address to show it from. */
export async function page(source, media = () => '') {
  source = await publicSource(source);
  const [{ template, style, problem }, katexStyle, markdownStyle] = await Promise.all([
    inUse(),
    formulaStyle(),
    text('../css/markdown.css')
  ]);
  return { html: ArticleBuild.page(source, { template, style, katexStyle, markdownStyle, media }), problem };
}

/** Puts an article's page into [frame], an iframe, and waits until its pictures and fonts are in. Returns its height. */
export async function show(frame, source, media) {
  const { html, problem } = await page(source, media);
  await new Promise((resolve) => {
    frame.addEventListener('load', resolve, { once: true });
    frame.srcdoc = html;
  });
  const doc = frame.contentDocument;
  await Promise.all(Array.from(doc.images).map((image) => (image.complete ? 0 : new Promise((r) => { image.onload = image.onerror = r; }))));
  if (doc.fonts && doc.fonts.ready) await doc.fonts.ready;
  return { height: Math.ceil(doc.documentElement.getBoundingClientRect().height), problem };
}
