import { fixtureCards, phoneCards } from '../../support/card-write-fixture.cjs';
import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import {createWriteStream} from 'node:fs';
import {createHash} from 'node:crypto';
import path from 'node:path';
import {spawn,execFileSync} from 'node:child_process';
import {pipeline} from 'node:stream/promises';
import {fileURLToPath} from 'node:url';

const size = 15 * 1024 * 1024;
const stateReader=fileURLToPath(new URL('../../support/pairing/large-library-state.py',import.meta.url));
const quote=JSON.stringify;

// Also evaluated inside the isolated Android WebView, so the binary never crosses its debugger socket.
function pdf(seed,total) {
  let text='%PDF-1.4\n% large transfer fixture '+seed+'\n';
  const positions=[];
  function object(i,body){positions.push(text.length);text+=i+' 0 obj\n'+body+'\nendobj\n';}
  object(1,'<< /Type /Catalog /Pages 2 0 R >>');
  object(2,'<< /Type /Pages /Kids [3 0 R] /Count 1 >>');
  object(3,'<< /Type /Page /Parent 2 0 R /MediaBox [0 0 72 72] /Resources << >> >>');
  const trailer=n=>'xref\n0 4\n0000000000 65535 f \n'+positions.map(v=>String(v).padStart(10,'0')+' 00000 n \n').join('')+
    'trailer\n<< /Size 4 /Root 1 0 R >>\nstartxref\n'+n+'\n%%EOF\n';
  const xref=total-trailer(total).length;
  const padding=xref-text.length;
  const lines=Math.floor((padding-2)/128);
  return text+('%'+'x'.repeat(126)+'\n').repeat(lines)+'%'+'x'.repeat(padding-lines*128-2)+'\n'+trailer(xref);
}

export async function readPhoneDatabase({adb,adbPath,serial,packageName,lab},readSnapshot) {
  // Force-stop first, then copy the database and any sidecars. The app's files are only opened for reading.
  adb('shell','am','force-stop',packageName);
  const source=adb('shell','run-as',packageName,'find','files','-name','personal.sqlite3').trim();
  assert(/^files\/(?:[a-zA-Z0-9_.-]+\/)*personal\.sqlite3$/.test(source));
  const root=await fs.mkdtemp(path.join(lab,'phone-db-'));
  const destination=path.join(root,'personal.sqlite3');
  try {
    const names=adb('shell','run-as',packageName,'ls','-1',path.posix.dirname(source)).split(/\s+/);
    for(const suffix of ['','-wal','-journal']) {
      if(suffix && !names.includes('personal.sqlite3'+suffix)) continue;
      const child=spawn(adbPath,['-s',serial,'exec-out','run-as',packageName,'cat',source+suffix],{stdio:['ignore','pipe','inherit']});
      const done=new Promise((resolve,reject)=>{child.once('error',reject);child.once('close',code=>code===0?resolve():reject(Error('fixture database copy failed '+code)));});
      await Promise.all([pipeline(child.stdout,createWriteStream(destination+suffix,{flags:'wx',mode:0o600})),done]);
    }
    return await readSnapshot(destination);
  } finally {
    assert.equal(path.dirname(await fs.realpath(root)),await fs.realpath(lab));
    await fs.rm(root,{recursive:true});
  }
}

export async function checkLargeLibrary({phone,openPhone,pairPhone,desktop,host,until,sshRelay,lab,adb,adbPath,serial,packageName,desktopState,restartDesktop}) {
  const phoneDatabase=()=>readPhoneDatabase({adb,adbPath,serial,packageName,lab},destination=>
    JSON.parse(execFileSync('python3',['-B',stateReader,destination,'--snapshot'],{encoding:'utf8'})));
  async function openInvitation() {
    await pairPhone();
    await until('pinned SSH connected to the restricted sync account',()=>phone('Android.pcConnected()'));
    const response=await fetch(host+'/chief/phone-invitation',{method:'POST',headers:{'X-Reduction':'1'},body:'{"action":"create"}'});
    assert.equal(response.status,200);
    const {code}=await response.json();
    assert.match(code,/^[0-9a-f]{32}$/);
    await phone('(()=>{document.getElementById("libraryInvitationCode").value='+quote(code)+';document.getElementById("joinDesktopLibrary").click()})()');
    await until('private relay invitation accepted',async()=>(await phone('document.getElementById("joinDesktopStatus").textContent')).startsWith('已连接这台电脑'));
    assert(await fixtureCards(desktop).put('Large transfer baseline', 'fixture', '<p>baseline committed</p>'));
    await until('phone committed initial v3 exchange',async()=>(await phone('Android.readCard("Large transfer baseline")')).includes('baseline committed'),150);
  }
  async function disconnect() {
    sshRelay.disconnect();
    await until('Android saw SSH disconnect',async()=>!(await phone('Android.pcConnected()')),60);
  }
  async function reconnect() {
    await fs.rm(path.join(lab,'offline'),{force:true});
    sshRelay.resume();
    await phone('Android.pcConnect()');
    await until('Android reconnected to its pinned host',()=>phone('Android.pcConnected()'),90);
  }
  const cardHtml=(media,edit='')=>'<html><body><p><a data-attachment="media:'+media+'">PDF</a> '+edit+'</p></body></html>';
  const expected=new Map();
  async function seed(side,n) {
    const title='large-transfer-'+side+'-'+n;
    const bytes=Buffer.from(pdf(title,size),'ascii');
    assert.equal(bytes.length,size);
    const hash=createHash('sha256').update(bytes).digest('hex');
    let media;
    if(side==='desktop') {
      media=await desktop('stageCardAttachment',[title+'.pdf','application/pdf',bytes.toString('base64')]);
      assert.match(media,/^[0-9a-f]{32}$/);
      assert(await fixtureCards(desktop).put(title, 'fixture', cardHtml(media)));
    } else {
      media=await phone('Android.stageCardAttachment('+quote(title+'.pdf')+',"application/pdf",btoa(('+pdf.toString()+')('+quote(title)+','+size+')))');
      assert.match(media,/^[0-9a-f]{32}$/);
      assert(await phoneCards(phone).put(title, 'fixture', cardHtml(media)));
    }
    expected.set(title,{media,hash});
  }
  async function trace(){
    return (await fs.readFile(path.join(lab,'parts.jsonl'),'utf8')).trim().split('\n').filter(Boolean).map(line=>JSON.parse(line));
  }
  async function relayCut(direction,seconds) {
    await until('relay cut '+direction+' after three original pages',()=>fs.stat(path.join(lab,direction+'-lost')),seconds);
    await disconnect();
  }
  const health=await fetch(host+'/personal/health',{headers:{'X-Reduction':'1'}});
  assert.equal(health.status,200);
  assert.equal((await health.json()).protocol,'personal-library-v3');
  await openInvitation();
  console.log('PASS ephemeral reduction-sync SSH account redeemed the desktop invitation through the production public relay and synchronized its baseline card');
  await fs.writeFile(path.join(lab,'offline'),'');
  await disconnect();
  for(const side of ['phone','desktop']) for(let n=0;n<3;n++) await seed(side,n);
  const phoneBefore=await phoneDatabase();
  phone=await openPhone();
  const pcBefore=await desktopState();
  assert.equal(phoneBefore.cards.length,3);
  assert.equal(pcBefore.cards.length,3);
  const all=[...phoneBefore.cards,...pcBefore.cards].sort((a,b)=>a.title.localeCompare(b.title));
  assert.equal(new Set(all.map(c=>c.card)).size,6);
  assert.equal(new Set(all.map(c=>c.attachment)).size,6);
  assert.equal(new Set(all.map(c=>c.hash)).size,6);
  for(const c of all) {
    assert.equal(c.bytes,size);
    assert.equal(c.hash,expected.get(c.title).hash);
    assert.equal(c.attachment,expected.get(c.title).media);
  }
  console.log('Seeded 3 Android and 3 desktop PDFs offline, each 15 MiB; Android VM heap growth limit',adb('shell','getprop','dalvik.vm.heapgrowthlimit'));
  for(const name of ['measure-parts','cut-upload','cut-download']) await fs.writeFile(path.join(lab,name),'');
  await reconnect();
  await relayCut('upload',180);
  const up=await desktopState();
  assert.deepEqual(up.cards,pcBefore.cards);
  assert.equal(up.receipts['sync.received'],pcBefore.receipts['sync.received']);
  assert.equal(up.staged['from-phone'],48);
  await restartDesktop();
  assert.deepEqual((await desktopState()).staged,up.staged);
  console.log('PASS large upload cut before publication; desktop restart retained 48 SQLite parts and prior receipt');
  await reconnect();
  await relayCut('download',600);
  assert.deepEqual((await desktopState()).cards,all);
  const edited='large-transfer-phone-0';
  assert(await phoneCards(phone).put(edited, 'fixture', cardHtml(expected.get(edited).media,'edited while receiving')));
  const down=await phoneDatabase();
  assert.deepEqual(down.cards,phoneBefore.cards);
  assert.equal(down.receipts['sync.ack'],phoneBefore.receipts['sync.ack']);
  assert.equal(down.staged['from-desktop'],32);
  console.log('PASS download cut after desktop commit; the stopped Android app retained its previous receipt, three mounts and 32 staged SQLite parts');
  phone=await openPhone();
  await reconnect();
  await until('phone committed all six attachment mounts after restart',async()=>{
    const rows=JSON.parse(await phone('Android.listCards()'));
    return all.every(c=>rows.some(row=>row.id===c.card && row.name===c.title));
  },600);
  await until('desktop retained the concurrent phone edit',async()=>(await desktop('readCard',[edited])).includes('edited while receiving'),150);
  for(const c of all) {
    const url='/card-media/file/'+expected.get(c.title).media;
    const reply=await fetch(host+url,{cache:'no-store'});
    assert.equal(reply.status,200);
    const digest=createHash('sha256');
    let count=0;
    for await(const block of reply.body){digest.update(block);count+=block.length;}
    assert.equal(count,size);
    assert.equal(digest.digest('hex'),c.hash);
    const actual=await phone('(async()=>{const r=await fetch('+quote(url)+',{cache:"no-store"});if(!r.ok)return [];const b=await r.arrayBuffer();const h=await crypto.subtle.digest("SHA-256",b);return [b.byteLength,Array.from(new Uint8Array(h),v=>v.toString(16).padStart(2,"0")).join("")]})()');
    assert.deepEqual(actual,[size,c.hash]);
  }
  assert(await phoneCards(phone).put('Large final receipt', 'fixture', '<p>no original changes</p>'));
  await until('metadata-only receipt on desktop',async()=>(await desktop('readCard',['Large final receipt'])).includes('no original changes'),150);
  // A desktop witness created after the phone's final record arrived requires a later, applied response.
  assert(await fixtureCards(desktop).put('Large return receipt', 'fixture', '<p>desktop saw final metadata</p>'));
  await until('phone applied the final return receipt',async()=>(await phone('Android.readCard("Large return receipt")')).includes('desktop saw final metadata'),150);
  const transfers=await trace();
  assert.equal(transfers.filter(t=>t.direction==='upload').length,60);
  assert.equal(transfers.filter(t=>t.direction==='download').length,61);
  assert.equal(transfers.filter(t=>t.dropped).length,2);
  const largest=Math.max(...transfers.map(t=>Math.max(t.request,t.reply)));
  assert(largest<=2*1024*1024);
  console.log('PASS largest sealed original packet measured',largest,'bytes');
  const phoneEnd=await phoneDatabase();
  const pcEnd=await desktopState();
  assert.deepEqual(phoneEnd.cards,all);
  assert.deepEqual(pcEnd.cards,all);
  assert(Number(phoneEnd.receipts['sync.ack'])>Number(down.receipts['sync.ack']));
  assert(Number(pcEnd.receipts['sync.received'])>Number(up.receipts['sync.received']));
  assert.equal(phoneEnd.receipts['sync.ack'],pcEnd.receipts['sync.received']);
  console.log('PASS Android acknowledgement and desktop committed sequence advanced after recovery',phoneEnd.receipts['sync.ack'],pcEnd.receipts['sync.received']);
  console.log('Verified synthetic card/mount/SHA receipts',JSON.stringify(all.map(c=>({card:c.card,attachment:c.attachment,sha256:c.hash,bytes:c.bytes}))));
  console.log('PASS restricted pinned SSH + production v3 relay: six unique 15 MiB originals; 60 upload / 61 download pages; all six card and mount IDs, byte sizes and SHA-256 matched on Android and desktop');
}
