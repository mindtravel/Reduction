import { phoneCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import {createHash, randomUUID} from 'node:crypto';
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';
import {DatabaseSync} from 'node:sqlite';

const hash = value => createHash('sha256').update(value).digest('hex');
const quoted = value => "'" + value.replaceAll("'", "'\\''") + "'";
const sources = 'cards memos.json chat_history.json chat_history.json.cleared appearance.json';

export async function verifyPersonalUpgrade({adb,until,openPhone,packageName,avdName,previousApk,currentApk,lab,readPrivateFile}) {
  assert.equal(adb('emu','avd','name').split('\n')[0].trim(),avdName);
  const privateCommand = command => adb('shell','run-as '+packageName+' sh -c '+quoted(command));
  function fileManifest(base) {
    const files = privateCommand('cd '+base+' && for item in '+sources+'; do if [ -e "$item" ]; then find "$item" -type f; fi; done | sort | while IFS= read -r file; do sha256sum "$file"; done');
    return files.split('\n').filter(Boolean).map(line=>line.trim()).sort();
  }
  function version(code,name) {
    const info=adb('shell','dumpsys','package',packageName);
    assert(info.includes('versionCode='+code+' ') && info.includes('versionName='+name), 'Unexpected installed version');
  }
  adb('install','-g',previousApk);
  version(145,'1.0.115');
  let phone=await openPhone();
  const tag=randomUUID(), name='升级验收/'+tag, paperName='升级附件/'+tag;
  const body='迁移正文'+tag+'积'.repeat(60001)+'尾';
  const cardSource='<html><body><p>'+body+'</p></body></html>';
  const pdf=Buffer.from('%PDF-1.4\n%'+tag+'\n%%EOF\n');
  const txt=JSON.stringify;
  const media=await phone('Android.saveCardMedia('+txt(pdf.toString('base64'))+',"pdf")');
  assert.match(media,/\.pdf$/);
  // This data is deliberately created by the sealed pre-receipt 1.0.115 APK.
  assert(await phone('Android.saveCard('+txt(name)+',"升级用途",'+txt(cardSource)+')'));
  assert(await phone('Android.saveCard('+txt(paperName)+',"升级附件",'+txt('<p>PDF media:'+media+'</p>')+')'));
  const oldCard=await phone('Android.readCard('+txt(name)+')');
  assert(oldCard.includes(body));
  assert(await phone('Android.setAppearance("skin","sea-salt",false)'));
  const user='升级前对话 '+tag, assistant='升级后应保留 '+tag;
  const endpoint=http.createServer(async(req,res)=>{
    if(req.method!=='POST' || req.url!=='/v1/chat/completions')return res.writeHead(404).end();
    for await(const chunk of req) { /* consume fixture request */ }
    const event=JSON.stringify({choices:[{delta:{content:assistant},finish_reason:'stop'}]});
    res.writeHead(200,{'Content-Type':'text/event-stream'}).end('data: '+event+'\n\ndata: [DONE]\n\n');
  });
  await new Promise(resolve=>endpoint.listen(0,'127.0.0.1',resolve));
  const port=endpoint.address().port;
  try {
    adb('reverse','tcp:'+port,'tcp:'+port);
    const config={baseUrl:'http://127.0.0.1:'+port+'/v1',model:'upgrade-fixture',key:''};
    assert(await phone('(()=>{const s=JSON.parse(Android.loadSettings());s.autoSpeak=false;s.roleModels.assistant.plugin="deepseek";s.roleModels.assistant.deepseek='+txt(config)+';return Android.saveSettings(JSON.stringify(s))})()'));
    assert(await phone('Android.submitText('+txt(user)+')'));
    await until('legacy history persisted',()=>phone('JSON.parse(Android.loadHistory()).some(m=>m.content==='+txt(assistant)+')'));
  } finally {
    adb('reverse','--remove','tcp:'+port);
    endpoint.closeAllConnections();await new Promise(resolve=>endpoint.close(resolve));
  }
  adb('shell','am','force-stop',packageName);
  const memo='升级待办 '+tag, memoId=randomUUID();
  const memos={next:2,items:[{id:1,uid:memoId,text:memo,due:'2026-11-28',part:'MORNING',done:false,createdAt:1700000000000,updatedAt:1700000000000}],deleted:{}};
  privateCommand('printf %s '+quoted(Buffer.from(JSON.stringify(memos)).toString('base64'))+' | base64 -d > files/memos.json');
  phone=await openPhone();
  assert((await phone('Android.readCard("计划")')).includes(memo),'legacy memo must be readable before upgrade');
  const readMessages=render=>render('JSON.parse(Android.loadHistory()).filter(m=>['+txt(user)+','+txt(assistant)+'].includes(m.content)).map(m=>({id:m.id,at:m.at,role:m.role,content:m.content}))');
  const sourceMessages=await readMessages(phone);
  assert.deepEqual(sourceMessages.map(m=>[m.role,m.content]),[['user',user],['assistant',assistant]]);
  assert(sourceMessages.every(m=>typeof m.id==='string' && m.id && Number.isSafeInteger(m.at)));
  adb('shell','am','force-stop',packageName);
  const before=fileManifest('files');
  for(const key of ['memos.json','chat_history.json','appearance.json'])assert(before.some(line=>line.endsWith('  '+key)),key);
  assert(before.some(line=>line.includes('  cards/')));
  assert.equal(privateCommand('test ! -e files/personal.sqlite3 && echo legacy'),'legacy');
  adb('install','-r','-g',currentApk);
  version(146,'1.0.116');
  let stableId;
  const extraName='升级后/'+tag;
  const extraText='<p>只存在于新库 '+tag+'</p>';
  for(let launch=0;launch<2;launch++){
    phone=await openPhone();
    assert.equal(await phone('Android.readCard('+txt(name)+')'),oldCard);
    const cards=await phone('JSON.parse(Android.listCards()).filter(row=>row.name==='+txt(name)+')');
    assert.equal(cards.length,1);assert(cards[0].id);
    assert.equal(cards[0].purpose,'升级用途');
    if(launch)assert.equal(cards[0].id,stableId);else stableId=cards[0].id;
    assert.deepEqual(await readMessages(phone),sourceMessages);
    assert.equal(await phone('JSON.parse(Android.loadAppearance()).skin.value'),'sea-salt');
    assert((await phone('Android.readCard("计划")')).includes(memo),'legacy memo did not reach the upgraded task view');
    assert.equal(privateCommand('test -f files/personal.sqlite3 && test -f files/backup-before-personal/.complete && echo migrated'),'migrated');
    assert.deepEqual(fileManifest('files/backup-before-personal'),before,'legacy backup differed');
    if(!launch) {
      assert(await phoneCards(phone).put(extraName, '新库', extraText));
      adb('shell','am','force-stop',packageName);
    } else assert((await phone('Android.readCard('+txt(extraName)+')')).includes('只存在于新库 '+tag));
  }
  adb('shell','am','force-stop',packageName);
  for(const suffix of ['', '-wal']) {
    const name='personal.sqlite3'+suffix;
    if(privateCommand('if test -f files/'+name+'; then echo present; fi')==='present'){
      fs.writeFileSync(path.join(lab,name),readPrivateFile(name));
    }
  }
  const db=new DatabaseSync(path.join(lab,'personal.sqlite3'),{readOnly:true});
  try{
    assert.equal(db.prepare('PRAGMA integrity_check').get().integrity_check,'ok');
    assert.deepEqual(db.prepare('PRAGMA foreign_key_check').all(),[]);
    assert.equal(db.prepare('PRAGMA user_version').get().user_version,2);
    const blobHash=hash(pdf);
    const meta=db.prepare('SELECT size FROM originals WHERE hash=?').get(blobHash);
    assert.equal(meta?.size,pdf.length);
    const pages=db.prepare('SELECT encoded FROM original_parts WHERE hash=? ORDER BY part').all(blobHash);
    assert.deepEqual(Buffer.concat(pages.map(row=>Buffer.from(row.encoded,'base64'))),pdf);
    const parts=db.prepare("SELECT body FROM content_parts WHERE kind='memo' AND id=? ORDER BY part").all(memoId);
    assert(parts.map(row=>row.body).join('').includes(memo),'memo missing from new SQLite rows');
  }finally{db.close();}
  console.log('PASS Android install -r 1.0.115/145 → 1.0.116/146 preserved a long card, message identities, skin and exact migration backups across two starts',JSON.stringify({oldFiles:before.length,source:hash(oldCard),attachment:hash(pdf)}));
}
