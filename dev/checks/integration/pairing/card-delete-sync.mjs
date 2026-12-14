import { fixtureCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {DatabaseSync} from 'node:sqlite';
import {readPhoneDatabase} from './large-library-transfer.mjs';

const sha=bytes=>createHash('sha256').update(bytes).digest('hex');
const q=JSON.stringify;

export async function checkCardDeleteSync(context){
  const {desktop,host,lab,until,pairPhone,sshRelay,openPhone,restartDesktop}=context;
  let {phone}=context;
  const mobile=(method,args=[])=>phone('Android.'+method+'('+args.map(q).join(',')+')');
  const list=async call=>JSON.parse(await call('listCards',[]));
  const trash=async call=>JSON.parse(await call('listTrashedCards',[]));
  const same='删除边界样本',keep='独立资料样本';
  const contentA='<p>SYNTHETIC-DELETE-ONLY-A</p>',contentB='<p>SYNTHETIC-KEEP-SAME-NAME-B</p>',contentC='<p>SYNTHETIC-KEEP-C</p>';
  const unique=Buffer.from('synthetic attachment unique to A\n');
  const shared=Buffer.from('synthetic original attached to two different cards\n');
  await pairPhone();
  assert(await fixtureCards(desktop).put('配对见证', 'fixture', '<p>initial-pair-witness</p>'));
  await until('paired Android reads desktop witness',async()=>(await mobile('readCard',['配对见证'])).includes('initial-pair-witness'),150);
  sshRelay.disconnect();
  await until('paired peers offline for independent same-name creations',async()=>!await mobile('pcConnected'),45);
  assert(await fixtureCards(desktop).put(same, 'fixture', contentA));
  assert(await fixtureCards(desktop).put(keep, 'fixture', contentC));
  assert(await fixtureCards(mobile).put(same, 'fixture', contentB));
  const identify=async(call,title)=>(await list(call)).find(card=>card.name===title).id;
  const a=await identify(desktop,same),b=await identify(mobile,same),c=await identify(desktop,keep);
  assert.equal(new Set([a,b,c]).size,3);
  for(const [id,name,bytes] of [[a,'unique.txt',unique],[a,'shared.txt',shared],[c,'shared.txt',shared]])
    assert(await desktop('attachCardFile',[id,name,bytes.toString('base64')]));
  function state(file){
    const db=new DatabaseSync(file,{readOnly:true});
    try{
      const deleted=id=>db.prepare("SELECT deleted FROM records WHERE kind='card' AND id=?").get(id)?.deleted;
      const refs=id=>db.prepare("SELECT id,filename,hash FROM attachments WHERE owner_kind='card' AND owner_id=? ORDER BY position").all(id).map(x=>({...x}));
      const hashOfStored=bytes=>{
        const rows=db.prepare('SELECT encoded FROM original_parts WHERE hash=? ORDER BY part').all(sha(bytes));
        return sha(Buffer.concat(rows.map(row=>Buffer.from(row.encoded,'base64'))));
      };
      return {tombstones:[a,b,c].map(deleted),refsA:refs(a),refsC:refs(c),unique:hashOfStored(unique),shared:hashOfStored(shared),
        trash:db.prepare('SELECT trash_id FROM card_trash WHERE card_id=?').all(a).map(row=>row.trash_id)};
    }finally{db.close();}
  }
  const deskState=()=>state(path.join(lab,'data','personal.sqlite3'));
  const initial=deskState(),mountA=initial.refsA.find(x=>x.filename==='unique.txt').id,mountC=initial.refsC[0].id;
  const original=async(call,id,expectMissing=false)=>{
    if(call===desktop){
      const res=await fetch(host+'/card-media/file/'+id,{cache:'no-store'});
      return res.ok?sha(Buffer.from(await res.arrayBuffer())):'';
    }
    try{
      return await phone('(async()=>{const r=await fetch('+q('/card-media/file/'+id)+',{cache:"no-store"});if(!r.ok)return "";const b=await r.arrayBuffer();return [...new Uint8Array(await crypto.subtle.digest("SHA-256",b))].map(v=>v.toString(16).padStart(2,"0")).join("")})()');
    }catch(error){
      // The offline WebView rejects an unmapped URL. The surviving attachment below must still be readable.
      if(expectMissing && /Failed to fetch/.test(error.message))return '';
      throw error;
    }
  };
  async function kept(call){
    const cards=await list(call);
    assert(cards.some(card=>card.id===b && card.name===same));assert(cards.some(card=>card.id===c && card.name===keep));
    assert((await call('readCard',[b])).includes('SYNTHETIC-KEEP-SAME-NAME-B'));
    assert((await call('readCard',[c])).includes('SYNTHETIC-KEEP-C'));
    assert.equal(await original(call,mountC),sha(shared));
  }
  const desktopAttachment=await original(desktop,mountA);assert.equal(desktopAttachment,sha(unique));
  sshRelay.resume();await mobile('pcConnect');
  await until('both peers hold the same-name cards by separate IDs',async()=>{
    for(const call of [desktop,mobile]){
      if((await list(call)).filter(card=>card.name===same && [a,b].includes(card.id)).length!==2)return false;
      if(!(await call('readCard',[a])).includes('SYNTHETIC-DELETE-ONLY-A'))return false;
    }
    return await original(mobile,mountA)===sha(unique) && await original(mobile,mountC)===sha(shared);
  },150);
  console.log('PASS paired desktop and Android both opened the two distinct same-name cards and their originals');
  await fs.writeFile(path.join(lab,'capture-before-delete'),'');
  assert(await fixtureCards(mobile).put('重传前样本', 'fixture', '<p>sealed-before-delete</p>'));
  await until('accepted encrypted pre-delete exchange',async()=>
    (await desktop('readCard',['重传前样本'])).includes('sealed-before-delete') && await fs.stat(path.join(lab,'predelete-envelope.json')),100);
  await fs.unlink(path.join(lab,'capture-before-delete'));
  sshRelay.disconnect();
  await until('phone disconnected before deletion',async()=>!await mobile('pcConnected'),45);
  assert(await phone(`(async()=>{
    if(document.getElementById('settingsSheet')?.getClientRects().length)document.getElementById('closeSettings').click();
    const cards=await import(new URL('js/features/cards/cards.js',document.baseURI).href);
    if(!cards.openDocument({kind:'card',name:${q(a)}}))return false;
    const button=document.getElementById('cardDelete');
    if(!button.getClientRects().length || button.title!=='删除卡片')return false;
    button.click();return true;
  })()`));
  const phoneTrash=await until('phone moved only the selected ID to local trash',async()=>(await trash(mobile)).find(item=>item.id===a));
  assert(!(await list(mobile)).some(card=>card.id===a));
  assert((await list(desktop)).some(card=>card.id===a),'The disconnected desktop must still have its pre-delete record');
  assert.deepEqual((await trash(desktop)).filter(item=>item.id===a),[]);
  await kept(mobile);
  console.log('PASS the offline Android delete button moved the selected ID to trash while the desktop still showed its pre-delete copy');
  sshRelay.resume();await mobile('pcConnect');
  const desktopTrash=await until('paired desktop applied the deletion',async()=>(await trash(desktop)).find(item=>item.id===a),150);
  assert.notEqual(phoneTrash.trashId,desktopTrash.trashId);
  async function deleted(call){
    assert(!(await list(call)).some(card=>card.id===a));assert.equal(await call('readCard',[a]),'');
    assert.equal(await original(call,mountA,true),'');await kept(call);
  }
  for(const call of [desktop,mobile])await deleted(call);
  function checkRecords(snapshot,token){
    assert.deepEqual(snapshot.tombstones,[1,0,0]);assert.deepEqual(snapshot.trash,[token]);assert.deepEqual(snapshot.refsA,[]);
    assert.deepEqual(snapshot.refsC,initial.refsC);assert.equal(snapshot.unique,sha(unique));assert.equal(snapshot.shared,sha(shared));
  }
  checkRecords(await readPhoneDatabase(context,state),phoneTrash.trashId);
  await restartDesktop();phone=await openPhone();
  await until('reopened Android can load its library',async()=>(await list(mobile)).some(card=>card.id===b),90);
  for(const call of [desktop,mobile])await deleted(call);
  const sealed=await fs.readFile(path.join(lab,'predelete-envelope.json'));
  const packet=JSON.parse(sealed);assert.deepEqual(Object.keys(packet).sort(),['body','nonce','protocol','sequence']);
  const replay=await fetch(host+'/personal/exchange',{method:'POST',headers:{'X-Reduction':'1','Content-Type':'application/json'},body:sealed});
  assert([200,400,403,409].includes(replay.status),'Unexpected replay response '+replay.status);await replay.arrayBuffer();
  assert(await fixtureCards(desktop).put('重启后同步样本', 'fixture', '<p>new-round-after-replay</p>'));
  await mobile('pcConnect');
  await until('another sealed exchange completed after replay',async()=>(await mobile('readCard',['重启后同步样本'])).includes('new-round-after-replay'),150);
  for(const call of [desktop,mobile])await deleted(call);
  const finalDesktop=deskState(),finalPhone=await readPhoneDatabase(context,state);
  checkRecords(finalDesktop,desktopTrash.trashId);checkRecords(finalPhone,phoneTrash.trashId);
  console.log(JSON.stringify({synthetic:true,deleted:a,sameNameRetained:b,unrelatedRetained:c,
    tombstones:{desktop:finalDesktop.tombstones,android:finalPhone.tombstones},trash:{android:phoneTrash.trashId,desktop:desktopTrash.trashId},
    hostedOriginal:sha(unique),sharedOriginal:sha(shared),replayedProtocol:packet.protocol,replayStatus:replay.status,
    bothReopened:true,liveMountRemoved:true,anotherExchange:true}));
  console.log('PASS Android deleted one synchronized card by ID; both reopened stores retained their tombstone, unique local trash, original bytes and the two surviving cards after pre-delete envelope replay');
}
