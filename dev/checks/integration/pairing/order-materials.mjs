import assert from 'node:assert/strict';
import path from 'node:path';
import {createHash, randomUUID} from 'node:crypto';
import {DatabaseSync} from 'node:sqlite';

// Populate the disposable paired desktop with a published delivery that spans two pages.
export async function checkOrderMaterials(phone, until, lab, workspace) {
  const project='desktop-witness', order=randomUUID(), ticket=randomUUID();
  const title='测试工单资料', summary='已生成测试汇报', note='已核对样本的来源';
  const markdown='首段说明\n'+'测试内容。'.repeat(810)+'\n末页核对完成';
  const revision=createHash('sha256').update(markdown).digest('hex');
  const dir=path.join(lab,'data','workspace-chiefs');
  const orders=new DatabaseSync(path.join(dir,'work-orders.sqlite3'));
  try {
    orders.prepare('INSERT INTO delivery_order VALUES(?,?,?,?,?,?,?,?)').run(order,project,title,'测试交付','检查报告','docs','open',1);
    orders.prepare('INSERT INTO order_evidence VALUES(?,?,?,?,?,?,?)').run(randomUUID(),order,workspace,'test',note,'',1);
  } finally {orders.close();}
  const db=new DatabaseSync(path.join(dir,'tickets.sqlite3'));
  try {
    const body={id:ticket,project,root:workspace,goal:title,orderId:order,status:'done',phase:'已交付',updated:1,nodes:[]};
    db.prepare('INSERT INTO ticket VALUES(?,?,?,?,?,?)').run(ticket,project,ticket,'done',1,JSON.stringify(body));
    db.prepare('INSERT INTO chief_report(ticket,project,root,revision,published,title,status,summary,markdown) VALUES(?,?,?,?,?,?,?,?,?)')
      .run(ticket,project,workspace,revision,1,title,'done',summary,markdown);

    async function click(selector,label) {
      const clickMatch=(selector,label)=>{
        const controls=Array.from(document.querySelectorAll(selector));
        const match=controls.find(el=>el.getClientRects().length && (!label || el.textContent.trim()===label));
        if(!match)return false;
        match.click();
        return true;
      };
      const expression='('+clickMatch+')('+JSON.stringify(selector)+','+JSON.stringify(label || '')+')';
      await until('Android control '+(label || selector),()=>phone(expression));
    }
    const content='#runRows .chief-content';
    const has=text=>phone('document.querySelector('+JSON.stringify(content)+')?.innerText.includes('+JSON.stringify(text)+')');
    await click('#openChief');
    await click('#userQuestionButton');
    await until('paired phone selected stored question',()=>phone('(()=>{const select=document.querySelector("#userQuestionPopover .question-select");const option=select&&[...select.options].find(option=>option.textContent.includes("测试工单资料"));if(!option)return false;select.value=option.value;select.dispatchEvent(new Event("change",{bubbles:true}));return true;})()'));
    await until('paired phone rendered stored question',()=>phone('document.querySelector("#userQuestionPopover[open] textarea")?.getAttribute("aria-label")==="你的回答"'));
    await click('#userQuestionPopover .question-close');
    await until('paired Android opened the witness workspace',()=>phone(`(()=>{
      const crumb=document.querySelector('#runRows[data-screen="tasks"] button[aria-current="page"]');
      if(crumb?.textContent===${JSON.stringify(project)})return true;
      const entry=document.querySelector('#runRows [data-workspace="desktop-witness"]');
      if(entry?.getClientRects().length)entry.click();
      return false;
    })()`));
    await click('#runRows button[aria-controls="chiefFilterOptions"]');
    await until('paired Android selected the order overview',()=>phone(`(()=>{
      const mode=document.querySelector('#runRows select[aria-label="工单视图"]');
      if(!mode?.getClientRects().length)return false;
      mode.value='orders';mode.dispatchEvent(new Event('change',{bubbles:true}));
      return true;
    })()`));
    await click(content+' [data-task-kind="order"] strong',title);
    await until('order confirmation entry',()=>phone('Boolean(document.querySelector("#runRows .chief-content .question-entry")?.getClientRects().length)'));
    assert.equal(await has('验收条件：'),false);
    assert(await has(summary),'A concrete finding must be visible before opening evidence');
    await click(content+' summary','查看依据');
    await until('Android order summary',()=>has(summary));
    assert.equal(await has('首段说明'),false);
    await click(content+' summary','查看完整汇报');
    await until('first report page',()=>has('首段说明'));
    assert.equal(await has('末页核对完成'),false);
    await click(content+' button','继续读取');
    await until('last report page',()=>has('末页核对完成'));
    await click(content+' summary','查看验收记录');
    await until('Android order evidence',()=>has(note));
    assert.equal(await has('通过验收'),false);
    assert.equal(db.prepare('SELECT received FROM chief_report WHERE ticket=?').get(ticket).received,0);
    assert.equal(db.prepare('SELECT count(*) AS n FROM chief_report_page WHERE ticket=?').get(ticket).n,0);
    await click(content+' .question-entry');
    await until('same order in the shared question popover',()=>phone('(()=>{const form=document.querySelector("#userQuestionPopover[open] .user-question");if(!form)return false;const id=JSON.parse(form.dataset.questionId);return id[0]==='+JSON.stringify(project)+'&&id[1]==='+JSON.stringify(order)+';})()'));
    await click('#userQuestionPopover[open] button','符合要求');
    await until('review decision from the paired phone',()=>has('已通过验收'));
    const saved=db.prepare('SELECT decision FROM order_review WHERE ticket=? AND revision=?').get(ticket,revision);
    assert.equal(saved.decision,'accepted');
    console.log('PASS paired Android order displayed a two-page Chief report and evidence, preserving Assistant read state');
  } finally {db.close();}
}

