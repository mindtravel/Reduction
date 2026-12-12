import test from 'node:test';
import assert from 'node:assert/strict';
import {withCardPage} from './browser-test.mjs';

test('a 400-row table reuses one directory throughout drag and keyboard selection',async()=>{
  await withCardPage(async page=>{
    const result=await page.evaluate(async()=>{
      const {bindTableSelection}=await import('/js/features/cards/table-selection.js');
      const table=document.createElement('table');table.dataset.reductionTableIndex='0';
      const body=table.createTBody(), rows=[];
      for(let r=1;r<=400;r++) {
        const line=body.insertRow(),items=[];
        for(let c=1;c<=6;c++){line.insertCell().textContent='value';items.push({row:r,column:c,rowSpan:1,colSpan:1,cellRef:r+'/'+c,text:'value'});}
        rows.push(items);
      }
      document.body.append(table);
      let reads=0,writes=0,commits=0,command;
      bindTableSelection(document,{source:()=>'draft',apply:(source,op)=>{
        if(!op){reads++;return {revision:'r',blocks:[{sourceTableIndex:0,tableEditable:true,tableRef:'t',rows}]};}
        writes++;command=op;return {source:'updated'};
      },commit:()=>commits++});
      const bar=table.previousElementSibling;
      bar.querySelector('button').click();
      body.rows[399].cells[5].dispatchEvent(new PointerEvent('pointerdown',{bubbles:true,button:0}));
      const samples=[];
      for(let r=398;r>=0;r--){
        const start=performance.now();
        body.rows[r].cells[0].dispatchEvent(new PointerEvent('pointermove',{bubbles:true,buttons:1}));
        samples.push(performance.now()-start);
      }
      table.dispatchEvent(new KeyboardEvent('keydown',{bubbles:true,key:'ArrowRight',shiftKey:true}));
      const before={reads,writes,commits};
      [...bar.querySelectorAll('button')].find(b=>b.textContent==='合并').click();
      return {before,after:{reads,writes,commits},selection:command.selection,p95:samples.sort((a,b)=>a-b)[379]};
    });
    assert.deepEqual(result.before,{reads:1,writes:0,commits:0});
    assert.deepEqual(result.after,{reads:1,writes:1,commits:1});
    assert.deepEqual(result.selection,{start:{row:1,column:2},end:{row:400,column:6}});
    assert(result.p95<16,'Selection handler exceeds 16 ms');console.log(JSON.stringify(result));
  },{editor:true});
});
