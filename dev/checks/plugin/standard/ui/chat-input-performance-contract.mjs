import assert from 'node:assert/strict';
import fs from 'node:fs/promises';
import os from 'node:os';
import path from 'node:path';
import {createHash} from 'node:crypto';
import {openPreview} from '../../../support/browser/browser-fixture.mjs';
import {previewSettings} from '../../../support/browser/settings-fixture.mjs';
import {readDocumentedMachine} from '../../../support/model/documented-machine.mjs';

const spec = new URL('../../../../../docs/plugin/standard/chat/chat-input-performance.md', import.meta.url);
const labels = {IP01:'输入长文字',IP02:'连续输入保持响应',IP03:'开始中文组词',IP04:'选词确认不发送',IP05:'保存后重开完整恢复',IP06:'同步阻塞负对照被拒绝'};
const budgets = Object.freeze({writes:4,reads:8,draftCalls:4,p95ResponseMs:100,maxResponseMs:250,maxMainThreadTaskMs:100});
const draftKey = 'reduction.chatComposer.v2';
const base = '长草稿中文🙂正文。'.repeat(10000) + '\n原始末尾';
const suffix = '继续输入中文测试响应正常最后内容完整保留不会丢失重复和截断结束。';
const typed = [...suffix].slice(0,32).join('');
assert.equal([...typed].length, 32);
const hash = value => createHash('sha256').update(value).digest('hex');
const sleep = ms => new Promise(resolve => setTimeout(resolve,ms));
const percentile = (values,p) => [...values].sort((a,b)=>a-b)[Math.max(0,Math.ceil(values.length*p)-1)] ?? 0;
const destination = process.argv[2];
assert(process.argv.length <= 3,'Usage: node chat-input-performance-contract.mjs [evidence-directory]');
const dir = destination ? path.resolve(destination) : await fs.mkdtemp(path.join(os.tmpdir(),'reduction-input-performance-'));
await fs.mkdir(dir,{recursive:true});
const report = {status:'running',negativeControl:null,detectionControl:null,scenarios:[],spec:'docs/plugin/standard/chat/chat-input-performance.md',budgets,
  driverSha256:hash(await fs.readFile(new URL(import.meta.url))),specSha256:hash(await fs.readFile(spec)),
  input:{baseCodeUnits:base.length,edits:32,intervalMs:20,settleMs:1000,historyMessages:100},
  limitations:['Synthetic host delays and Chromium IME protocol; not native Android or operating-system IME acceptance',
    'Input-to-rAF is the next rendering opportunity, not a compositor or device-display measurement']};
const traces=[];
let preview,diagram;

function installHost({settings,seed,key}) {
  const fixture=window.inputPerformance={armed:false,storageDelay:0,hostDelay:0,negative:false,reads:[],writes:[],draftCalls:[],responses:[],inputEvents:[],submissions:[],longTasks:[],
    longTasksSupported:PerformanceObserver.supportedEntryTypes.includes('longtask')};
  fixture.collectLongTasks=entries=>{
    for(const entry of entries)if(entry.startTime>=fixture.startedAt && entry.startTime<(fixture.stoppedAt??Infinity))
      fixture.longTasks.push({at:entry.startTime,ms:entry.duration});
  };
  if(fixture.longTasksSupported){
    fixture.longTaskObserver=new PerformanceObserver(list=>fixture.collectLongTasks(list.getEntries()));
    fixture.longTaskObserver.observe({type:'longtask',buffered:true});
  }
  const pause=ms=>{const end=performance.now()+ms;while(performance.now()<end){/* controlled synchronous dependency */}};
  const originals={getItem:Storage.prototype.getItem,setItem:Storage.prototype.setItem};
  for(const name of ['getItem','setItem']) Storage.prototype[name]=function(...args){
    if(!fixture.armed || this!==localStorage || args[0]!==key)return originals[name].apply(this,args);
    const at=performance.now();pause(fixture.storageDelay);
    const result=originals[name].apply(this,args);
    fixture[name==='getItem'?'reads':'writes'].push({at,ms:performance.now()-at});
    return result;
  };
  document.addEventListener('input',event=>{
    if(!fixture.armed || event.target.id!=='textInput')return;
    const at=performance.now();
    fixture.inputEvents.push({at,type:event.inputType,composing:event.isComposing,trusted:event.isTrusted});
    if(fixture.negative){for(let i=0;i<8;i++)localStorage.getItem(key);pause(140);}
    requestAnimationFrame(()=>fixture.responses.push({at,ms:performance.now()-at}));
  },true);
  window.Android={loadSettings:()=>JSON.stringify(settings),loadHistory:()=>JSON.stringify(seed),listCards:()=>'[]',
    hasMicPermission:()=>true,voiceState:()=>'{"state":"IDLE"}',pcState:()=>'disconnected',updateState:()=>'idle',updateVersion:()=>'',
    chatPageState:()=>true,acknowledgeChatRender:()=>true,
    recordChatDraft:()=>{if(fixture.armed){const at=performance.now();pause(fixture.hostDelay);fixture.draftCalls.push({at,ms:performance.now()-at});}return true;},
    submitText:text=>{fixture.submissions.push(text);return false;}};
}

function performanceFailures(result) {
  const failures=[];
  for(const [key,limit] of Object.entries(budgets))if(result[key]>limit)failures.push({check:key,expected:'<= '+limit,actual:result[key]});
  return failures;
}

async function ready(page) {
  await page.waitForSelector('#splash',{hidden:true,timeout:15000});
  await page.waitForFunction(()=>!!window.ReductionChatStream,{timeout:15000});
  if(!await page.$eval('#textInput',el=>el.checkVisibility()))await page.click('#micBtn');
  await page.waitForSelector('#textInput',{visible:true});
  await page.click('#textInput');
}

async function run(id,{storageDelay=0,hostDelay=0,ime=false,negative=false}={}) {
  const page=await preview.newPage();
  const trace=[];
  const entry={id,storageDelay,hostDelay,ime,negative,steps:[],failures:[]};
  const step=(event,state)=>{trace.push({event,state});diagram.machine.verifyTrace(trace);entry.steps.push({id:event,state,location:diagram.location(event)});};
  try {
    await page.setViewport({width:1050,height:780});
    const seed=Array.from({length:100},(_,index)=>({id:'input-history-'+index,at:index+1,role:index%2?'assistant':'user',
      content:index%2?'合成历史回答。'.repeat(250):'合成问题 '+index}));
    await page.evaluateOnNewDocument(installHost,{settings:previewSettings(),seed,key:draftKey});
    await page.goto(preview.origin+'/?capture=1',{waitUntil:'load'});await ready(page);
    await page.$eval('#textInput',(el,text)=>{el.value=text;el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'insertFromPaste',data:text}));el.setSelectionRange(text.length,text.length);},base);
    await sleep(1000);
    assert.equal(await page.$eval('#textInput',el=>el.value),base,diagram.location('IP01'));
    if(!negative)step('IP01','Editing');
    await page.evaluate(options=>{
      const f=window.inputPerformance;
      Object.assign(f,options,{reads:[],writes:[],draftCalls:[],responses:[],inputEvents:[],submissions:[],longTasks:[],startedAt:performance.now(),armed:true});
    },{storageDelay,hostDelay,negative});
    let expected=base;
    if(ime){
      const session=await page.createCDPSession();
      await session.send('Input.imeSetComposition',{text:'zhong',selectionStart:5,selectionEnd:5});
      assert.equal(await page.$eval('#textInput',el=>el.value),base+'zhong',diagram.location('IP03'));
      step('IP03','Composing');
      await session.send('Input.imeSetComposition',{text:'中文',selectionStart:2,selectionEnd:2});
      await page.$eval('#textInput',el=>el.dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',code:'Enter',keyCode:229,isComposing:true,bubbles:true,cancelable:true})));
      assert.equal(await page.evaluate(()=>window.inputPerformance.submissions.length),0,diagram.location('IP04')+' Enter must not submit an IME candidate');
      await session.send('Input.insertText',{text:'中文'});expected+='中文';
      assert.equal(await page.$eval('#textInput',el=>el.value),expected,diagram.location('IP04')+' committed Chinese must appear exactly once');
      step('IP04','Editing');
      await session.detach();
    } else {
      for(const character of typed){await page.keyboard.sendCharacter(character);await sleep(20);expected+=character;}
    }
    await sleep(1000);
    const raw=await page.evaluate(key=>{
      const f=window.inputPerformance;f.armed=false;f.stoppedAt=performance.now();
      f.collectLongTasks(f.longTaskObserver?.takeRecords()??[]);
      return {reads:f.reads,writes:f.writes,draftCalls:f.draftCalls,responses:f.responses,inputEvents:f.inputEvents,
        longTasks:f.longTasks,longTasksSupported:f.longTasksSupported,submissions:f.submissions,
        input:document.getElementById('textInput').value,saved:JSON.parse(localStorage.getItem(key))?.payload?.draft};
    },draftKey);
    entry.raw={...raw,input:undefined,saved:undefined};
    entry.observed={reads:raw.reads.length,writes:raw.writes.length,draftCalls:raw.draftCalls.length,
      p95ResponseMs:percentile(raw.responses.map(row=>row.ms),.95),maxResponseMs:Math.max(0,...raw.responses.map(row=>row.ms)),
      maxMainThreadTaskMs:Math.max(0,...raw.longTasks.map(row=>row.ms)),
      inputEvents:raw.inputEvents.length,responseSamples:raw.responses.length,
      typingSpanMs:(raw.inputEvents.at(-1)?.at??0)-(raw.inputEvents[0]?.at??0),
      inputSha256:hash(raw.input),savedSha256:typeof raw.saved==='string'?hash(raw.saved):null};
    entry.failures=performanceFailures(entry.observed).map(failure=>({...failure,location:diagram.location(negative?'IP06':ime?'IP04':'IP02')}));
    assert(raw.longTasksSupported,'This gate requires Chromium Long Task observations; unsupported timing cannot pass');
    assert(raw.inputEvents.length>0 && raw.responses.length===raw.inputEvents.length,'Every real input event must produce a measured rendering opportunity');
    if(!ime)assert.equal(raw.inputEvents.length,32,'Expected all 32 browser input events');
    else assert(raw.inputEvents.some(event=>event.composing&&event.trusted),'Chromium IME must generate trusted composing input');
    assert.equal(raw.input,expected,diagram.location(ime?'IP04':'IP02')+' exact latest text');
    assert.equal(raw.saved,expected,diagram.location('IP05')+' latest text must persist after settling');
    assert.equal(raw.submissions.length,0,'Typing and IME must not send a message');
    if(negative){
      assert(entry.failures.some(row=>row.check==='reads'),'Negative control must exceed the operation-count budget');
      assert(entry.failures.some(row=>row.check==='p95ResponseMs'),'Negative control must exceed the response budget');
      assert(entry.failures.some(row=>row.check==='maxMainThreadTaskMs'),'Negative control must exceed the main-thread task budget');
      step('IP06','Rejected');entry.status='rejected-as-expected';
    } else {
      if(!ime && entry.failures.length===0)step('IP02','Editing');
      await page.reload({waitUntil:'load'});await ready(page);
      assert.equal(await page.$eval('#textInput',el=>el.value),expected,diagram.location('IP05')+' reload must preserve every character');
      step('IP05','Restored');
      entry.status=entry.failures.length?'failed':'passed';
    }
    assert.deepEqual(page.previewErrors,[]);
  } catch(error){entry.status='failed';entry.error=error.stack;}
  finally {await page.browserContext().close();}
  traces.push(trace);
  return entry;
}

try {
  diagram=await readDocumentedMachine(spec,{section:'输入响应状态',labels});
  preview=await openPreview({sourceAssets:process.env.REDUCTION_TEST_SOURCE_ASSETS==='1'});
  report.browser=await preview.browser.version();
  report.sourceAssets=process.env.REDUCTION_TEST_SOURCE_ASSETS==='1';
  report.detectionControl=await run('detect-blocking',{negative:true});
  assert.equal(report.detectionControl.status,'rejected-as-expected',report.detectionControl.error || 'Negative control did not reject blocking');
  for(const [id,options] of [['long-draft',{}],['slow-storage',{storageDelay:8}],['slow-diagnostics',{hostDelay:120}],['chinese-ime',{ime:true,storageDelay:8}]]){
    const result=await run(id,options);report.scenarios.push(result);
    console.log(id+': '+result.status+' '+JSON.stringify(result.observed??{}));
  }
  report.covered=[...new Set(traces.flatMap(trace=>trace.map(step=>step.event)))].sort();
  report.status=report.scenarios.every(row=>row.status==='passed')?'passed':'failed';
  if(report.status==='passed')report.covered=diagram.machine.verifyCoverage(traces).sort();
  else report.error='Input performance or correctness failed; inspect per-scenario failures and raw samples.';
} catch(error){report.status='failed';report.error=error.stack;}
finally {
  await preview?.close();
  await fs.writeFile(path.join(dir,'report.json'),JSON.stringify(report,null,2)+'\n');
}
console.log('Chat input performance '+report.status+' — '+dir);
if(report.status!=='passed'){process.exitCode=1;console.error(report.error);}
