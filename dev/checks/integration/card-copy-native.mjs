import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {withCardPage} from '../../../plugin/standard/cards/format/test/js/browser-test.mjs';
import {readDocumentedMachine} from '../support/model/documented-machine.mjs';

const endpoint = process.argv[2];
assert.match(endpoint, /^http:\/\/127\.0\.0\.1:\d+\/copy$/);
const assets = new URL('../../../build/generated/webAssets/',import.meta.url);
const result = await withCardPage(async page => {
  for (const script of ['vendor/marked.umd.js','vendor/katex/katex.min.js','js/components/html/markdown-renderer.js'])
    await page.addScriptTag({path:fileURLToPath(new URL(script,assets))});
  return page.evaluate(async endpoint => {
    const calls=[],copies=[];
    window.Android={publicCardCopy(raw) {
      const xhr=new XMLHttpRequest(); xhr.open('POST',endpoint,false); xhr.setRequestHeader('Content-Type','text/plain'); xhr.send(raw);
      const result=JSON.parse(xhr.responseText); calls.push({request:JSON.parse(raw),result}); return xhr.responseText;
    },copyText:text=>{copies.push(text);}};
    const {default:reader}=await import('/js/features/cards/source-markdown-reader.js');
    const {mountHtml}=await import('/js/components/html/index.js');
    const {copyPublicCard}=await import('/js/components/html/source.js');
    const {htmlFields}=await import('/js/features/cards/html-fields.js');
    const cases=[];
    async function rendered(source,markdown=true,ready) {
      const target=document.querySelector('main');
      if(markdown) reader.mount(target,{text:source}); else mountHtml(target,source,ready);
      const iframe=target.querySelector('iframe');
      await new Promise((resolve,reject)=>{
        let count=0; const inspect=()=>{
          if(iframe.contentDocument?.querySelector('[data-card-copy]')) return resolve();
          if(count++>100) return reject(Error('copy controls did not mount'));
          setTimeout(inspect,20);
        }; inspect();
      });
      return iframe.contentDocument;
    }
    const ticks=String.fromCharCode(96).repeat(3);
    const samples=[
      {id:'inline-formula',source:'Formula $x+y$\n',selector:'p',expected:'Formula $x+y$'},
      {id:'block-formula',source:'$$\nx^2+y^2\n$$\n',selector:'figure',expected:'x^2+y^2'},
      {id:'source',source:ticks+'js\nconst x = "<tag>";\n'+ticks+'\n',selector:'pre',expected:'const x = "<tag>";'},
      {id:'table',source:'| Item | Value |\n|---|---|\n| A | 3 |\n',selector:'table',expected:'A\t3'},
      {id:'duplicate',source:'same\n\nsame\n',selector:'p:last-of-type',expected:'same'},
      {id:'quote',source:'> quoted $x+y$\n',selector:'blockquote',expected:'quoted $x+y$'},
      {id:'list',source:'- first\n- second $x+y$\n',selector:'li:last-child',expected:'second $x+y$'},
      {id:'nested-list',source:'- first\n  - nested $x+y$\n- last\n',selector:'li li',expected:'nested $x+y$'},
    ];
    for(const sample of samples) {
      const doc=await rendered(sample.source);
      const node=doc.querySelector(sample.selector);
      const before=copies.length;
      const button=node.querySelector('[data-card-copy]') ||
        (sample.id==='source' ? node.previousElementSibling?.querySelector('[data-card-copy]') : node.parentElement.querySelector('[data-card-copy]'));
      if(!button) throw Error(sample.id+': actual copy button missing');
      button.click();
      for(let attempt=0;attempt<100 && copies.length===before && !button.title;attempt++) await new Promise(resolve=>setTimeout(resolve,20));
      if(button.title) throw Error(sample.id+': '+button.title+' '+JSON.stringify(calls.at(-1)));
      if(copies.length!==before+1 || !copies.at(-1).includes(sample.expected)) throw Error(sample.id+': '+JSON.stringify(calls.at(-1)));
      if(sample.id==='list' && copies.at(-1).includes('first') || sample.id==='nested-list' && copies.at(-1).includes('last')) throw Error('copied a different list component');
      const last=calls.at(-1); cases.push({id:sample.id,...last});
      const target=calls.at(-1).request.selection;
      if(sample.id==='duplicate' && target.start!==6) throw Error('duplicate component lost source identity');
    }
    const html='<html><body><p id=public>PUBLIC<card-private>PRIVATE_NESTED</card-private></p><card-private><p id=secret>PRIVATE_PARENT</p></card-private><table data-chart="bar"><tbody><tr><td>A</td><td>3</td></tr></tbody></table></body></html>';
    const doc=await rendered(html,false);
    await copyPublicCard({card:'fixture',source:html,kind:'block',node:doc.querySelector('#public')});
    if(copies.at(-1)!=='PUBLIC') throw Error('nested private was copied');
    await copyPublicCard({card:'fixture',source:html,kind:'block',node:doc.querySelector('table')});
    if(!copies.at(-1).includes('A\t3')) throw Error('chart source table copy failed');
    const digest=[...new Uint8Array(await crypto.subtle.digest('SHA-256',new TextEncoder().encode(html)))].map(n=>n.toString(16).padStart(2,'0')).join('');
    const secret='<p id=secret>PRIVATE_PARENT</p>';
    const privateRequest={card:'fixture',kind:'block',source:html,selection:{format:'html',start:html.indexOf(secret),end:html.indexOf(secret)+secret.length,sourceSha256:digest}};
    const rejected=JSON.parse(Android.publicCardCopy(JSON.stringify(privateRequest)));
    if(!rejected.error) throw Error('detached private range accepted');
    const previous=copies.length;
    const stale={...cases[0].request,source:'changed original'};
    const staleResult=JSON.parse(Android.publicCardCopy(JSON.stringify(stale)));
    if(!staleResult.error || copies.length!==previous) throw Error('stale copy changed clipboard');
    const oldResult=JSON.parse(Android.publicCardCopy(JSON.stringify({card:'fixture',kind:'block',source:html,fragment:'<p>PUBLIC</p>'})));
    if(!oldResult.error) throw Error('legacy fragment still accepted');
    let source='<html><body><p>before editing</p></body></html>';
    const editor=htmlFields(source,value=>{source=value;},()=>{});
    const host=document.querySelector('main');
    const frame=mountHtml(host,editor.html,doc=>editor.bindCopies(doc),'fixture',{readCopy:()=>({card:'fixture',source})});
    await new Promise(resolve=>setTimeout(resolve,60));
    await copyPublicCard({card:'fixture',source,kind:'block',node:frame.contentDocument.querySelector('p')});
    if(copies.at(-1)!=='before editing') throw Error('prepared read view lost its original range');
    editor.bind(frame.contentDocument);
    const field=frame.contentDocument.querySelector('[data-reduction-field]');
    field.textContent='after editing'; field.dispatchEvent(new frame.contentWindow.InputEvent('input',{bubbles:true}));
    await copyPublicCard({card:'fixture',source,kind:'block',node:field.closest('p')});
    if(copies.at(-1)!=='after editing') throw Error('live editor range did not follow authored text');
    const copyCount=copies.length;
    const switched=copyPublicCard({card:'fixture',source,kind:'block',node:field.closest('p')});
    frame.remove();
    let switchedError;
    try { await switched; } catch(error) { switchedError=error.message; }
    if(!switchedError || copies.length!==copyCount) throw Error('detached reader wrote clipboard');
    return {cases,copies,privateRejected:rejected.error,staleRejected:staleResult.error,oldRejected:oldResult.error,calls};
  },endpoint);
},{editor:true,reader:true,nativeOrigin:new URL(endpoint).origin});
const {machine}=await readDocumentedMachine(new URL('../../../docs/plugin/standard/cards/format/copy-selection.md',import.meta.url),{
  section:'CARD 复制目标与原文',labels:{CP01:'渲染组件提供原文定位',CP02:'原文版本与公开范围一致',CP03:'版本或范围失效',CP04:'目标位于私密祖先',CP05:'真实宿主返回公开文字'}
});
const traces=result.cases.map(()=>[{event:'CP01',state:'Bound'},{event:'CP02',state:'Public'},{event:'CP05',state:'Copied'}]);
traces.push([{event:'CP01',state:'Bound'},{event:'CP03',state:'Rejected'}],[{event:'CP01',state:'Bound'},{event:'CP04',state:'Rejected'}]);
machine.verifyCoverage(traces);
assert.throws(()=>machine.verifyTrace([{event:'CP01',state:'Bound'},{event:'CP04',state:'Copied'}]),/CP04/);
console.log(JSON.stringify({status:'passed',cases:result.cases.map(row=>row.id),copies:result.copies,privateRejected:result.privateRejected,staleRejected:result.staleRejected}));
