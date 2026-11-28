import {createHash} from 'node:crypto';
import GithubSlugger from 'github-slugger';
import {unified} from 'unified';
import remarkParse from 'remark-parse';
import remarkGfm from 'remark-gfm';

const parser = unified().use(remarkParse).use(remarkGfm);
export const digest = source => createHash('sha256').update(source.replace(/\r\n/g, '\n')).digest('hex');
export const canonicalName = relative => relative.replace(/\.en\.md$/, '.md').replace(/(^|\/)README(?=\.md$)/, '$1index');
export const route = name => {
  const parts = name.replace(/\.md$/, '').split('/');
  const leaf = parts.at(-1);
  if (leaf === 'index' || parts.length > 1 && leaf.toLowerCase() === parts.at(-2).toLowerCase()) parts.pop();
  return '/' + parts.join('/');
};
export const localeRoute = (name, locale) => (locale === 'en' ? '/en' : '') + route(name);
export const sourceAnchor = (href,label) => '<a href="locale://' + href.replaceAll('&','&amp;').replaceAll('"','&quot;') + '">' + label + '</a>';
const inlineText = node => node.value ?? (node.children ?? []).map(inlineText).join('');

export function headings(source) {
  const slugger = new GithubSlugger(), result = [];
  function visit(node) {
    if (node.type === 'heading') {
      const value = inlineText(node), explicit = /\s+\{#([^}]+)\}\s*$/.exec(value);
      const title = explicit ? value.slice(0, explicit.index) : value;
      result.push({title, id:explicit?.[1] ?? slugger.slug(title), depth:node.depth,
        end:node.position.end.offset, explicit:Boolean(explicit)});
    }
    for (const child of node.children ?? []) visit(child);
  }
  visit(parser.parse(source)); return result;
}
export function translationState(source, english, reviewedHash) {
  if (english == null) return 'missing';
  if (!reviewedHash) return 'unreviewed';
  return digest(source) === reviewedHash ? 'synchronized' : 'stale';
}
export function sectionPairs(chinese, english, state) {
  const zh=headings(chinese), en=headings(english ?? '');
  const paired=state === 'synchronized' && zh.length === en.length && zh.every((h,i)=>h.depth===en[i].depth);
  return {zh,en,paired,englishIds:new Map(en.map((h,i)=>[h.id,paired ? zh[i].id : h.id]))};
}
export function sharedSectionIds(source, sections) {
  if (!sections.paired) return source;
  let output=source;
  for(let i=sections.en.length-1;i>=0;i--){
    const h=sections.en[i],id=sections.zh[i].id;
    if(h.explicit) output=output.slice(0,h.end).replace(/\{#[^}]+\}$/,'{#'+id+'}')+output.slice(h.end);
    else output=output.slice(0,h.end)+' {#'+id+'}'+output.slice(h.end);
  }
  return output;
}
export function missingTranslation(name,chinese){
  const title=name.replace(/\.md$/,'').replace(/\/index$/,'').split('/').at(-1).replace(/[-_]/g,' ')||'Documentation';
  const source=localeRoute(name,'zh-Hans');
  return '# '+title+' — English translation pending\n\n'+
    '> **No English translation is available.** This page preserves the document identity and section links. '+
    sourceAnchor(source,'Read the Chinese source')+'.\n\n'+
    headings(chinese).filter(h=>h.depth>1).map(h=>
      '## Source section: '+h.title.replace(/[\r\n]/g,' ')+' {#'+h.id+'}\n\n'+
      sourceAnchor(source+'#'+encodeURIComponent(h.id),'Read this section in Chinese')+'.\n').join('\n');
}
