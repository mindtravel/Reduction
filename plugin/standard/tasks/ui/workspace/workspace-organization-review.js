import { createTextField } from './js/components/text-field.js';
export function reviewOrganization(ticket,request,afterApply){
  const dialog=document.createElement('dialog');dialog.className='chief-review';
  const make=(tag,text)=>{const el=document.createElement(tag);el.textContent=text;return el;};
  dialog.append(make('h3','卡片整理建议'));
  for(const proposal of ticket.proposals){
    const card=document.createElement('section');card.append(make('h4',proposal.title));
    for(const change of proposal.diff){
      const before=make('p',change.beforeStyle+' · '+change.before),after=make('p',change.afterStyle+' · '+change.after);
      before.className='chief-before';after.className='chief-after';
      card.append(make('p',change.reason),before,after);
    }
    const approve=make('button',proposal.receipt?'已确认':'确认修改这张卡'),status=make('p','');
    approve.type='button';approve.className='secondary-btn';approve.disabled=Boolean(proposal.receipt);status.setAttribute('role','status');
    approve.onclick=async()=>{
      approve.disabled=true;
      try{
        const result=await request('approve-organization',{project:ticket.project,id:ticket.id,card:proposal.card,batch:ticket.proposalBatch,revision:proposal.revision});
        status.textContent=result.receipt==='already_in_place'?'当前正文已与提案一致':'已保存';
        approve.textContent='已确认';await afterApply();
      }catch(e){status.textContent=e.message;approve.disabled=false;}
    };
    card.append(approve,status);dialog.append(card);
  }
  if(ticket.proposals.some(p=>!p.receipt)){
    const revise=document.createElement('details'),notes=createTextField({ multiline: true, maxLength: 2000, label: '修改意见' }),again=make('button','在此任务重新拟定');
    const status=make('p','');status.setAttribute('role','status');
    notes.placeholder='修改意见（可选）';again.type='button';again.className='secondary-btn';
    let previous,requestId;
    again.onclick=async()=>{
      const feedback=notes.value.trim();if(previous!==feedback){previous=feedback;requestId=crypto.randomUUID();}
      again.disabled=true;
      try{await request('revise-organization',{project:ticket.project,id:ticket.id,batch:ticket.proposalBatch,request:requestId,feedback});dialog.close();await afterApply();}
      catch(e){status.textContent=e.message;again.disabled=false;}
    };
    revise.append(make('summary','按新原文或修改意见重拟'),notes,again,status);dialog.append(revise);
  }
  const close=make('button','关闭');close.type='button';close.className='text-btn';close.onclick=()=>dialog.close();
  dialog.append(close);dialog.onclose=()=>dialog.remove();document.body.append(dialog);dialog.showModal();
}
