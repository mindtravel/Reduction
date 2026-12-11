import test from 'node:test';
import assert from 'node:assert/strict';
import {withCardPage} from './browser-test.mjs';
import {readDocumentedMachine} from '../../../../../../dev/checks/support/model/documented-machine.mjs';

test('move dialog offers a workspace folder that holds no card yet', async()=>{
  const offered=await withCardPage(page=>page.evaluate(async()=>{
    const {chooseCardDestination}=await import('/js/features/cards/card-lifecycle.js');
    const {registerFolderRowExtension}=await import('/js/ui/folder-row-decorations.js');
    registerFolderRowExtension({folderNames:()=>['empty-workspace']});
    const scope='1'.repeat(64);
    window.Android={cardWriteScope:()=>scope,cardEditorSnapshot:()=>JSON.stringify({cardId:'fixture-card',path:'A/note',revision:'1'.repeat(64),scope,content:'v'})};
    chooseCardDestination('fixture-card','A/note',[{name:'A/note'},{name:'B/other'}],()=>{},()=>{});
    const dialog=document.querySelector('dialog[open]');
    const values=[...dialog.querySelector('select').options].map(option=>option.value);
    dialog.close();
    return values;
  }),{editor:true});
  assert.deepEqual(offered,['','A','B','empty-workspace']);
});

test('move dialog reviews fresh versions, while uncertain requests retain the original bytes', async()=>{
  const result=await withCardPage(page=>page.evaluate(async()=>{
    const {chooseCardDestination}=await import('/js/features/cards/card-lifecycle.js');
    const scope='1'.repeat(64), id='fixture-card';
    let revision=1,reads=0,drop=false;
    const requests=[],known=new Map(),notices=[],traces=[];
    window.Android={cardWriteScope:()=>scope,cardEditorSnapshot:()=>{reads++;return JSON.stringify({cardId:id,path:'A/note',revision:String(revision).repeat(64),scope,content:'version '+revision});},
      submitCardWrite(raw) {
        requests.push(raw);const request=JSON.parse(raw);
        if(known.has(request.operationId))return JSON.stringify(known.get(request.operationId));
        const result=request.revision===String(revision).repeat(64)?{status:'moved',cardId:id,path:request.path}:{status:'version_conflict'};
        known.set(request.operationId,result);
        if(drop){drop=false;throw Error('lost after real fixture commit');}
        return JSON.stringify(result);
      }};
    function open(){chooseCardDestination(id,'A/note',[{name:'B/other'},{name:'C/other'}],()=>{},text=>notices.push(text));const dialog=document.querySelector('dialog[open]');return {dialog,select:dialog.querySelector('select'),move:[...dialog.querySelectorAll('button')].find(n=>n.textContent.includes('移动'))};}
    const first=open();first.select.value='B';revision=2;first.move.click();
    if(first.move.textContent!=='核对当前版本')throw Error('version conflict did not stop for review');
    const a=[{event:'MV01',state:'Conflict'}];first.move.click();
    if(first.dialog.querySelector('pre').textContent!=='version 2'||requests.length!==1)throw Error('review submitted instead of displaying');
    a.push({event:'MV02',state:'Reviewed'});first.move.click();
    if(first.dialog.open)throw Error('reviewed move failed');a.push({event:'MV03',state:'Moved'});traces.push(a);
    const second=open();second.select.value='C';revision=3;second.move.click();second.move.click();revision=4;second.move.click();
    if(second.move.textContent!=='核对当前版本')throw Error('stale review unexpectedly moved');
    traces.push([{event:'MV01',state:'Conflict'},{event:'MV02',state:'Reviewed'},{event:'MV04',state:'Conflict'}]);second.dialog.close();
    const third=open();third.select.value='B';drop=true;third.move.click();
    if(!third.select.disabled||third.move.textContent!=='重试移动')throw Error('unknown result allowed new intent');
    const firstRaw=requests.at(-1);third.select.value='C';third.move.click();
    if(requests.at(-1)!==firstRaw||third.dialog.open)throw Error('retry did not keep original request');
    traces.push([{event:'MV05',state:'Pending'},{event:'MV06',state:'Moved'}]);
    return {traces,reads,requests:requests.map(JSON.parse),notices};
  }),{editor:true});
  assert.equal(result.reads,5);
  assert.equal(result.requests[0].revision,'1'.repeat(64));
  assert.equal(result.requests[1].revision,'2'.repeat(64));
  assert.equal(result.requests.at(-1).path,'B/note');
  const {machine}=await readDocumentedMachine(new URL('../../../../../../docs/data/storage/card-management.md',import.meta.url),{
    section:'移动发生冲突后继续',labels:{MV01:'原版本移动被拒绝',MV02:'读取并展示当前版本',MV03:'按核对版本移动成功',MV04:'核对后再次变化',MV05:'移动结果不明',MV06:'原请求重试返回成功'}});
  machine.verifyCoverage(result.traces);
  assert.throws(()=>machine.verifyTrace([{event:'MV01',state:'Moved'}]),/MV01/);
});

test('multiple text conflicts share stable component correspondence and ambiguous structures are rejected',async()=>{
  const result=await withCardPage(page=>page.evaluate(async()=>{
    const {planMerge}=await import('/js/features/cards/merge.js');
    const html=body=>'<!doctype html><html><body>'+body+'</body></html>';
    const base=html('<p>A</p><p>B</p>');
    const both=planMerge(base,html('<p>A local</p><p>B local</p>'),html('<p>A remote</p><p>B remote</p>'));
    if(both?.conflicts.length!==2)throw Error('two text conflicts were treated as structure');
    const chosen=both.finish(['A chosen','B chosen']);
    const independent=planMerge(base,html('<p>A local</p><p>B</p>'),html('<p>A</p><p>B remote</p>'));
    const merged=independent?.finish([]);
    const ambiguous=planMerge(html('<p>same</p><p>same</p>'),html('<p>mine</p><p>same</p>'),html('<p>remote</p><p>same</p>'));
    const reordered=planMerge(base,html('<p>A local</p><p>B</p>'),html('<p>B</p><p>A remote</p>'));
    const structure=planMerge(base,html('<h2>A local</h2><p>B</p>'),html('<p>A</p><p>B</p>'));
    const privatePlan=planMerge(html('<card-private><p>A</p><p>B</p></card-private>'),html('<card-private><p>A local</p><p>B local</p></card-private>'),html('<card-private><p>A remote</p><p>B remote</p></card-private>'));
    return {conflicts:both.conflicts.length,chosen,merged,ambiguous:ambiguous===null,reordered:reordered===null,structure:structure===null,privateFlags:privatePlan?.conflicts.map(row=>row.private)};
  }),{editor:true});
  assert.match(result.chosen,/<p>A chosen<\/p><p>B chosen<\/p>/);
  assert.match(result.merged,/<p>A local<\/p><p>B remote<\/p>/);
  assert(result.ambiguous&&result.reordered&&result.structure);
  assert.deepEqual(result.privateFlags,[true,true]);
  const {machine}=await readDocumentedMachine(new URL('../../process-states.md',import.meta.url),{
    section:'本机文字合并验收状态',labels:{MG01:'独立文字改动一起保留',MG02:'多段分歧分别列出',MG03:'结构变化或重复组件无法定位',MG04:'按逐处选择生成合并稿'}});
  machine.verifyCoverage([[{event:'MG01',state:'Merged'}],[{event:'MG02',state:'Conflicts'},{event:'MG04',state:'Merged'}],[{event:'MG03',state:'Rejected'}]]);
  assert.throws(()=>machine.verifyTrace([{event:'MG03',state:'Merged'}]),/MG03/);
});
