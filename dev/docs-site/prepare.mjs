import {cp,mkdir,readFile,readdir,rm,stat,writeFile} from 'node:fs/promises';
import path from 'node:path';
import {fileURLToPath} from 'node:url';
import {unified} from 'unified';
import remarkParse from 'remark-parse';
import remarkGfm from 'remark-gfm';
import remarkStringify from 'remark-stringify';
import {canonicalName,digest,localeRoute,missingTranslation,sectionPairs,sharedSectionIds,translationState,sourceAnchor} from './localization.mjs';

const site=fileURLToPath(new URL('./',import.meta.url));
const root=path.resolve(site,'../..'),docs=path.join(root,'docs');
const content=path.join(site,'build/content'),translations=path.join(site,'build/i18n'),reference=path.join(site,'build/static/reference');
const github='https://github.com/mindtravel/Reduction';
const markdown=unified().use(remarkParse).use(remarkGfm).use(remarkStringify);
const reviews=JSON.parse(await readFile(path.join(site,'translations.json'),'utf8'));
const moduleDocuments=[
 'plugin/standard/cards/format/process-states.md','plugin/standard/cards/format/routes.md','plugin/standard/cards/format/renderer.md','plugin/standard/cards/format/privacy.md',
 'plugin/standard/cards/format/component-operations.md','plugin/standard/cards/format/export-commit.md',
 'dev/checks/support/model/README.md','dev/checks/platform/android/android-debug.md',
 'dev/build/models/README.md','dev/build/models/README.en.md','platform/windows/public-sync/README.md',
];
const htmlResources=new Map([
 ['overview/interaction-states-simple.html',['overview/mermaid.min.js']],
 ['site/index.html',['site/styles.css','site/assets/favicon.svg','site/assets/letter-hand.woff2','site/assets/letter-hand-OFL.txt',
 ...['voice','library','card'].flatMap(n=>['site/assets/shot-'+n+'.png','site/assets/shot-'+n+'-black.png'])]],
]);
const assetExtensions=new Set(['.png','.jpg','.jpeg','.svg','.gif','.webp','.pdf','.zip']);
const assets=new Set(),files=new Map(),pages=new Map(),missingTargets=new Set();
const slash=v=>v.split(path.sep).join('/'),encoded=v=>v.split('/').map(encodeURIComponent).join('/');
const front=s=>/^(?:\uFEFF)?---\r?\n[\s\S]*?\r?\n---(?:\r?\n|$)/.exec(s)?.[0]??'';
async function findMarkdown(directory){
 const result=[];
 for(const e of await readdir(directory,{withFileTypes:true})){
  const target=path.join(directory,e.name);
  if(e.isDirectory())result.push(...await findMarkdown(target));
  else if(e.isFile()&&e.name.endsWith('.md'))result.push(target);
 }return result;
}
async function register(file,relative){
 const name=canonicalName(relative),locale=relative.endsWith('.en.md')?'en':'zh-Hans';
 const page=pages.get(name)??{name};
 if(page[locale])throw Error('Duplicate '+locale+' document: '+name);
 page[locale]={file,source:await readFile(file,'utf8')};pages.set(name,page);files.set(file,{name,locale});
}
for(const file of(await findMarkdown(docs)).sort())await register(file,slash(path.relative(docs,file)));
for(const name of moduleDocuments)await register(path.join(root,name),name);
for(const page of pages.values()){
 if(!page['zh-Hans'])throw Error('English document has no Chinese source: '+page.name);
 const original=page['zh-Hans'];
 page.state=translationState(original.source,page.en?.source,reviews[slash(path.relative(root,original.file))]?.sourceSha256);
 page.sections=sectionPairs(original.source.slice(front(original.source).length),page.en?.source.slice(front(page.en.source).length),page.state);
}
const sourceLink=(relative,directory,suffix)=>github+(directory?'/tree/main/':'/blob/main/')+encoded(relative)+suffix;
async function rewriteUrl(raw,file,line,locale){
 if(!raw||/^(?:[?]|\/\/|[a-z][a-z\d+.\-]*:)/i.test(raw))return raw;
 if(raw.startsWith('#')){
  const current=pages.get(files.get(file).name),id=decodeURIComponent(raw.slice(1));
  return '#'+(locale==='en'?current.sections.englishIds.get(id)??id:id);
 }
 const [,location,suffix]=/^([^?#]+)([\s\S]*)$/.exec(raw),decoded=decodeURIComponent(location);
 const target=decoded.startsWith('/')?path.resolve(root,'.'+decoded):path.resolve(path.dirname(file),decoded);
 const relative=slash(path.relative(root,target));
 if(relative==='..'||relative.startsWith('../')||path.isAbsolute(relative))throw Error('Link leaves repository: '+raw);
 const info=await stat(target).catch(e=>{if(!['ENOENT','ENOTDIR'].includes(e.code))throw e;return null;});
 if(!info){missingTargets.add(slash(path.relative(root,file))+':'+line+': '+relative);return sourceLink(relative,false,suffix);}
 if(info.isDirectory())return sourceLink(relative,true,suffix);
 if(files.has(target)){
  const destination=files.get(target),current=files.get(file),page=pages.get(destination.name);
  const selfSwitch=current.name===destination.name&&current.locale!==destination.locale;
  const targetLocale=destination.locale==='en'?'en':selfSwitch?'zh-Hans':locale;
  let anchor=suffix;
  if(anchor.startsWith('#')){const id=decodeURIComponent(anchor.slice(1));anchor='#'+(targetLocale==='en'?page.sections.englishIds.get(id)??id:id);}
  if(targetLocale!==locale)return 'locale://'+localeRoute(destination.name,targetLocale)+anchor;
  const next=path.posix.relative(path.posix.dirname(current.name),destination.name);
  return(next.startsWith('../')?'':'./')+encoded(next)+anchor;
 }
 if(relative.startsWith('docs/')){
  const resource=relative.slice(5);
  if(htmlResources.has(resource)||assetExtensions.has(path.extname(resource).toLowerCase())){
   assets.add(resource);for(const sibling of htmlResources.get(resource)??[])assets.add(sibling);
   const url='/reference/'+encoded(resource)+suffix;
   return htmlResources.has(resource)?'pathname://'+url:url;
  }
 }return sourceLink(relative,false,suffix);
}
async function render(page,locale){
 const translated=locale==='en',entry=page[locale];
 if(!entry)return missingTranslation(page.name,page['zh-Hans'].source);
 const metadata=front(entry.source);let body=entry.source.slice(metadata.length);
 if(translated)body=sharedSectionIds(body,page.sections);
 const changed=new Set();
 async function visit(node,containingLink){
  const isLink=['link','image','definition'].includes(node.type),outer=containingLink??(isLink?node:undefined);
  if(isLink){const next=await rewriteUrl(node.url,entry.file,node.position.start.line,locale);if(next!==node.url){
   if(next.startsWith('locale://')&&node.type==='link'){
    const label=node.children.map(part=>part.value??'').join('');
    node.type='html';node.value=sourceAnchor(next.slice('locale://'.length),label);delete node.children;delete node.url;
   }else node.url=next;
   changed.add(outer);
  }}
  for(const child of node.children??[])await visit(child,outer);
 }
 await visit(markdown.parse(body));
 for(const node of [...changed].sort((a,b)=>b.position.start.offset-a.position.start.offset)){
  const block=node.type==='definition'?node:{type:'paragraph',children:[node]};
  body=body.slice(0,node.position.start.offset)+markdown.stringify({type:'root',children:[block]}).trimEnd()+body.slice(node.position.end.offset);
 }
 let notice='';
 if(translated){
  const descriptions={synchronized:'This translation matches the reviewed Chinese source.',
   unreviewed:'This translation has not yet been checked against the current Chinese source.',
   stale:'The Chinese source has changed since this translation was reviewed. Check the source before implementing this protocol.'};
  notice='> **Translation status: '+page.state+'.** '+descriptions[page.state]+' '+sourceAnchor(localeRoute(page.name,'zh-Hans'),'Chinese source')+'.\n\n';
  if(!page.sections.paired&&page.sections.zh.some(h=>h.depth>1)){
   const existing=new Set(page.sections.en.map(h=>h.id)),missing=page.sections.zh.filter(h=>h.depth>1&&!existing.has(h.id));
   if(missing.length)body+='\n\n<details>\n<summary>Source sections awaiting translation alignment</summary>\n\n'+missing.map(h=>
    '### Source section: '+h.title+' {#'+h.id+'}\n\n'+sourceAnchor(localeRoute(page.name,'zh-Hans')+'#'+encodeURIComponent(h.id),'Read this source section')+'.\n').join('\n')+'\n</details>\n';
  }
 }
 const header=page.name==='index.md'?'---\nslug: /\ntitle: '+(translated?'Developer documentation':'开发者文档')+
  '\nsidebar_label: '+(translated?'Developer documentation':'开发者文档')+'\nsidebar_position: 0\n---\n\n':metadata;
 return header+notice+body;
}
const prepared=[];
for(const page of pages.values())for(const locale of ['zh-Hans','en'])prepared.push({name:page.name,locale,source:await render(page,locale)});
if(missingTargets.size)throw Error('Broken source links:\n'+[...missingTargets].join('\n'));
for(const directory of [content,translations,reference]){
 if(!directory.startsWith(path.join(site,'build')+path.sep))throw Error('Invalid generated directory');
 await rm(directory,{recursive:true,force:true});
}
for(const page of prepared){
 const directory=page.locale==='en'?path.join(translations,'en/docusaurus-plugin-content-docs/current'):content;
 const target=path.join(directory,page.name);await mkdir(path.dirname(target),{recursive:true});await writeFile(target,page.source);
}
const categoryLabels={
 plugin:['插件','Plugins'],core:['核心','Core'],harness:['Harness','Harness'],tool:['工具','Tools'],prompt:['提示词','Prompts'],
 versions:['版本','Versions'],verify:['验收','Checks'],shared:['共享模块','Shared modules'],card:['CARD','CARD'],
 personal:['个人库','Personal library'],application:['应用','Application'],web:['网页','Web'],dev:['开发','Development'],
 maintenance:['维护','Maintenance'],verification:['实测','Verification'],device:['设备','Devices'],windows:['Windows','Windows'],
 android:['Android','Android'],overview:['概览','Overview'],site:['网站','Site'],services:['服务','Services'],
 account:['账户','Accounts'],build:['构建','Build'],models:['模型','Models'],checks:['测试','Checks'],skills:['技能','Skills'],
 chief:['工作区主管','Workspace Chief'],
 platform:['平台','Platforms'],runtime:['运行机制','Runtime'],data:['数据','Data'],logging:['日志','Logging'],
 diagnostics:['诊断','Diagnostics'],standard:['标准插件','Standard plugins'],cards:['卡片','Cards'],format:['格式','Format'],
 storage:['存储','Storage'],loading:['装配','Loading'],permissions:['权限','Permissions'],chat:['对话','Chat'],skill:['技能','Skills'],
};
const directories=new Set();
for(const {name} of prepared){let parent=path.posix.dirname(name);while(parent!=='.'){directories.add(parent);parent=path.posix.dirname(parent);}}
for(const locale of ['zh-Hans','en'])for(const directory of directories){
 const target=path.join(locale==='en'?path.join(translations,'en/docusaurus-plugin-content-docs/current'):content,directory,'_category_.json');
 const basename=path.posix.basename(directory),label=categoryLabels[basename]?.[locale==='en'?1:0]??basename;
 await writeFile(target,JSON.stringify({key:directory,label},null,2));
}
const navbar=path.join(translations,'en/docusaurus-theme-classic');await mkdir(navbar,{recursive:true});
await writeFile(path.join(navbar,'navbar.json'),JSON.stringify({title:{message:'Reduction Developer Docs'},'item.label.插件协议':{message:'Plugin protocols'}},null,2));
for(const name of assets){const target=path.join(reference,name);await mkdir(path.dirname(target),{recursive:true});await cp(path.join(docs,name),target);}
const report=[...pages.values()].map(page=>({id:page.name,state:page.state,sectionsAligned:page.sections.paired,sourceSha256:digest(page['zh-Hans'].source),english:page.en?slash(path.relative(root,page.en.file)):null}));
await writeFile(path.join(site,'build/translation-status.json'),JSON.stringify(report,null,2));
console.log('Prepared '+pages.size+' document pairs: '+['synchronized','unreviewed','stale','missing'].map(s=>s+'='+report.filter(p=>p.state===s).length).join(', '));
