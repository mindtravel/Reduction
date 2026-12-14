import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';
import {openSlides} from '../../../../../plugin/standard/cards/ui/slide-editing.js';

const {machine,location} = await readDocumentedMachine(
  new URL('../../../../../docs/plugin/standard/cards/slide-editing.md',import.meta.url),
  {section:'局部改字',labels:{DE01:'读取分页数据',DE02:'拒绝不支持的格式',DE03:'手改所选文字',
    DE04:'请求改字',DE05:'接受文字结果',DE06:'放弃过期或无效结果',DE07:'撤销',DE08:'重做',DE09:'导出新文件'}});
const original = process.argv[2] ? await readFile(process.argv[2],'utf8') :
  '<script>const slides='+JSON.stringify(Array.from({length:25},(_,i)=>({
    title:String(i),draw:"node('主助手',1,2);node('主助手',3,4)",note:'主助手'
  })))+';\n</script>';
const trace=[];
function observed(event,state='Viewing'){trace.push({event,state});}
assert.throws(()=>openSlides('<script>alert(1)</script>'),undefined,location('DE02'));
observed('DE02','Closed');
const deck=openSlides(original);
assert.equal(deck.count,25,location('DE01'));
observed('DE01');
const pristine = deck.exportHtml();
assert.equal(pristine,original);
const target=deck.texts(18).find(t=>t.text==='主助手');
assert(target);
const before=deck.texts(18);
deck.replace(target,'总协调');
assert.equal(deck.texts(18)[target.index].text,'总协调',location('DE03'));
observed('DE03');
const saved=deck.changes();
assert(JSON.stringify(saved).length<256);
deck.undo();
assert.deepEqual(deck.texts(18),before,location('DE07'));
observed('DE07');
deck.redo();
assert.deepEqual(deck.changes(),saved,location('DE08'));
observed('DE08');
const reloaded=openSlides(original,JSON.parse(JSON.stringify(saved)));
assert.deepEqual(reloaded.texts(18),deck.texts(18));
const next=deck.texts(18)[target.index];
let resolve;
const delayed=deck.ask(next,'简称',input=>{
  assert.deepEqual(input,{text:'总协调',instruction:'简称'},location('DE04'));
  return new Promise(done=>resolve=done);
});
assert.equal(typeof resolve,'function');
observed('DE04','Waiting');
deck.invalidate();
resolve('旧回复');
assert.equal(await delayed,false,location('DE06'));
assert.deepEqual(deck.changes(),saved);
observed('DE06');
assert.equal(await deck.ask(next,'测试',async()=>({html:'<b>bad</b>'})),false);
assert.equal(await deck.ask(next,'空值',async()=>''),false);
assert.deepEqual(deck.changes(),saved);
assert.throws(()=>openSlides(original,[{...saved[0],original:'不同的原文'}]));
const answer="O'Brien </script> 中文";
const accepted=deck.ask(next,'改名',async ()=>answer);
observed('DE04','Waiting');
assert.equal(await accepted,true,location('DE05'));
observed('DE05');
const output=deck.exportHtml();
assert(!output.includes('</script> 中文'));
const result=openSlides(output);
const unchanged=openSlides(original);
for(let p=1;p<=25;p++){
  assert.equal(result.note(p),unchanged.note(p),location('DE09'));
  assert.deepEqual(result.texts(p),unchanged.texts(p).map(t=>
    p===18 && t.index===target.index ? {...t,text:answer}:t));
}
observed('DE09');
const readData = html=>JSON.parse(html.split('const slides=')[1].split(';\n')[0]);
const first=readData(original.replaceAll('\r\n','\n'));
const last=readData(output.replaceAll('\r\n','\n'));
assert.notEqual(last[17].draw,first[17].draw);
last[17].draw=first[17].draw;
assert.deepEqual(last,first,location('DE09'));
console.log(machine.verifyCoverage([trace]));
